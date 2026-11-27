package entity

data class ProposedCall(
    val id: String = "",
    val name: String = "",
    val arguments: String = "{}"
)
data class Message(
    val role: String = "",
    val content: String = "",
    val calls: List<ProposedCall> = emptyList(),
    val callId: String? = null,
    val usage: Map<String, Long>? = null
)
enum class CallState { QUEUED, INVALID_BATCH, STARTED, DONE }
enum class AttemptState { STARTED, DONE, UNKNOWN }

data class Attempt(
    var state: AttemptState = AttemptState.STARTED,
    val reservedBytes: Int = 0,
    var result: ToolResult? = null
)
data class Call(
    val request: ProposedCall = ProposedCall(),
    val taskId: String? = null,
    var state: CallState = CallState.QUEUED,
    var approved: Boolean = false,
    val attempts: MutableList<Attempt> = mutableListOf(),
    var result: ToolResult? = null
)
data class ToolResult(
    val ok: Boolean = true,
    var output: String = "",
    var stderr: String = "",
    val exitCode: Int? = null,
    var truncated: Boolean = false,
    val facts: MutableMap<String, String> = linkedMapOf(),
    var stdout: String? = null
)
