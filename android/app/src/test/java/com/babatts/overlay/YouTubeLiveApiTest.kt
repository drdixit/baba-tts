package com.babatts.overlay

import com.babatts.overlay.capture.BroadcastPrivacy
import com.babatts.overlay.capture.youtube.YouTubeApiException
import com.babatts.overlay.capture.youtube.YouTubeErrorReason
import com.babatts.overlay.capture.youtube.YouTubeLiveApi
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class YouTubeLiveApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: YouTubeLiveApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
        api = YouTubeLiveApi(
            client = client,
            baseUrl = server.url("/").toString().trimEnd('/'),
            nowIsoProvider = { "2026-11-29T12:30:00Z" }
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fetchOwnChannelSendsPathAndAuthHeaderAndParsesSnippet() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "items": [
                        {
                          "id": "UC_test_channel_123",
                          "snippet": { "title": "Baba Gaming" }
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val channel = api.fetchOwnChannel("tok-abc")
        assertEquals("UC_test_channel_123", channel.id)
        assertEquals("Baba Gaming", channel.title)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/channels?part=snippet&mine=true", req.path)
        assertEquals("Bearer tok-abc", req.getHeader("Authorization"))
    }

    @Test
    fun getOrCreateLiveStreamReusesExistingStreamWhenPresent() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "items": [
                        {
                          "id": "stream-existing-1",
                          "cdn": {
                            "ingestionInfo": {
                              "rtmpsIngestionAddress": "rtmps://a.rtmps.youtube.com/live2",
                              "streamName": "xxxx-yyyy-zzzz"
                            }
                          }
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val (stream, created) = api.getOrCreateLiveStream("tok-1", "stream-existing-1")
        assertFalse(created)
        assertEquals("stream-existing-1", stream.id)
        assertEquals("rtmps://a.rtmps.youtube.com/live2/xxxx-yyyy-zzzz", stream.rtmpsUrl)
        assertEquals(1, server.requestCount)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/liveStreams?part=snippet%2Ccdn&id=stream-existing-1", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
    }

    @Test
    fun getOrCreateLiveStreamRecreatesOn404() {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setBody("""{"error":{"code":404,"message":"Stream not found","errors":[{"reason":"liveStreamNotFound"}]}}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "stream-new-2",
                      "cdn": {
                        "ingestionInfo": {
                          "rtmpsIngestionAddress": "rtmps://a.rtmps.youtube.com/live2/",
                          "streamName": "abcd-1234"
                        }
                      }
                    }
                    """.trimIndent()
                )
        )

        val (stream, created) = api.getOrCreateLiveStream("tok-2", "missing-id")
        assertTrue(created)
        assertEquals("stream-new-2", stream.id)
        assertEquals("rtmps://a.rtmps.youtube.com/live2/abcd-1234", stream.rtmpsUrl)

        val getReq = server.takeRequest()
        assertEquals("GET", getReq.method)
        assertEquals("/liveStreams?part=snippet%2Ccdn&id=missing-id", getReq.path)

        val insertReq = server.takeRequest()
        assertEquals("POST", insertReq.method)
        assertEquals("/liveStreams?part=snippet%2Ccdn", insertReq.path)
        assertEquals("Bearer tok-2", insertReq.getHeader("Authorization"))

        val body = JSONObject(insertReq.body.readUtf8())
        assertEquals("Baba TTS", body.getJSONObject("snippet").getString("title"))
        val cdn = body.getJSONObject("cdn")
        assertEquals("rtmp", cdn.getString("ingestionType"))
        assertEquals("variable", cdn.getString("resolution"))
        assertEquals("variable", cdn.getString("frameRate"))
    }

    @Test
    fun getLiveStreamReturnsNullWhenItemsEmpty() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items": []}"""))
        assertNull(api.getLiveStream("tok-empty", "deleted-id"))
    }

    @Test
    fun insertBroadcastSendsExpectedPayloadAndParsesId() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id": "broadcast-99", "snippet": {"title": "My Stream"}}""")
        )

        val broadcast = api.insertBroadcast(
            accessToken = "tok-bc",
            title = "My Stream",
            privacyStatus = BroadcastPrivacy.UNLISTED
        )
        assertEquals("broadcast-99", broadcast.id)
        assertEquals("My Stream", broadcast.title)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/liveBroadcasts?part=snippet%2Cstatus%2CcontentDetails", req.path)
        assertEquals("Bearer tok-bc", req.getHeader("Authorization"))

        val body = JSONObject(req.body.readUtf8())
        val snippet = body.getJSONObject("snippet")
        assertEquals("My Stream", snippet.getString("title"))
        assertEquals("2026-11-29T12:30:00Z", snippet.getString("scheduledStartTime"))

        val status = body.getJSONObject("status")
        assertEquals("unlisted", status.getString("privacyStatus"))
        assertFalse(status.getBoolean("selfDeclaredMadeForKids"))

        val contentDetails = body.getJSONObject("contentDetails")
        assertEquals("ultraLow", contentDetails.getString("latencyPreference"))
        assertTrue(contentDetails.getBoolean("enableAutoStart"))
        assertTrue(contentDetails.getBoolean("enableAutoStop"))
    }

    @Test
    fun bindBroadcastSendsExpectedQueryParamsAndHeaders() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "b1"}"""))

        api.bindBroadcast("tok-bind", broadcastId = "b1", streamId = "s1")

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/liveBroadcasts/bind?id=b1&part=id%2CcontentDetails&streamId=s1", req.path)
        assertEquals("Bearer tok-bind", req.getHeader("Authorization"))
    }

    @Test
    fun transitionBroadcastCompleteSendsExpectedQueryParamsAndHeaders() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "b1", "status": {"lifeCycleStatus": "complete"}}"""))

        api.transitionBroadcast("tok-stop", broadcastId = "b1")

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/liveBroadcasts/transition?broadcastStatus=complete&id=b1&part=id%2Cstatus", req.path)
        assertEquals("Bearer tok-stop", req.getHeader("Authorization"))
    }

    @Test
    fun prepareLiveBroadcastDeletesBroadcastWhenBindFails() {
        // 1. liveStreams.list for the existing stream -> found
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"items":[{"id":"s1","cdn":{"ingestionInfo":{"rtmpsIngestionAddress":"rtmps://x/live2","streamName":"k"}}}]}"""
            )
        )
        // 2. liveBroadcasts.insert -> ok
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"b-orphan"}"""))
        // 3. bind -> 500
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"code":500,"message":"boom"}}"""))
        // 4. delete -> 204
        server.enqueue(MockResponse().setResponseCode(204))

        try {
            api.prepareLiveBroadcast(
                initialToken = "tok",
                refreshTokenSilently = { null },
                existingStreamId = "s1",
                title = "t",
                privacyStatus = com.babatts.overlay.capture.BroadcastPrivacy.PUBLIC
            )
            org.junit.Assert.fail("expected bind failure")
        } catch (_: com.babatts.overlay.capture.youtube.YouTubeApiException) {
        }
        server.takeRequest(); server.takeRequest(); server.takeRequest()
        val del = server.takeRequest()
        assertEquals("DELETE", del.method)
        assertEquals("/liveBroadcasts?id=b-orphan", del.path)
    }

    @Test
    fun accessNotConfigured403IsNotReportedAsPermissionProblem() {
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":{"code":403,"message":"YouTube Data API v3 has not been used in project 1","errors":[{"reason":"accessNotConfigured"}]}}"""
            )
        )
        try {
            api.fetchOwnChannel("tok")
            org.junit.Assert.fail("expected error")
        } catch (e: com.babatts.overlay.capture.youtube.YouTubeApiException) {
            assertEquals(com.babatts.overlay.capture.youtube.YouTubeErrorReason.API_ERROR, e.reason)
            org.junit.Assert.assertTrue(e.message!!.contains("has not been used"))
        }
    }

    @Test
    fun deleteBroadcastSendsDeleteWithIdAndAcceptsEmptyBody() {
        server.enqueue(MockResponse().setResponseCode(204))

        api.deleteBroadcast("tok-del", broadcastId = "b9")

        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/liveBroadcasts?id=b9", req.path)
        assertEquals("Bearer tok-del", req.getHeader("Authorization"))
    }

    @Test
    fun prepareLiveBroadcastRetriesOnceOn401AndPersistsCreatedStream() {
        // 1. liveStreams.insert -> 401
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""")
        )
        // 2. Retry liveStreams.insert with refreshed token -> 200
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "stream-fresh",
                      "cdn": {
                        "ingestionInfo": {
                          "rtmpsIngestionAddress": "rtmps://a.rtmps.youtube.com/live2",
                          "streamName": "fresh-key"
                        }
                      }
                    }
                    """.trimIndent()
                )
        )
        // 3. liveBroadcasts.insert -> 200
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "bc-fresh"}"""))
        // 4. liveBroadcasts.bind -> 200
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "bc-fresh"}"""))

        var savedStreamId: String? = null
        var refreshedCalledWith: String? = null
        val prepared = api.prepareLiveBroadcast(
            initialToken = "expired-tok",
            refreshTokenSilently = { failed ->
                refreshedCalledWith = failed
                "fresh-tok"
            },
            existingStreamId = null,
            title = "Clutch Night",
            privacyStatus = BroadcastPrivacy.PRIVATE,
            onStreamCreated = { savedStreamId = it }
        )

        assertEquals("expired-tok", refreshedCalledWith)
        assertEquals("stream-fresh", savedStreamId)
        assertEquals("stream-fresh", prepared.streamId)
        assertEquals("bc-fresh", prepared.broadcastId)
        assertEquals("rtmps://a.rtmps.youtube.com/live2/fresh-key", prepared.rtmpsUrl)
        assertTrue(prepared.createdNewStream)

        val r1 = server.takeRequest()
        assertEquals("Bearer expired-tok", r1.getHeader("Authorization"))
        val r2 = server.takeRequest()
        assertEquals("Bearer fresh-tok", r2.getHeader("Authorization"))
        val r3 = server.takeRequest()
        assertEquals("Bearer fresh-tok", r3.getHeader("Authorization"))
        val r4 = server.takeRequest()
        assertEquals("Bearer fresh-tok", r4.getHeader("Authorization"))
    }

    @Test
    fun mapsQuotaExceededError() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":{"code":403,"message":"The request cannot be completed because you have exceeded your quota.","errors":[{"reason":"quotaExceeded"}]}}""")
        )

        try {
            api.insertBroadcast("tok", "Title", BroadcastPrivacy.PUBLIC)
            fail("Expected YouTubeApiException")
        } catch (e: YouTubeApiException) {
            assertEquals(YouTubeErrorReason.QUOTA_EXCEEDED, e.reason)
            assertTrue(e.message.contains("quota", ignoreCase = true))
        }
    }

    @Test
    fun mapsLiveStreamingNotEnabledErrorWithStudioAnd24hGuidance() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":{"code":403,"message":"The user is not enabled for live streaming.","errors":[{"reason":"liveStreamingNotEnabled"}]}}""")
        )

        try {
            api.insertBroadcast("tok", "Title", BroadcastPrivacy.PUBLIC)
            fail("Expected YouTubeApiException")
        } catch (e: YouTubeApiException) {
            assertEquals(YouTubeErrorReason.LIVE_STREAMING_NOT_ENABLED, e.reason)
            assertTrue(e.message.contains("YouTube Studio"))
            assertTrue(e.message.contains("24 hours"))
        }
    }

    @Test
    fun mapsInsufficientPermissionsError() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":{"code":403,"message":"Insufficient Permission","errors":[{"reason":"insufficientPermissions"}]}}""")
        )

        try {
            api.fetchOwnChannel("tok")
            fail("Expected YouTubeApiException")
        } catch (e: YouTubeApiException) {
            assertEquals(YouTubeErrorReason.INSUFFICIENT_PERMISSIONS, e.reason)
            assertTrue(e.message.contains("permission", ignoreCase = true))
        }
    }

    @Test
    fun mapsNetworkFailure() {
        server.shutdown()
        try {
            api.fetchOwnChannel("tok")
            fail("Expected YouTubeApiException")
        } catch (e: YouTubeApiException) {
            assertEquals(YouTubeErrorReason.NETWORK, e.reason)
            assertNotNull(e.cause)
            assertTrue(e.message.contains("Network", ignoreCase = true))
        }
    }
}
