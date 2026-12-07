import type { WordBoundary } from './types.ts';

export interface SplitSpeechBoundariesResult {
  authorBoundaries: WordBoundary[];
  messageBoundaries: WordBoundary[];
  isDirectSpeech: boolean;
  isPureEmoji: boolean;
}

export interface DisplayToken {
  text: string;
  word?: WordBoundary;
  anchorIndex: number;
  isEmoji: boolean;
}

function normalizeToken(token: string): string {
  return token.trim().toLowerCase().replace(/[^\w]/g, '');
}

function normalizeForAlignment(token: string): string {
  return token.toLowerCase().replace(/[^\p{L}\p{N}\p{M}]/gu, '');
}

function sanitizeTextForSpeechMirror(text: string): string {
  // Mirror backend `sanitize_text_for_speech` so shortcode-only and emoji-only messages match.
  let withoutShortcodes = '';
  let i = 0;
  while (i < text.length) {
    if (text[i] === ':') {
      let j = i + 1;
      let candidate = '';
      let foundEnd = false;
      while (j < text.length) {
        const ch = text[j];
        if (ch === ':') {
          foundEnd = true;
          j++;
          break;
        }
        if (/[\p{L}\p{N}_+-]/u.test(ch)) {
          candidate += ch;
          j++;
          if (candidate.length > 32) {
            break;
          }
        } else {
          candidate += ch;
          j++;
          break;
        }
      }
      if (!foundEnd || candidate.length === 0 || candidate.includes(' ')) {
        withoutShortcodes += ':' + candidate;
      } else {
        withoutShortcodes += ' ';
      }
      i = j;
    } else {
      withoutShortcodes += text[i];
      i++;
    }
  }

  let withoutEmojis = '';
  for (const ch of withoutShortcodes) {
    const u = ch.codePointAt(0) ?? 0;
    const isEmojiCp =
      (u >= 0x1f300 && u <= 0x1faff) ||
      (u >= 0x2600 && u <= 0x27bf) ||
      (u >= 0x1f600 && u <= 0x1f64f) ||
      (u >= 0x1f680 && u <= 0x1f6ff) ||
      (u >= 0xfe00 && u <= 0xfe0f) ||
      u === 0x200d;
    if (!isEmojiCp) {
      withoutEmojis += ch;
    }
  }

  return withoutEmojis.trim().split(/\s+/).filter(Boolean).join(' ');
}

function findSeparatorSaysWithOffsets(
  boundaries: WordBoundary[],
  authorUtf16Len: number,
  prefixUtf16Len: number,
): number {
  for (let i = 0; i < boundaries.length; i++) {
    const w = boundaries[i];
    if (
      w.textOffset !== undefined &&
      w.textOffset >= authorUtf16Len &&
      w.textOffset < prefixUtf16Len &&
      normalizeToken(w.text) === 'says'
    ) {
      return i;
    }
    if (w.textOffset !== undefined && w.textOffset >= prefixUtf16Len) {
      break;
    }
  }
  return -1;
}

