package com.localskydive.agent.engine

import com.localskydive.agent.TinyHttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Long text replies are streamed, because gateways cut silent connections after about 90 seconds. */
class LongTextStreamingTest {
    private val requests = CopyOnWriteArrayList<JSONObject>()

    private fun run(long: Boolean, reply: (JSONObject) -> TinyHttpServer.Reply): TextCompletionResult =
        TinyHttpServer { req -> JSONObject(req.body).let { requests.add(it); reply(it) } }.use { server ->
            runBlocking {
                LocalVlmClient().completeTextOnly(
                    baseUrl = "http://127.0.0.1:${server.port}/v1", modelName = "some-model", apiKey = "test", isExternal = true,
                    systemPrompt = "s", userPrompt = "u", maxTokens = 4_000, longTimeout = long
                )
            }
        }

    private val plain = TinyHttpServer.Reply(200, """{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}""")
    private val chunk = """data: {"choices":[{"index":0,"delta":{"content":"{\"v\":1}"}}]}""" + "\n\n"
    private val end = """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"

    @Test
    fun longCallsStream_shortCallsDoNot() {
        val r = run(true) { TinyHttpServer.Reply(200, chunk + end, "text/event-stream") }
        assertEquals("""{"v":1}""", r.content)
        assertTrue(requests.single().getBoolean("stream"))
        assertEquals("{}", run(false) { plain }.content)
        assertFalse(requests.last().has("stream"))
    }

    @Test
    fun brokenStreamIsMarkedAsConnectionLoss_httpErrorIsNot() {
        val cut = run(true) { TinyHttpServer.Reply(200, chunk, "text/event-stream") }
        assertTrue(cut.error, cut.connectionLost && cut.content.isEmpty())
        val denied = run(true) { TinyHttpServer.Reply(401, "{}") }
        assertTrue(denied.error, denied.error.contains("401") && !denied.connectionLost)
    }

    @Test
    fun providerWithoutStreamingFallsBackToPlainRequest() {
        val r = run(true) {
            if (it.optBoolean("stream")) TinyHttpServer.Reply(400, """{"error":{"message":"stream is not supported"}}""") else plain
        }
        assertEquals("{}", r.content)
    }

    @Test
    fun rejectedFieldsAreDroppedOrLowered() {
        val r = run(true) {
            when {
                it.has("temperature") -> TinyHttpServer.Reply(400, """{"error":{"message":"temperature is not supported"}}""")
                it.optInt("max_tokens") > 0 -> TinyHttpServer.Reply(400, """{"error":{"message":"max_tokens is not supported"}}""")
                else -> TinyHttpServer.Reply(200, chunk + end, "text/event-stream")
            }
        }
        assertEquals("""{"v":1}""", r.content)
        assertEquals(3, requests.size)
    }

    @Test
    fun cutOffReplyIsNotReturned() {
        val r = run(true) { TinyHttpServer.Reply(200, chunk + end.replace("stop", "length"), "text/event-stream") }
        assertTrue(r.truncated && r.content.isEmpty())
    }
}
