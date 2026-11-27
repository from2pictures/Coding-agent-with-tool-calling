package agent

import domain.ExecutionMode
import domain.RunStatus
import entity.*
import java.nio.file.Path

fun wire() {
    val input = System.`in`.bufferedReader()
    fun receive() = obj(input.readLine() ?: error("Controller disconnected"))
    fun send(type: String, data: Any) = println(json.toJson(mapOf("type" to type, "data" to data)))
    val config = receive()
    val workspace = Path.of(config["workspace"].asString).toRealPath()
    val policy = Path.of(config["policy"].asString).toRealPath()
    val tools = json.fromJson(config["tools"], Array<ToolSpec>::class.java).toList()
    require((tools + Tools.specs).map { it.name }.distinct().size == tools.size + Tools.specs.size)
    val model = if (config["provider"].asString == "codex") CodexModel() else Model { messages, available ->
        send("model", mapOf("messages" to messages, "tools" to available))
        json.fromJson(receive(), Message::class.java)
    }
    val store = object : Store {
        lateinit var run: AgentRun
        override fun load(id: String) = run.also { require(it.id.toString() == id) }
        override fun save(run: AgentRun) { this.run = run }
    }
    val runtime = AgentRuntime(store, model, output = {}, extensions = tools, dispatch = { call ->
        send("dispatch", call)
        json.fromJson(receive(), ToolResult::class.java)
    }, event = ::send)
    withWorkspaceLock(workspace, policy) {
        var run = runtime.create(config["task"].asString, workspace, policy,
            ExecutionMode.valueOf(config["mode"].asString), config["plan"].asBoolean, id = java.util.UUID.fromString(config["run_id"].asString))
        val user = run.messages.removeLast()
        run.messages += json.fromJson(config["history"], Array<Message>::class.java)
        config["catalog"]?.let { run.messages += Message("system", it.asString) }
        run.messages += user
        val id = run.id.toString()
        send("started", id)
        while (true) {
            run = runtime.drive(id)
            if (run.status !in setOf(RunStatus.WAITING_PLAN, RunStatus.WAITING_ACTION)) break
            val plan = run.status == RunStatus.WAITING_PLAN
            send("approval", if (plan) json.toJsonTree(run.plan) else json.toJsonTree(run.pending.first()))
            val allow = receive()["allow"].asBoolean
            if (plan) runtime.decidePlan(id, allow) else runtime.decideAction(id, allow)
        }
        send("finished", mapOf("status" to run.status, "text" to run.note))
    }
}
