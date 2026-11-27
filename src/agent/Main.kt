package agent

import domain.ExecutionMode
import entity.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import kotlin.system.exitProcess

private const val HELP = """
Coding agent — Kotlin/JVM 21 + MongoDB
  chat [SESSION]  |  ui  |  eval  |  compare  |  doctor SESSION
  start --task TEXT [--workspace workspace] [--policy policy.json] [--mode safe|auto] [--plan]
        [--script examples/demo.json] [--limits limits.json]
  status RUN_ID
  resume RUN_ID
  plan RUN_ID approve|reject
  action RUN_ID approve|deny [--reason TEXT]
  recovery-diff RUN_ID
  recover RUN_ID retry|fail|abort [--adopt yes|no]
  diff RUN_ID
  rollback RUN_ID

MongoDB: MONGODB_URI, MONGODB_DATABASE (replica set required).
Model: MODEL_PROVIDER=codex|api (default: codex).
Codex: CODEX_BIN, CODEX_MODEL; sign in with codex login.
API: OPENAI_BASE_URL, OPENAI_API_KEY, OPENAI_MODEL.
--script replaces only model responses; the real runtime, tools and MongoDB still run.
"""

private class Arguments(args: Array<String>) {
    val positional = mutableListOf<String>()
    val options = mutableMapOf<String, String>()
    init {
        var i = 0
        while (i < args.size) {
            val word = args[i++]
            if (!word.startsWith("--")) positional += word
            else {
                require(word in setOf("--task", "--workspace", "--policy", "--mode", "--plan", "--script", "--limits", "--reason", "--adopt")) { "Unknown option $word" }
                if (word == "--plan") options[word] = "true"
                else { require(i < args.size) { "Missing value for $word" }; options[word] = args[i++] }
            }
        }
    }
}


// показывает состояние запуска, бюджет, задачи и команду для следующего шага.
private fun summary(run: AgentRun, runtime: AgentRuntime) {
    println("run_id=${run.id} phase=${run.phase} status=${run.status}")
    println("budget=${json.toJson(run.spent)} / ${json.toJson(run.limits)}")
    if (run.status == domain.RunStatus.ANSWERED) println("ответ без изменения файлов; выполнение задачи с кодом не подтверждено")
    else println(runtime.checklist(run))
    if (run.note.isNotBlank()) println(run.note)
    when (run.status) {
        domain.RunStatus.WAITING_PLAN -> {
            println(json.toJson(run.plan))
            println("дальше: ./agent plan ${run.id} approve или reject")
        }
        domain.RunStatus.WAITING_ACTION -> println("дальше: ./agent action ${run.id} approve или deny")
        domain.RunStatus.RUNNING -> println("продолжить: ./agent resume ${run.id}")
        domain.RunStatus.WAITING_MODEL -> println("после устранения причины: ./agent resume ${run.id}")
        domain.RunStatus.UNCERTAIN -> println("сначала: ./agent recovery-diff ${run.id}; затем ./agent recover ${run.id} retry|fail|abort --adopt yes|no")
        else -> Unit
    }
    if (run.status in setOf(domain.RunStatus.FAILED, domain.RunStatus.EXHAUSTED)) exitProcess(1)
}

// читает настройки, открывает базу данных и обрабатывает выбранную команду пользователя.
fun main(raw: Array<String>) {
    if (raw.isEmpty() || raw[0] in setOf("help", "--help", "-h")) {
        println(HELP)
        return
    }
    try {
        if (raw.first() == "wire") return wire()
        val uri = System.getenv("MONGODB_URI") ?: "mongodb://localhost:27017/?replicaSet=rs0&directConnection=true"
        val database = System.getenv("MONGODB_DATABASE") ?: "coding_agent"
        MongoStore(uri, database).use { store -> executeCommand(Arguments(raw), store) }
    } catch (e: Exception) {
        System.err.println("Error: ${e.message}")
        exitProcess(1)
    }
}

