package agent

import com.sun.net.httpserver.HttpServer
import entity.Message
import entity.ProposedCall
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import kotlin.test.*

class ChatModelTest {
    // проверяет понятные ошибки api, скрытие ключа и отсутствие пустого списка инструментов.
    @Test fun `HTTP errors are actionable secrets are hidden and empty tools are omitted`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var status = 429
        server.createContext("/v1/chat/completions") { exchange ->
            val sent = obj(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            assertFalse(sent.has("tools"))
            assertFalse(sent.has("tool_choice"))
            val response = """{"error":{"message":"provider unavailable secret-test-key"}}""".toByteArray()
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            for (code in listOf(429, 503, 401)) {
                status = code
                val error = assertFailsWith<ModelRequestException> {
                    ChatModel("http://127.0.0.1:${server.address.port}/v1", "secret-test-key", "fake").reply(listOf(Message("user", "hello")), emptyList())
                }
                assertEquals(code != 401, error.retryable)
                assertTrue(error.message.orEmpty().contains("http $code"))
                assertFalse(error.message.orEmpty().contains("secret-test-key"))
            }
        } finally { server.stop(0) }
    }

    // проверяет отказ от неполного ответа модели и возможность повторения временной ошибки.
    @Test fun `truncated model answer is rejected with its finish reason`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var reason = "length"
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readAllBytes()
            val response = """{"choices":[{"finish_reason":"$reason","message":{"role":"assistant","content":"partial answer"}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val error = assertFailsWith<IllegalArgumentException> {
                ChatModel("http://127.0.0.1:${server.address.port}/v1", "test-only", "fake").reply(listOf(Message("user", "hello")), Tools.specs)
            }
            assertTrue(error.message.orEmpty().contains("finish_reason=length"))
            reason = "error"
            val providerError = assertFailsWith<ModelRequestException> {
                ChatModel("http://127.0.0.1:${server.address.port}/v1", "test-only", "fake").reply(listOf(Message("user", "hello")), Tools.specs)
            }
            assertTrue(providerError.retryable)
        } finally { server.stop(0) }
    }

    // проверяет передачу схем и идентификаторов инструментов, а также получение нескольких вызовов.
    @Test fun `HTTP adapter sends schemas and matching tool ids and accepts multiple calls`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var request = ""
        server.createContext("/v1/chat/completions") { exchange ->
            request = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val response = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"a","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"order.py\"}"}},{"id":"b","type":"function","function":{"name":"list_files","arguments":"{\"path\":\".\"}"}}]}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val history = listOf(Message("user", "Read"), Message("assistant", calls = listOf(ProposedCall("previous", "read_file", "{}"))), Message("tool", "{}", callId = "previous"))
            val response = ChatModel("http://127.0.0.1:${server.address.port}/v1", "test-only", "fake").reply(history, Tools.specs)
            assertEquals(listOf("a", "b"), response.calls.map { it.id })
            val sent = obj(request)
            assertEquals("previous", sent.getAsJsonArray("messages")[2].asJsonObject["tool_call_id"].asString)
            assertTrue(sent.getAsJsonArray("tools").all { it.asJsonObject.getAsJsonObject("function").has("parameters") })
            assertEquals("auto", sent["tool_choice"].asString)
        } finally { server.stop(0) }
    }
}
