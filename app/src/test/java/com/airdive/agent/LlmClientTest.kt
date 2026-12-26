package com.airdive.agent

import com.airdive.agent.agent.LlmClient
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentTurnResponse
import com.airdive.agent.model.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LlmClientTest {

    private val server = MockWebServer()
    private val pauses = mutableListOf<Long>()
    private lateinit var client: LlmClient
    private val gemini = AgentSettings(apiKey = "secret-key", modelName = "gemini-3.8-flash")

    @Before
    fun setUp() {
        server.start()
        client = LlmClient(server.url("/v1beta").toString()) { pauses.add(it) }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun reply(text: String) = MockResponse().setBody(
        """{"candidates":[{"content":{"parts":[{"text":"hidden reasoning","thought":true},{"text":${quote(text)}}]}}]}"""
    )

    private fun error(code: Int, message: String, details: String = "[]") =
        MockResponse().setResponseCode(code).setBody("""{"error":{"code":$code,"message":${quote(message)},"details":$details}}""")

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun step(settings: AgentSettings = gemini): Result<AgentTurnResponse> =
        runBlocking { client.requestNextStep(settings, "system", "user", "aW1hZ2U=") }

    private val done = """{"status":"done","spoken_reply":"Hi"}"""

    @Test
    fun keepsTheKeyOutOfTheUrlAndLeavesRoomForThinking() {
        server.enqueue(reply(done))
        assertEquals("Hi", step().getOrThrow().spokenReply)
        val request = server.takeRequest()
        assertFalse(request.path!!.contains("secret-key"))
        assertEquals("secret-key", request.getHeader("x-goog-api-key"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"maxOutputTokens\":8192"))
        assertTrue(body.contains("\"thinkingLevel\":\"low\""))

        server.enqueue(reply(done))
        step(gemini.copy(modelName = "gemini-3.5-flash-lite"))
        assertTrue(server.takeRequest().body.readUtf8().contains("\"thinkingLevel\":\"minimal\""))
    }

    @Test
    fun waitsAsLongAsGoogleAsksOnARateLimit() {
        server.enqueue(error(429, "slow down", """[{"@type":"x/google.rpc.RetryInfo","retryDelay":"34s"}]"""))
        server.enqueue(reply(done))
        assertTrue(step().isSuccess)
        assertEquals(listOf(34_000L), pauses)
    }

    @Test
    fun doesNotRetryWhenTheDailyLimitIsGone() {
        server.enqueue(
            error(429, "quota", """[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]},{"retryDelay":"1s"}]""")
        )
        assertTrue(step().exceptionOrNull()!!.message!!.contains("free limit"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun survivesAnOverloadedServerAndADroppedConnection() {
        server.enqueue(error(503, "overloaded"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(reply(done))
        assertTrue(step().isSuccess)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun givesUpOnABadKeyAtOnce() {
        server.enqueue(error(400, "API key not valid. Please pass a valid API key."))
        assertTrue(step().exceptionOrNull()!!.message!!.contains("not valid"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun asksAgainOnceWhenTheReplyIsUnreadable() {
        server.enqueue(reply("""{"status":"continue","actions":[{"type":"ta"""))
        server.enqueue(reply(done))
        assertTrue(step().isSuccess)

        repeat(2) { server.enqueue(reply("no json here")) }
        assertTrue(step().isFailure)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun dropsAnOptionTheModelRejectsAndRemembersIt() {
        server.enqueue(error(400, "Thinking level is not supported for this model."))
        server.enqueue(reply(done))
        server.enqueue(reply(done))
        assertTrue(step().isSuccess)
        assertTrue(step().isSuccess)
        assertEquals(3, server.requestCount)
        server.takeRequest()
        repeat(2) { assertFalse(server.takeRequest().body.readUtf8().contains("thinkingConfig")) }
    }

    @Test
    fun openAiCompatibleServersWorkWithoutTheGoogleKey() {
        val local = AgentSettings(
            provider = ProviderType.OPENAI_COMPATIBLE, apiKey = "google-key", openAiBaseUrl = server.url("/v1").toString()
        )
        server.enqueue(error(400, "Unsupported parameter: 'max_tokens'. Use 'max_completion_tokens' instead."))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":${quote(done)}}}]}"""))
        assertEquals("Hi", step(local).getOrThrow().spokenReply)
        assertNull(server.takeRequest().getHeader("Authorization"))
        assertTrue(server.takeRequest().body.readUtf8().contains("\"max_completion_tokens\""))
    }

    @Test
    fun stopCancelsARequestInFlight() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = async(Dispatchers.Default) { client.requestNextStep(gemini, "s", "u", "") }
        server.takeRequest()
        withTimeout(2000) { call.cancelAndJoin() }
        assertTrue(call.isCancelled)
    }

    private fun transcribe(vararg tags: String) =
        runBlocking { client.transcribe(gemini, byteArrayOf(1, 2), tags.toList()) }

    @Test
    fun sendsMixedSpeechToTheSpeechModel() {
        server.enqueue(reply("Settings খুলে battery দেখাও"))
        assertEquals("Settings খুলে battery দেখাও", transcribe("bn-BD", "en-US").getOrThrow())
        val request = server.takeRequest()
        assertTrue(request.path!!.contains("gemini-3.5-transcribe"))
        assertTrue(request.body.readUtf8().contains("\"languageCodes\":[\"bn-BD\",\"en-US\"]"))
    }

    @Test
    fun fallsBackToTheUsersModelAndRemembersIt() {
        server.enqueue(error(404, "model not found"))
        repeat(2) { server.enqueue(reply("""{"text":"YouTube চালাও"}""")) }
        repeat(2) { assertEquals("YouTube চালাও", transcribe("bn-BD", "en-US").getOrThrow()) }
        assertEquals(3, server.requestCount)
        server.takeRequest()
        assertTrue(server.takeRequest().path!!.contains("gemini-3.8-flash"))
    }

    @Test
    fun usesTheUsersModelForUrdu() {
        server.enqueue(reply("""{"text":""}"""))
        assertEquals("", transcribe("ur-PK", "en-US").getOrThrow())
        assertTrue(server.takeRequest().path!!.contains("gemini-3.8-flash"))
    }
}