function findSeparatorSaysWithoutOffsets(
  boundaries: WordBoundary[],
  authorName: string,
): { saysIdx: number; authorEndIdx: number } {
  let remainingAuthor = normalizeForAlignment(authorName);
  let lastAuthorIdx = -1;

  for (let i = 0; i < boundaries.length; i++) {
    const normWord = normalizeToken(boundaries[i].text);
    const normAlign = normalizeForAlignment(boundaries[i].text);

    if (remainingAuthor.length === 0) {
      if (normWord === 'says') {
        return { saysIdx: i, authorEndIdx: i };
      }
      if (normAlign.length === 0) {
        lastAuthorIdx = i;
        continue;
      }
      // Author content was consumed and the next spoken word is not "says"; stop before message body.
      return { saysIdx: -1, authorEndIdx: lastAuthorIdx };
    }

    if (normAlign.length > 0) {
      if (remainingAuthor.startsWith(normAlign)) {
        remainingAuthor = remainingAuthor.slice(normAlign.length);
        lastAuthorIdx = i;
      } else {
        break;
      }
    } else {
      lastAuthorIdx = i;
    }
  }

  if (remainingAuthor.length === 0) {
    return { saysIdx: -1, authorEndIdx: lastAuthorIdx };
  }

  // Fallback for usernames whose symbols expand into words (e.g. "@" -> "at"):
  // scan after the whitespace-separated author word count, bounded sensibly.
  const authorWordsCount = authorName.trim().split(/\s+/).filter(Boolean).length;
  const searchStart = Math.min(authorWordsCount, boundaries.length);
  const searchLimit = Math.min(boundaries.length, Math.max(16, authorWordsCount + 8));
  for (let i = searchStart; i < searchLimit; i++) {
    if (normalizeToken(boundaries[i].text) === 'says') {
      return { saysIdx: i, authorEndIdx: i };
    }
  }

  return { saysIdx: -1, authorEndIdx: -1 };
}

export function splitSpeechBoundaries(
  authorName: string,
  text: string,
  wordBoundaries?: WordBoundary[],
): SplitSpeechBoundariesResult {
  const isDirectSpeech = authorName.toUpperCase() === 'BABA';
  const sanitizedSpeechBody = sanitizeTextForSpeechMirror(text);
  const isPureEmoji = !isDirectSpeech && sanitizedSpeechBody.length === 0;

  if (!wordBoundaries || wordBoundaries.length === 0) {
    const fallbackBoundaries: WordBoundary[] = isPureEmoji
      ? []
      : text
          .trim()
          .split(/\s+/)
          .filter(Boolean)
          .map((token, i) => ({
            text: token,
            audioOffset: i * 0.3,
            duration: 0.3,
          }));
    return {
      authorBoundaries: [],
      messageBoundaries: fallbackBoundaries,
      isDirectSpeech,
      isPureEmoji,
    };
  }

  if (isDirectSpeech) {
    return {
      authorBoundaries: [],
      messageBoundaries: wordBoundaries,
      isDirectSpeech,
      isPureEmoji,
    };
  }

  if (isPureEmoji) {
    return {
      authorBoundaries: wordBoundaries,
      messageBoundaries: [],
      isDirectSpeech,
      isPureEmoji,
    };
  }

  const authorUtf16Len = authorName.length;
  const prefixUtf16Len = `${authorName} says `.length;
  const firstOffset = wordBoundaries[0]?.textOffset;
  const hasValidNormalizedOffsets =
    firstOffset !== undefined && firstOffset < prefixUtf16Len;

  if (hasValidNormalizedOffsets) {
    const saysIdx = findSeparatorSaysWithOffsets(
      wordBoundaries,
      authorUtf16Len,
      prefixUtf16Len,
    );
    if (saysIdx !== -1) {
      return {
        authorBoundaries: wordBoundaries.slice(0, saysIdx + 1),
        messageBoundaries: wordBoundaries.slice(saysIdx + 1),
        isDirectSpeech,
        isPureEmoji,
      };
    }

    const authorPart = wordBoundaries.filter(
      (w) => w.textOffset !== undefined && w.textOffset < prefixUtf16Len,
    );
    const messagePart = wordBoundaries.filter(
      (w) => w.textOffset === undefined || w.textOffset >= prefixUtf16Len,
    );
    return {
      authorBoundaries: authorPart,
      messageBoundaries: messagePart,
      isDirectSpeech,
      isPureEmoji,
    };
  }

  const { saysIdx: fallbackSaysIdx, authorEndIdx } = findSeparatorSaysWithoutOffsets(
    wordBoundaries,
    authorName,
  );
  if (fallbackSaysIdx !== -1) {
    return {
      authorBoundaries: wordBoundaries.slice(0, fallbackSaysIdx + 1),
      messageBoundaries: wordBoundaries.slice(fallbackSaysIdx + 1),
      isDirectSpeech,
      isPureEmoji,
    };
  }
  if (authorEndIdx !== -1) {
    return {
      authorBoundaries: wordBoundaries.slice(0, authorEndIdx + 1),
      messageBoundaries: wordBoundaries.slice(authorEndIdx + 1),
      isDirectSpeech,
      isPureEmoji,
    };
  }

  const numAuthorWords = authorName.trim().split(/\s+/).filter(Boolean).length + 1;
  const authorPart =
    wordBoundaries.length > numAuthorWords ? wordBoundaries.slice(0, numAuthorWords) : [];
  let messagePart =
    wordBoundaries.length > numAuthorWords ? wordBoundaries.slice(numAuthorWords) : wordBoundaries;

  while (messagePart.length > 0 && normalizeToken(messagePart[0].text) === 'says') {
    messagePart = messagePart.slice(1);
  }

  return {
    authorBoundaries: authorPart,
    messageBoundaries: messagePart,
    isDirectSpeech,
    isPureEmoji,
  };
}

