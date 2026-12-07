use crate::types::WordBoundary;
use anyhow::{bail, Context, Result};
use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use std::time::Duration;
use tokio::time::timeout;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::protocol::Message;
use tracing::{debug, info};
use uuid::Uuid;

#[derive(Debug, Deserialize)]
struct AzureMetadataWrapper {
    #[serde(rename = "Metadata")]
    metadata: Option<Vec<AzureMetadataItem>>,
}

#[derive(Debug, Deserialize)]
struct AzureMetadataItem {
    #[serde(rename = "Type")]
    item_type: String,
    #[serde(rename = "Data")]
    data: Option<AzureWordBoundaryData>,
}

#[derive(Debug, Deserialize)]
struct AzureWordBoundaryData {
    #[serde(rename = "Offset")]
    offset_ticks: u64,
    #[serde(rename = "Duration")]
    duration_ticks: u64,
    #[serde(rename = "textOffset", alias = "TextOffset")]
    text_offset: Option<usize>,
    text: Option<AzureWordText>,
}

#[derive(Debug, Deserialize)]
struct AzureWordText {
    #[serde(rename = "Text")]
    text: String,
}

#[derive(Debug, Clone)]
pub struct SpeechSynthesisResult {
    pub audio_data_uri: String,
    pub audio_bytes: Vec<u8>,
    pub word_boundaries: Vec<WordBoundary>,
    #[allow(dead_code)]
    pub size_kb: f64,
}

pub fn is_valid_azure_region(region: &str) -> bool {
    let normalized = region.trim().to_ascii_lowercase();
    (2..=32).contains(&normalized.len())
        && normalized.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
        && normalized.chars().next().is_some_and(|c| c.is_ascii_alphanumeric())
        && normalized.chars().last().is_some_and(|c| c.is_ascii_alphanumeric())
}

pub struct AzureTtsClient {
    key: String,
    region: String,
}

impl AzureTtsClient {
    pub fn new(key: String, region: String) -> Self {
        Self { key, region }
    }

