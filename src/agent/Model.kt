package agent

import com.google.gson.reflect.TypeToken
import java.nio.file.Files
import java.nio.file.Path

import entity.Message
import entity.ProposedCall
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

fun interface Model {
    // описывает получение ответа модели по истории сообщений и доступным инструментам.
    fun reply(messages: List<Message>, tools: List<ToolSpec>): Message
}
class ModelRequestException(message: String, val retryable: Boolean) : RuntimeException(message)

class ChatModel(
    private val baseUrl: String = System.getenv("OPENAI_BASE_URL") ?: "http://localhost:11434/v1",
    private val apiKey: String = System.getenv("OPENAI_API_KEY") ?: "ollama",
    private val model: String = System.getenv("OPENAI_MODEL") ?: "qwen3:4b"
) : Model {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
    // отправляет историю в совместимый api и преобразует ответ в сообщение.
    override fun reply(messages: List<Message>, tools: List<ToolSpec>): Message {
        val body = linkedMapOf<String, Any>("model" to model, "messages" to messages.map(::apiMessage))
        if (tools.isNotEmpty()) {
            body["tools"] = tools.map { tool -> mapOf(
                "type" to "function",
                "function" to mapOf("name" to tool.name, "description" to tool.description, "parameters" to tool.schema)
            ) }
            body["tool_choice"] = "auto"
        }
        val request = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + "/chat/completions"))
            .timeout(Duration.ofSeconds(120)).header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.toJson(body))).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val bytes = response.body().use { it.readNBytes(1048577) }
        require(bytes.size <= 1048576) { "Model response exceeds 1 MiB" }
        if (response.statusCode() !in 200..299) {
            val detail = runCatching { obj(String(bytes)).getAsJsonObject("error")["message"].asString }.getOrNull().orEmpty()
            val safeDetail = (if (apiKey.isNotEmpty()) detail.replace(apiKey, "[hidden]") else detail).take(300)
            throw ModelRequestException("http ${response.statusCode()}: $safeDetail", response.statusCode() == 429 || response.statusCode() >= 500)
        }
        val choice = obj(String(bytes)).getAsJsonArray("choices").first().asJsonObject
        val finishReason = choice["finish_reason"]?.takeUnless { it.isJsonNull }?.asString
        if (finishReason == "error") throw ModelRequestException("провайдер оборвал ответ (finish_reason=error); попробуй resume", true)
        require(finishReason in setOf("stop", "tool_calls")) { "Incomplete or refused model response (finish_reason=$finishReason)" }
        val answer = choice.getAsJsonObject("message")
        val calls = answer.getAsJsonArray("tool_calls")?.map {
            val call = it.asJsonObject
            require(call["type"].asString == "function")
            ProposedCall(call["id"].asString, call.getAsJsonObject("function")["name"].asString, call.getAsJsonObject("function")["arguments"].asString)
        } ?: emptyList()
        return Message("assistant", answer["content"]?.takeUnless { it.isJsonNull }?.asString ?: "", calls)
    }

    // преобразует внутреннее сообщение в формат api, сохраняя связи вызовов инструментов.
    private fun apiMessage(message: Message): Map<String, Any> {
        val result = linkedMapOf<String, Any>("role" to message.role, "content" to message.content)
        if (message.callId != null) result["tool_call_id"] = message.callId
        if (message.calls.isNotEmpty()) result["tool_calls"] = message.calls.map { call -> mapOf(
            "id" to call.id, "type" to "function",
            "function" to mapOf("name" to call.name, "arguments" to call.arguments)
        ) }
        return result
    }
}

class ScriptModel(filename: Path) : Model {
    private val replies: List<Message> = json.fromJson(Files.readString(filename), object : TypeToken<List<Message>>() {}.type)
    // возвращает очередной заранее подготовленный ответ по числу сообщений самой модели.
    override fun reply(messages: List<Message>, tools: List<ToolSpec>): Message =
        replies.getOrNull(messages.count { it.role == "assistant" }) ?: error("Script has no more model responses")
}