export function isAuthorSpeakingAtTime(
  status: string,
  currentAudioTime: number | undefined,
  authorBoundaries: WordBoundary[],
  messageBoundaries: WordBoundary[],
): boolean {
  if (status !== 'speaking' || currentAudioTime === undefined || authorBoundaries.length === 0) {
    return false;
  }

  const lastAuthorWord = authorBoundaries[authorBoundaries.length - 1];
  const authorSpeechEnd = lastAuthorWord.audioOffset + (lastAuthorWord.duration || 0.25);
  const firstMsgStart =
    messageBoundaries.length > 0 && messageBoundaries[0].audioOffset > lastAuthorWord.audioOffset
      ? messageBoundaries[0].audioOffset
      : undefined;

  const phaseEnd =
    firstMsgStart !== undefined
      ? firstMsgStart > authorSpeechEnd
        ? Math.min(firstMsgStart, authorSpeechEnd + 0.25)
        : firstMsgStart
      : authorSpeechEnd;

  return currentAudioTime >= 0 && currentAudioTime < phaseEnd;
}

export function buildDisplayTokens(
  text: string,
  isPureEmoji: boolean,
  messageBoundaries: WordBoundary[],
): DisplayToken[] {
  const rawTokens = text.trim().split(/\s+/).filter(Boolean);
  if (rawTokens.length === 0) return [];

  if (isPureEmoji) {
    return rawTokens.map((t) => ({
      text: t,
      anchorIndex: 0,
      isEmoji: true,
    }));
  }

  let boundIdx = 0;
  let lastAnchor = 0;
  const tokens: DisplayToken[] = [];

  for (const token of rawTokens) {
    const spokenToken = sanitizeTextForSpeechMirror(token);
    const normToken = normalizeForAlignment(spokenToken);
    if (normToken.length === 0) {
      tokens.push({
        text: token,
        anchorIndex: lastAnchor,
        isEmoji: true,
      });
      continue;
    }

    let matchIdx = -1;
    const lookaheadLimit = Math.min(boundIdx + 8, messageBoundaries.length);
    for (let j = boundIdx; j < lookaheadLimit; j++) {
      const normBound = normalizeForAlignment(messageBoundaries[j].text);
      if (!normBound) continue;
      const isMatch =
        normToken === normBound ||
        (normToken.length > 1 &&
          normBound.length > 1 &&
          (normToken.includes(normBound) || normBound.includes(normToken)));
      if (isMatch) {
        matchIdx = j;
        break;
      }
    }

    if (matchIdx !== -1) {
      boundIdx = matchIdx;
      lastAnchor = boundIdx;
      tokens.push({
        text: token,
        word: messageBoundaries[boundIdx],
        anchorIndex: boundIdx,
        isEmoji: false,
      });
      boundIdx++;
    } else {
      tokens.push({
        text: token,
        anchorIndex: lastAnchor,
        isEmoji: false,
      });
    }
  }

  return tokens;
}