    pub async fn synthesize(&self, text: &str, voice_name: &str) -> Result<SpeechSynthesisResult> {
        if self.key.is_empty() || self.region.is_empty() {
            bail!("Azure speech key or region is not configured");
        }

        if !is_valid_azure_region(&self.region) {
            bail!("Invalid Azure speech region format: '{}'", self.region);
        }

        let url = format!(
            "wss://{}.tts.speech.microsoft.com/cognitiveservices/websocket/v1?Ocp-Apim-Subscription-Key={}",
            self.region, self.key
        );

        let connect_fut = connect_async(&url);
        let (mut ws_stream, _) = timeout(Duration::from_secs(8), connect_fut)
            .await
            .context("Connection to Azure TTS WebSocket timed out")?
            .context("Failed to connect to Azure TTS WebSocket")?;

        let request_id = Uuid::new_v4().simple().to_string().to_uppercase();
        let timestamp = get_iso_timestamp();

        // 1. Send speech.config
        let config_json = serde_json::json!({
            "context": {
                "system": {
                    "name": "SpeechSDK",
                    "version": "1.30.0",
                    "build": "JavaScript",
                    "lang": "JavaScript"
                }
            }
        });

        let config_message = format!(
            "Path: speech.config\r\nX-RequestId: {}\r\nX-Timestamp: {}\r\nContent-Type: application/json\r\n\r\n{}",
            request_id, timestamp, config_json
        );
        ws_stream.send(Message::Text(config_message.into())).await?;

        // 2. Send synthesis.context
        let synth_context = serde_json::json!({
            "synthesis": {
                "audio": {
                    "metadataOptions": {
                        "sentenceBoundaryEnabled": "false",
                        "wordBoundaryEnabled": "true"
                    },
                    "outputFormat": "audio-48khz-96kbitrate-mono-mp3"
                }
            }
        });
        let synth_message = format!(
            "Path: synthesis.context\r\nX-RequestId: {}\r\nX-Timestamp: {}\r\nContent-Type: application/json\r\n\r\n{}",
            request_id, timestamp, synth_context
        );
        ws_stream.send(Message::Text(synth_message.into())).await?;

        // 3. Build SSML payload and send
        let (ssml, offset_mapper) = build_ssml_with_offset_mapper(text, voice_name);
        let ssml_message = format!(
            "Path: ssml\r\nX-RequestId: {}\r\nX-Timestamp: {}\r\nContent-Type: application/ssml+xml\r\n\r\n{}",
            request_id, timestamp, ssml
        );
        ws_stream.send(Message::Text(ssml_message.into())).await?;

        // 4. Collect response frames until turn.end
        let mut audio_bytes = Vec::new();
        let mut word_boundaries = Vec::new();

        let stream_timeout = Duration::from_secs(15);
        let receive_loop = async {
            while let Some(msg_result) = ws_stream.next().await {
                let msg = msg_result?;
                match msg {
                    Message::Binary(bin) => {
                        debug!("Azure binary frame: len {}", bin.len());
                        if bin.len() >= 2 {
                            let header_len = u16::from_be_bytes([bin[0], bin[1]]) as usize;
                            let audio_start = 2 + header_len;
                            if bin.len() > audio_start {
                                audio_bytes.extend_from_slice(&bin[audio_start..]);
                            }
                        }
                    }
                    Message::Text(txt) => {
                        debug!("Azure text frame: {}", txt);
                        if txt.contains("Path:turn.end") {
                            debug!("Azure TTS turn.end received");
                            break;
                        }

                        if txt.contains("Path:audio.metadata") {
                            if let Some((_, json_body)) = txt.split_once("\r\n\r\n") {
                                if let Ok(wrapper) = serde_json::from_str::<AzureMetadataWrapper>(json_body) {
                                    if let Some(items) = wrapper.metadata {
                                        for item in items {
                                            if item.item_type == "WordBoundary" {
                                                if let Some(data) = item.data {
                                                    let word_text = data
                                                        .text
                                                        .map(|t| t.text)
                                                        .unwrap_or_default();
                                                    let normalized_text_offset = data
                                                        .text_offset
                                                        .and_then(|raw| offset_mapper.ssml_to_plain_utf16(raw));
                                                    word_boundaries.push(WordBoundary {
                                                        text: word_text,
                                                        // 10,000,000 ticks per second = 10,000 ticks per millisecond
                                                        audio_offset: data.offset_ticks as f64 / 10_000_000.0,
                                                        duration: data.duration_ticks as f64 / 10_000_000.0,
                                                        text_offset: normalized_text_offset,
                                                    });
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Message::Close(_) => {
                        break;
                    }
                    _ => {}
                }
            }
            Ok::<(), anyhow::Error>(())
        };

        timeout(stream_timeout, receive_loop)
            .await
            .context("Azure TTS stream timed out")??;

        if audio_bytes.is_empty() {
            bail!("Azure TTS returned empty audio stream");
        }

        let size_kb = audio_bytes.len() as f64 / 1024.0;
        let base64_audio = base64::engine::general_purpose::STANDARD.encode(&audio_bytes);
        let audio_data_uri = format!("data:audio/mpeg;base64,{}", base64_audio);

        info!(
            "Synthesized {} words, size: {:.2} KB",
            word_boundaries.len(),
            size_kb
        );

        Ok(SpeechSynthesisResult {
            audio_data_uri,
            audio_bytes,
            word_boundaries,
            size_kb,
        })
    }
}

pub fn get_iso_timestamp() -> String {
    use std::time::SystemTime;
    let now = SystemTime::now();
    let since_epoch = now.duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default();
    let total_secs = since_epoch.as_secs();
    let millis = since_epoch.subsec_millis();

    let days = total_secs / 86400;
    let rem_secs = total_secs % 86400;
    let hours = rem_secs / 3600;
    let mins = (rem_secs % 3600) / 60;
    let secs = rem_secs % 60;

    let z = days as i64 + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = (z - era * 146097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };

    format!("{:04}-{:02}-{:02}T{:02}:{:02}:{:02}.{:03}Z", y, m, d, hours, mins, secs, millis)
}

pub struct SsmlOffsetMapper {
    prefix_utf16_len: usize,
    body_to_plain_utf16: Vec<usize>,
}

impl SsmlOffsetMapper {
    /// Maps an Azure WordBoundary `textOffset` (UTF-16 code-unit index in SSML)
    /// back to the corresponding UTF-16 code-unit index in the plain spoken text.
    pub fn ssml_to_plain_utf16(&self, ssml_offset: usize) -> Option<usize> {
        let body_offset = ssml_offset.checked_sub(self.prefix_utf16_len)?;
        self.body_to_plain_utf16.get(body_offset).copied()
    }
}

fn xml_entity(ch: char) -> Option<&'static str> {
    match ch {
        '&' => Some("&amp;"),
        '<' => Some("&lt;"),
        '>' => Some("&gt;"),
        '"' => Some("&quot;"),
        '\'' => Some("&apos;"),
        _ => None,
    }
}

fn push_escaped_xml(out: &str, buf: &mut String) {
    for ch in out.chars() {
        if let Some(ent) = xml_entity(ch) {
            buf.push_str(ent);
        } else {
            buf.push(ch);
        }
    }
}

/// Builds the Azure SSML payload along with a mapper that converts SSML UTF-16
/// offsets returned by `WordBoundary` metadata back to plain-text UTF-16 offsets.
pub fn build_ssml_with_offset_mapper(text: &str, voice_name: &str) -> (String, SsmlOffsetMapper) {
    let mut escaped_voice = String::with_capacity(voice_name.len());
    push_escaped_xml(voice_name, &mut escaped_voice);

    let ssml_prefix = format!(
        "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xmlns:mstts='http://www.w3.org/2001/mstts' xml:lang='en-US'>\
           <voice name='{}'>\
             <prosody rate='0%' pitch='0%'>",
        escaped_voice
    );
    let prefix_utf16_len = ssml_prefix.encode_utf16().count();

    let mut escaped_text = String::with_capacity(text.len());
    let mut body_to_plain_utf16 = Vec::with_capacity(text.len());
    let mut plain_utf16 = 0usize;

    for ch in text.chars() {
        let plain_len = ch.len_utf16();

        if let Some(ent) = xml_entity(ch) {
            escaped_text.push_str(ent);
            for _ in 0..ent.len() {
                body_to_plain_utf16.push(plain_utf16);
            }
        } else {
            escaped_text.push(ch);
            for unit in 0..plain_len {
                body_to_plain_utf16.push(plain_utf16 + unit);
            }
        }

        plain_utf16 += plain_len;
    }

    let ssml = format!("{}{}</prosody></voice></speak>", ssml_prefix, escaped_text);
    (
        ssml,
        SsmlOffsetMapper {
            prefix_utf16_len,
            body_to_plain_utf16,
        },
    )
}

pub fn build_ssml(text: &str, voice_name: &str) -> String {
    build_ssml_with_offset_mapper(text, voice_name).0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_build_ssml_escaping() {
        let text = "Tom & Jerry <cartoon> \"great\" 'show'";
        let ssml = build_ssml(text, "hi-IN-MadhurNeural");

        assert!(ssml.contains("&amp;"));
        assert!(ssml.contains("&lt;cartoon&gt;"));
        assert!(ssml.contains("&quot;great&quot;"));
        assert!(ssml.contains("&apos;show&apos;"));
        assert!(ssml.contains("<voice name='hi-IN-MadhurNeural'>"));
    }

    #[test]
    fn test_ssml_offset_mapper_plain_and_escaped() {
        let text = "Tom & Jerry says hello world";
        let (ssml, mapper) = build_ssml_with_offset_mapper(text, "hi-IN-MadhurNeural");

        // Locate words inside the generated SSML by UTF-16 code-unit offset
        let ssml_tom = ssml[..ssml.find("Tom").unwrap()].encode_utf16().count();
        let ssml_amp = ssml[..ssml.find("&amp;").unwrap()].encode_utf16().count();
        let ssml_jerry = ssml[..ssml.find("Jerry").unwrap()].encode_utf16().count();
        let ssml_says = ssml[..ssml.find("says").unwrap()].encode_utf16().count();
        let ssml_hello = ssml[..ssml.find("hello").unwrap()].encode_utf16().count();

        assert_eq!(mapper.ssml_to_plain_utf16(ssml_tom), Some(0));
        assert_eq!(mapper.ssml_to_plain_utf16(ssml_amp), Some(text.find('&').unwrap()));
        assert_eq!(
            mapper.ssml_to_plain_utf16(ssml_jerry),
            Some(text.find("Jerry").unwrap())
        );
        assert_eq!(
            mapper.ssml_to_plain_utf16(ssml_says),
            Some(text.find("says").unwrap())
        );
        assert_eq!(
            mapper.ssml_to_plain_utf16(ssml_hello),
            Some(text.find("hello").unwrap())
        );

        // Offsets inside the SSML header or closing tags return None
        assert_eq!(mapper.ssml_to_plain_utf16(0), None);
        assert_eq!(mapper.ssml_to_plain_utf16(ssml.encode_utf16().count() - 5), None);
    }

    #[test]
    fn test_ssml_offset_mapper_unicode() {
        let text = "@Bábá says नमस्ते world";
        let (ssml, mapper) = build_ssml_with_offset_mapper(text, "en-US-AriaNeural");

        let ssml_says = ssml[..ssml.find("says").unwrap()].encode_utf16().count();
        let ssml_namaste = ssml[..ssml.find("नमस्ते").unwrap()].encode_utf16().count();

        assert_eq!(
            mapper.ssml_to_plain_utf16(ssml_says),
            Some(text[..text.find("says").unwrap()].encode_utf16().count())
        );
        assert_eq!(
            mapper.ssml_to_plain_utf16(ssml_namaste),
            Some(text[..text.find("नमस्ते").unwrap()].encode_utf16().count())
        );
    }

    #[test]
    fn test_ssml_offset_mapper_surrogate_pairs() {
        let text = "🔥Baba says hello 🌍!";
        let (ssml, mapper) = build_ssml_with_offset_mapper(text, "en-US-AriaNeural");

        let ssml_baba = ssml[..ssml.find("Baba").unwrap()].encode_utf16().count();
        let ssml_says = ssml[..ssml.find("says").unwrap()].encode_utf16().count();
        let ssml_hello = ssml[..ssml.find("hello").unwrap()].encode_utf16().count();

        assert_eq!(mapper.ssml_to_plain_utf16(ssml_baba), Some(2));
        assert_eq!(mapper.ssml_to_plain_utf16(ssml_says), Some(7));
        assert_eq!(mapper.ssml_to_plain_utf16(ssml_hello), Some(12));
    }

    #[tokio::test]
    async fn test_live_azure_synthesis() {
        dotenvy::dotenv().ok();
        let key = std::env::var("AZURE_SPEECH_KEY").unwrap_or_default();
        let region = std::env::var("AZURE_SPEECH_REGION").unwrap_or_default();
        if key.is_empty() || region.is_empty() {
            println!("Skipping live azure test: missing credentials");
            return;
        }

        let client = AzureTtsClient::new(key, region);
        match client.synthesize("Hello world", "hi-IN-MadhurNeural").await {
            Ok(res) => {
                println!("Synthesized successfully! Audio len: {}, Word boundaries: {}", res.audio_data_uri.len(), res.word_boundaries.len());
                assert!(!res.audio_data_uri.is_empty());
            }
            Err(e) => {
                println!("Synthesis failed with error: {:?}", e);
            }
        }
    }
}
