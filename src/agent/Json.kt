package agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import entity.ToolResult
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

val json = GsonBuilder().disableHtmlEscaping().create()
// читает один строгий объект json и отклоняет лишние данные после него.
fun obj(text: String): JsonObject = JsonReader(StringReader(text)).use { reader ->
    reader.strictness = Strictness.STRICT
    val value = JsonParser.parseReader(reader)
    require(reader.peek() == JsonToken.END_DOCUMENT && value.isJsonObject) { "Expected a single JSON object" }
    value.asJsonObject
}
// вычисляет хеш переданных байтов для последующего сравнения содержимого разных файлов.
fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
// сравнивает аргументы как объекты json, не учитывая порядок перечисления полей.
fun sameArguments(a: String, b: String): Boolean = try { obj(a) == obj(b) } catch (_: Exception) { a == b }
// обрезает текст до заданного размера в байтах, сохраняя целые символы.
fun utf8Prefix(text: String, limit: Int): String {
    val bytes = text.toByteArray(UTF_8)
    if (bytes.size <= limit) return text
    var n = limit.coerceAtLeast(0)
    while (n > 0 && (bytes[n].toInt() and 0xc0) == 0x80) n--
    return String(bytes, 0, n, UTF_8)
}
// уменьшает результат инструмента до доступного размера и отмечает обрезанный ответ.
fun fit(result: ToolResult, capacity: Int): ToolResult {
    require(capacity >= 1024)
    while (json.toJson(result).toByteArray(UTF_8).size > capacity) {
        result.truncated = true
        if (!result.stdout.isNullOrEmpty() && result.stdout!!.length >= maxOf(result.output.length, result.stderr.length))
            result.stdout = utf8Prefix(result.stdout!!, result.stdout!!.toByteArray(UTF_8).size / 2)
        else if (result.output.length >= result.stderr.length && result.output.isNotEmpty())
            result.output = utf8Prefix(result.output, result.output.toByteArray(UTF_8).size / 2)
        else if (result.stderr.isNotEmpty()) result.stderr = utf8Prefix(result.stderr, result.stderr.toByteArray(UTF_8).size / 2)
        else { result.facts.clear(); break }
    }
    return result
}
