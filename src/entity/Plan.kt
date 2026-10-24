package entity

data class Plan(
    val goal: String = "",
    val steps: List<Task> = emptyList(),
    val risks: List<String> = emptyList(),
    val assumptions: List<String> = emptyList(),
    val acceptance: String = ""
)
data class Task(
    val id: String = "",
    val description: String = "",
    val dependencies: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    val check: Check = Check(),
    var done: Boolean = false,
    var evidence: String? = null
)
data class Check(
    val kind: String = "",
    val path: String = ""
)