// выбирает модель и вызывает нужное действие по аргументам команды пользователя.
private fun executeCommand(args: Arguments, store: Store) {
    val command = args.positional.first()
    require(command in setOf("start", "status", "resume", "plan", "action", "recover", "recovery-diff", "diff", "rollback")) { "Unknown command: $command" }
    val existing = if (command != "start") store.load(args.positional.getOrNull(1) ?: error("Missing run_id")) else null
    val script = args.options["--script"] ?: existing?.scriptPath
    val model = if (script != null) ScriptModel(Path.of(script)) else when (System.getenv("MODEL_PROVIDER") ?: "codex") {
        "codex" -> CodexModel()
        "api" -> ChatModel()
        else -> error("MODEL_PROVIDER must be codex or api")
    }
    val runtime = AgentRuntime(store, model, fault = { point, call ->
        if (System.getenv("AGENT_CRASH_POINT") == point && System.getenv("AGENT_CRASH_CALL") == call.id) {
            println("Simulated crash: $point ${call.id}"); System.out.flush(); Runtime.getRuntime().halt(73)
        }
    })
    val workspace = existing?.workspaceRoot?.let(Path::of) ?: Path.of(args.options["--workspace"] ?: "workspace").toRealPath()
    val policy = existing?.policyPath?.let(Path::of) ?: Path.of(args.options["--policy"] ?: "policy.json").toRealPath()
    withWorkspaceLock(workspace, policy) {
        when (command) {
            "start" -> {
                val mode = when (args.options["--mode"] ?: "safe") {
                    "safe" -> ExecutionMode.SAFE
                    "auto" -> ExecutionMode.AUTO
                    else -> error("Mode must be safe or auto")
                }
                val limits = args.options["--limits"]?.let { json.fromJson(Files.readString(Path.of(it)), Limits::class.java) } ?: Limits()
                val run = runtime.create(args.options["--task"] ?: error("Missing --task"), workspace, policy, mode, args.options.containsKey("--plan"), limits)
                if (script != null) { run.scriptPath = Path.of(script).toRealPath().toString(); store.save(run) }
                println("run_id=${run.id}"); System.out.flush()
                summary(runtime.drive(run.id.toString()), runtime)
            }
            "status" -> summary(store.load(existing!!.id.toString()), runtime)
            "resume" -> summary(runtime.drive(existing!!.id.toString()), runtime)
            "plan", "action" -> {
                val decision = args.positional.getOrNull(2) ?: error("Missing decision")
                if (command == "plan") {
                    require(decision in setOf("approve", "reject"))
                    runtime.decidePlan(existing!!.id.toString(), decision == "approve")
                } else {
                    require(decision in setOf("approve", "deny"))
                    runtime.decideAction(existing!!.id.toString(), decision == "approve", args.options["--reason"] ?: "User declined")
                }
                summary(runtime.drive(existing.id.toString()), runtime)
            }
            "recover" -> {
                val adopt = args.options["--adopt"]?.let { require(it in setOf("yes", "no")); it == "yes" }
                runtime.recover(existing!!.id.toString(), args.positional.getOrNull(2) ?: error("Missing decision"), adopt)
                summary(runtime.drive(existing.id.toString()), runtime)
            }
            "recovery-diff" -> println(runtime.recoveryDiff(existing!!.id.toString()))
            "diff" -> println(Journal.diff(existing!!.journal).ifEmpty { "No owned changes" })
            "rollback" -> summary(runtime.rollback(existing!!.id.toString()), runtime)
        }
    }
}

// блокирует рабочую папку, чтобы два процесса одновременно не изменяли файлы.
internal fun withWorkspaceLock(workspace: Path, policy: Path, action: () -> Unit) {
    val directory = policy.parent.resolve(".agent-locks")
    require(!directory.startsWith(workspace)) { "Lock directory must be outside workspace" }
    Files.createDirectories(directory)
    val filename = directory.resolve(sha(workspace.toString().toByteArray()) + ".lock")
    FileChannel.open(filename, CREATE, WRITE).use { channel ->
        val lock = channel.tryLock() ?: error("Another process is working on this workspace")
        lock.use { action() }
    }
}
