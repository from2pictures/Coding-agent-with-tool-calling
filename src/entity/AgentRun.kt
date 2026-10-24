package entity

import domain.ExecutionMode
import domain.RunPhase
import domain.RunStatus
import java.util.UUID

data class AgentRun(
    val id: UUID = UUID.randomUUID(),
    val userTask: String = "",
    val workspaceRoot: String = "",
    val mode: ExecutionMode = ExecutionMode.SAFE,
    var phase: RunPhase = RunPhase.PLANNING,
    var status: RunStatus = RunStatus.RUNNING,
    val policyPath: String = "",
    val requirePlanApproval: Boolean = true,
    var scriptPath: String? = null,
    val limits: Limits = Limits(),
    val spent: Budget = Budget(),
    var plan: Plan? = null,
    val calls: MutableList<Call> = mutableListOf(),
    val pending: MutableList<ProposedCall> = mutableListOf(),
    var expectedTree: Map<String, FileImage> = emptyMap(),
    val journal: MutableMap<String, Change> = linkedMapOf(),
    val events: MutableList<String> = mutableListOf(),
    var note: String = "",
    var revision: Long = -1,
    @Transient var messages: MutableList<Message> = mutableListOf(),
    @Transient var savedMessages: Int = 0
)

data class Limits(
    val modelRequests: Int = 30,
    val toolCalls: Int = 100,
    val sideEffects: Int = 30,
    val resultBytes: Int = 262144
)
data class Budget(
    var modelRequests: Int = 0,
    var toolCalls: Int = 0,
    var sideEffects: Int = 0,
    var resultBytes: Int = 0
)
data class FileImage(
    val content: String = "",
    val hash: String = ""
)
data class Change(
    val before: FileImage? = null,
    var after: FileImage? = null
)
