package agent

import domain.ExecutionMode
import domain.RunStatus
import entity.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class MemoryStore : Store {
    private val states = mutableMapOf<String, String>()
    private val history = mutableMapOf<String, List<String>>()
    // восстанавливает сохранённое состояние и историю запуска из памяти для выполнения тестов.
    override fun load(id: String): AgentRun {
        val run = json.fromJson(states.getValue(id), AgentRun::class.java)
        run.messages = history.getValue(id).map { json.fromJson(it, Message::class.java) }.toMutableList()
        run.savedMessages = run.messages.size
        return run
    }
    // сохраняет копию запуска в памяти, проверяя версию и обновляя историю сообщений.
    override fun save(run: AgentRun) {
        val old = states[run.id.toString()]?.let { json.fromJson(it, AgentRun::class.java) }
        check((old?.revision ?: -1) == run.revision) { "Stale revision" }
        run.revision++
        states[run.id.toString()] = json.toJson(run)
        history[run.id.toString()] = run.messages.map(json::toJson)
        run.savedMessages = run.messages.size
    }
}

class RuntimeTest {
    @TempDir lateinit var temp: Path
    private val store = MemoryStore()
    private val broken = "def calculate_total(prices: list[float], discount_percent: float) -> float:\n    return sum(prices) - discount_percent\n"
    private val fixed = "def calculate_total(prices: list[float], discount_percent: float) -> float:\n    if not 0 <= discount_percent <= 100:\n        raise ValueError()\n    return sum(prices) * (1 - discount_percent / 100)\n"
    // создаёт временный учебный проект с ошибкой, тестами и запрещённой папкой.
    private fun workspace(): Path {
        val root = temp.resolve("workspace")
        if (!Files.exists(root)) {
            Files.createDirectories(root.resolve("private"))
            Files.writeString(root.resolve("order.py"), broken)
            Files.copy(Path.of("workspace/test_order.py"), root.resolve("test_order.py"))
            Files.writeString(root.resolve("private/secret.txt"), "not for agent")
        }
        return root.toRealPath()
    }
    // записывает тестовые правила доступа с заданными ограничениями времени и вывода.
    private fun config(timeout: Long = 3, output: Int = 16384): Path {
        val p = temp.resolve("policy.json")
        Files.writeString(p, json.toJson(PolicyConfig(Rules(listOf("python3 -m unittest -v", "pwd", "sleep 2"), listOf("rm -rf .")),
            Rules(listOf("."), listOf("private")), timeoutSeconds = timeout, maxOutputBytes = output)))
        return p
    }
    // создаёт предложение вызова инструмента, преобразуя переданные пары аргументов в json.
    private fun call(id: String, name: String, vararg args: Pair<String, String>) = ProposedCall(id, name, json.toJson(mapOf(*args)))
    // создаёт ответ модели, содержащий переданный список предложенных вызовов доступных инструментов.
    private fun reply(vararg calls: ProposedCall) = Message("assistant", calls = calls.toList())
    // создаёт предложение завершить задачу по идентификатору успешного вызова нужного инструмента.
    private fun finish(id: String, evidence: String) = reply(call(id, "finish_task", "evidence_call_id" to evidence))
    // создаёт задачу плана с заданными зависимостями, инструментами и способом проверки.
    private fun task(id: String = "fix", kind: String = "file_written", path: String = "order.py", deps: List<String> = emptyList(), tools: List<String> = listOf("write_file", "read_file", "Bash", "delete_file")) =
        Task(id, "Task $id", deps, tools, Check(kind, path))
    // создаёт предложение плана, исключая служебные поля состояния из его аргументов.
    private fun plan(vararg tasks: Task): Message {
        val p = json.toJsonTree(Plan("Fix order", tasks.toList(), listOf("Test gaps"), listOf("Percent discount"), "Tests pass")).asJsonObject
        p.getAsJsonArray("steps").forEach { it.asJsonObject.remove("done"); it.asJsonObject.remove("evidence") }
        return reply(ProposedCall("plan", "submit_plan", p.toString()))
    }
    // создаёт агент с готовыми ответами модели и управляемой имитацией сбоев.
    private fun runtime(replies: List<Message>, fault: (String, ProposedCall) -> Unit = { _, _ -> }): AgentRuntime = AgentRuntime(store, Model { messages, _ ->
        replies.getOrNull(messages.count { it.role == "assistant" }) ?: error("End of test script")
    }, fault, {})
    // создаёт тестовый запуск с выбранными режимом, подтверждением плана и бюджетом.
    private fun create(rt: AgentRuntime, mode: ExecutionMode = ExecutionMode.AUTO, planMode: Boolean = false, limits: Limits = Limits()): String =
        rt.create("Fix total, preserve tests", workspace(), config(), mode, planMode, limits).id.toString()
    // находит сохранённый результат вызова инструмента по его идентификатору внутри запуска.
    private fun result(run: AgentRun, id: String) = run.calls.single { it.request.id == id }.result!!
    // готовит последовательность ответов модели для чтения, исправления кода и проверки тестами.
    private fun happyReplies() = listOf(
        plan(task("inspect", "file_read"), task(deps = listOf("inspect")), task("verify", "tests_passed", ".", listOf("fix"))),
        reply(call("read", "read_file", "path" to "order.py"), call("tests", "read_file", "path" to "test_order.py")),
        finish("done-read", "read"), reply(call("write", "write_file", "path" to "order.py", "content" to fixed)),
        finish("done-write", "write"), reply(call("bash", "Bash", "command" to "python3 -m unittest -v", "cwd" to ".")),
        finish("done-bash", "bash"), Message("assistant", "Fixed and tested")
    )

    // проверяет исправление через bash, неизменность тестов и откат после загрузки состояния.
    @Test fun `end to end uses Bash leaves tests unchanged and rolls back after reload`() {
        val rt = runtime(happyReplies()); val id = create(rt)
        val tests = Files.readString(workspace().resolve("test_order.py"))
        val run = rt.drive(id)
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals(0, result(run, "bash").exitCode)
        assertTrue(run.plan!!.steps.all { it.done && it.evidence != null })
        assertTrue(rt.checklist(run).lines().all { it.startsWith("[x]") })
        assertTrue(run.calls.filter { it.taskId != null }.all { it.taskId in setOf("inspect", "fix", "verify") })
        assertEquals(tests, Files.readString(workspace().resolve("test_order.py")))
        assertTrue(Journal.diff(store.load(id).journal).contains("+    if not"))
        val beforeResume = json.toJson(run.spent)
        assertEquals(beforeResume, json.toJson(runtime(happyReplies()).drive(id).spent))
        runtime(happyReplies()).rollback(id)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        assertEquals(tests, Files.readString(workspace().resolve("test_order.py")))
    }

    // проверяет прямой ответ без изменения файлов и без подтверждения исправления кода.
    @Test fun `direct answer stops without changing files or claiming a verified code fix`() {
        val rt = runtime(listOf(Message("assistant", "привет")))
        val run = rt.create("скажи привет", workspace(), config(), ExecutionMode.AUTO, false)
        val finished = rt.drive(run.id.toString())
        assertEquals(RunStatus.ANSWERED, finished.status)
        assertEquals("привет", finished.note)
        assertNull(finished.plan)
        assertTrue(finished.calls.isEmpty())
        assertEquals(1, finished.spent.modelRequests)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        assertEquals(RunStatus.ANSWERED, rt.drive(run.id.toString()).status)
        val premature = runtime(listOf(Message("assistant", "Code fixed and tests passed")))
        val unverified = premature.drive(create(premature))
        assertEquals(RunStatus.ANSWERED, unverified.status)
        assertNotEquals(RunStatus.COMPLETED, unverified.status)
        assertTrue(unverified.journal.isEmpty())
    }

    // проверяет получение идентификатора доказательства и исправление ошибки выбора вызова моделью.
    @Test fun `model can discover evidence id and recover from using a task number`() {
        val output = mutableListOf<String>()
        val readId = "call-" + java.util.UUID.randomUUID()
        val rt = AgentRuntime(store, Model { messages, _ ->
            when (messages.count { it.role == "assistant" }) {
                0 -> plan(task("1", "file_read", tools = listOf("read_file")))
                1 -> reply(call(readId, "read_file", "path" to "order.py"))
                2 -> {
                    val body = obj(messages.last { it.role == "tool" }.content)
                    assertEquals(readId, body.getAsJsonObject("facts")["call_id"].asString)
                    finish("wrong-id", "1")
                }
                3 -> {
                    val feedback = obj(messages.last { it.role == "tool" }.content)
                    assertFalse(feedback["ok"].asBoolean)
                    assertTrue(feedback["output"].asString.contains(readId))
                    assertTrue(messages.last().content.contains(readId))
                    val evidence = obj(messages.first { it.callId == readId }.content).getAsJsonObject("facts")["call_id"].asString
                    finish("correct-id", evidence)
                }
                else -> Message("assistant", "Read verified")
            }
        }, output = { output += it })
        val run = rt.drive(create(rt))
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals(readId, run.plan!!.steps.single().evidence)
        assertTrue(output.any { it.startsWith("finish_task: ошибка:") })
        assertEquals(1, output.count { it.startsWith("[ ]") })
    }

    // проверяет запрет записи и команд до явного подтверждения предложенного плана пользователем.
    @Test fun `plan mode forbids all side effects including Bash until approval`() {
        val replies = listOf(reply(call("bad-write", "write_file", "path" to "order.py", "content" to fixed),
            call("bad-bash", "Bash", "command" to "pwd", "cwd" to ".")), *happyReplies().toTypedArray())
        val rt = runtime(replies); val id = create(rt, planMode = true)
        val waiting = rt.drive(id)
        assertEquals(RunStatus.WAITING_PLAN, waiting.status)
        assertFalse(result(waiting, "bad-write").ok); assertFalse(result(waiting, "bad-bash").ok)
        assertTrue(waiting.calls.filter { Tools.sideEffect(it.request.name) }.all { it.attempts.isEmpty() })
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        val requests = waiting.spent.modelRequests
        rt.decidePlan(id, true)
        val done = rt.drive(id)
        assertEquals(RunStatus.COMPLETED, done.status)
        assertTrue(done.spent.modelRequests > requests)
    }

    // проверяет сохранение истории и возврат к планированию после отказа пользователя.
    @Test fun `rejected plan stays in planning and preserves history`() {
        val rt = runtime(listOf(plan(task()))); val id = create(rt, planMode = true)
        rt.drive(id); val run = rt.decidePlan(id, false)
        assertEquals(domain.RunPhase.PLANNING, run.phase); assertNull(run.plan)
        assertTrue(store.load(id).messages.last().content.contains("Plan rejected"))
    }

    // проверяет отдельные подтверждения записи и bash, а также передачу отказа модели.
    @Test fun `safe approves writing and Bash separately and refusal becomes tool result`() {
        val rt = runtime(happyReplies()); val id = create(rt, ExecutionMode.SAFE, true)
        val wrongState = assertFailsWith<IllegalArgumentException> { rt.decideAction(id, true) }
        assertTrue(wrongState.message.orEmpty().contains("./agent resume $id"))
        assertEquals(RunStatus.RUNNING, store.load(id).status)
        rt.drive(id); rt.decidePlan(id, true)
        assertEquals("", store.load(id).note)
        val first = rt.drive(id)
        assertEquals(RunStatus.WAITING_ACTION, first.status)
        assertEquals("write", first.pending.first().id)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        rt.decideAction(id, true)
        val second = rt.drive(id)
        assertEquals(RunStatus.WAITING_ACTION, second.status)
        assertEquals("bash", second.pending.first().id)
        val denied = rt.decideAction(id, false, "Do not run tests yet")
        assertFalse(result(denied, "bash").ok)
        assertTrue(denied.messages.last().content.contains("Do not run tests yet"))
        assertEquals("bash", denied.messages.last().callId)
        assertEquals("", denied.note)
    }

    // проверяет доступность инструментов текущей задачи и отсутствие инструментов при завершении.
    @Test fun `model only sees tools of current task and final response needs no tools`() {
        val replies = happyReplies().toMutableList()
        replies[0] = plan(task("inspect", "file_read", tools = listOf("read_file")),
            task(deps = listOf("inspect"), tools = listOf("write_file")),
            task("verify", "tests_passed", ".", listOf("fix"), listOf("Bash")))
        val expected = mapOf(0 to setOf("read_file", "list_files", "submit_plan"),
            1 to setOf("read_file", "finish_task"), 3 to setOf("write_file", "finish_task"),
            5 to setOf("Bash", "finish_task"), 7 to emptySet())
        val rt = AgentRuntime(store, Model { history, tools ->
            val index = history.count { it.role == "assistant" }
            expected[index]?.let { assertEquals(it, tools.map { tool -> tool.name }.toSet()) }
            replies[index]
        }, output = {})
        val run = rt.drive(create(rt))
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals(fixed, Files.readString(workspace().resolve("order.py")))
    }

    // проверяет объяснение неверного доказательства и остановку повторяющихся записей для сохранения бюджета.
    @Test fun `wrong file evidence is explained and repeated writes pause without spending remaining budget`() {
        val replies = listOf(plan(task(path = "demo.txt")),
            reply(call("write-1", "write_file", "path" to "other.txt", "content" to "hello")),
            finish("wrong-file", "write-1"),
            reply(call("write-2", "write_file", "path" to "other.txt", "content" to "hello")),
            reply(call("write-3", "write_file", "path" to "other.txt", "content" to "hello")),
            reply(call("write-4", "write_file", "path" to "other.txt", "content" to "hello")),
            reply(call("write-correct", "write_file", "path" to "demo.txt", "content" to "hello")),
            finish("done", "write-correct"), Message("assistant", "done"))
        val rt = runtime(replies); val id = create(rt)
        val paused = rt.drive(id)
        assertEquals(RunStatus.WAITING_MODEL, paused.status)
        assertEquals(6, paused.spent.modelRequests)
        assertFalse(paused.plan!!.steps.single().done)
        assertFalse(Files.exists(workspace().resolve("demo.txt")))
        assertTrue(result(paused, "wrong-file").output.contains("demo.txt"))
        assertTrue(result(paused, "wrong-file").output.contains("other.txt"))
        assertEquals(RunStatus.COMPLETED, rt.drive(id).status)
    }

    // проверяет продолжение после временной ошибки модели с сохранением истории и бюджета.
    @Test fun `temporary model failure can resume without resetting budget or history`() {
        var requests = 0
        val rt = AgentRuntime(store, Model { _, _ ->
            if (requests++ == 0) throw ModelRequestException("http 429", true)
            Message("assistant", "привет")
        }, output = {})
        val id = rt.create("скажи привет", workspace(), config(), ExecutionMode.AUTO, false).id.toString()
        assertEquals(RunStatus.WAITING_MODEL, rt.drive(id).status)
        assertEquals(1, store.load(id).spent.modelRequests)
        val finished = rt.drive(id)
        assertEquals(RunStatus.ANSWERED, finished.status)
        assertEquals(2, finished.spent.modelRequests)
        assertTrue(finished.calls.isEmpty())
        assertEquals("привет", finished.note)
        val legacy = store.load(id)
        legacy.status = RunStatus.FAILED
        legacy.phase = domain.RunPhase.PLANNING
        legacy.note = "Model request failed: Incomplete or refused model response"
        store.save(legacy)
        val resumed = rt.drive(id)
        assertEquals(RunStatus.ANSWERED, resumed.status)
        assertEquals(3, resumed.spent.modelRequests)
    }

    // проверяет повторную проверку правил и аргументов после получения подтверждения пользователя.
    @Test fun `policy and schema are rechecked after approval`() {
        val rt = runtime(happyReplies()); val id = create(rt, ExecutionMode.SAFE)
        rt.drive(id); rt.decideAction(id, true)
        Files.writeString(temp.resolve("policy.json"), json.toJson(PolicyConfig(Rules(listOf("pwd")), Rules(listOf("."), listOf("private")), protectedFiles = listOf("test_order.py", "order.py"))))
        val run = rt.drive(id)
        assertFalse(result(run, "write").ok)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
    }

    // проверяет запрет опасных команд, закрытых папок, выхода наружу и изменения тестов.
    @Test fun `policy denies command directory traversal symlink and protected tests`() {
        val root = workspace(); val p = Policy.load(root.toString(), config().toString())
        p.command("python3 -m unittest -v")
        assertFails { p.command("rm -rf .") }
        assertFails { p.command("pwd; rm -rf .") }
        assertFails { p.command("pwd | cat") }
        assertFails { p.command("pwd > order.py") }
        assertFails { p.command("echo $(pwd)") }
        assertFails { p.path("private/secret.txt") }
        assertFails { p.path("../policy.json") }
        assertFails { p.path(root.resolve("order.py").toString()) }
        assertFails { p.path("test_order.py", true) }
        Files.createSymbolicLink(root.resolve("link"), temp)
        assertFails { p.path("link/policy.json") }
        val run = AgentRun(workspaceRoot = root.toString(), phase = domain.RunPhase.EXECUTION)
        assertFails { p.validate(run, call("c", "Bash", "command" to "pwd", "cwd" to "private")) }
        val both = Policy(root, PolicyConfig(Rules(listOf("pwd"), listOf("pwd")), Rules(listOf("."))))
        assertFails { both.command("pwd") }
        assertFails { Tools.validate(ProposedCall("c", "read_file", "{\"path\":3}")) }
        assertFails { Tools.validate(ProposedCall("c", "read_file", "{\"path\":\"order.py\",\"extra\":true}")) }
        assertFails { Tools.validate(ProposedCall("c", "unknown", "{}")) }
        assertFails { Tools.validate(ProposedCall("c", "read_file", "{path:'order.py'}")) }
    }

    // проверяет передачу ошибок инструментов модели и возможность дальнейшего выполнения задачи.
    @Test fun `tool errors are returned to model which can continue`() {
        val rt = runtime(listOf(plan(task("inspect", "file_read")),
            reply(call("missing", "read_file", "path" to "missing.py")),
            reply(call("read", "read_file", "path" to "order.py")), finish("done", "read"), Message("assistant", "Read")))
        val run = rt.drive(create(rt))
        assertEquals(RunStatus.COMPLETED, run.status)
        assertFalse(result(run, "missing").ok)
    }

    // проверяет защиту от повторного исполнения вызова и изменения аргументов сохранённого вызова.
    @Test fun `duplicate tool ids never execute twice and changed arguments are protocol error`() {
        val write = call("write", "write_file", "path" to "order.py", "content" to fixed)
        val reordered = call("write", "write_file", "content" to fixed, "path" to "order.py")
        val rt = runtime(listOf(plan(task()), reply(write, reordered,
            call("write", "delete_file", "path" to "order.py")), finish("done", "write"), Message("assistant", "Done")))
        val run = rt.drive(create(rt))
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals(1, run.calls.single { it.request.id == "write" }.attempts.size)
        assertEquals(1, run.spent.sideEffects)
        assertTrue(run.messages.any { it.role == "tool" && it.content.contains("Protocol error") })
        assertEquals(fixed, Files.readString(workspace().resolve("order.py")))
    }

    // проверяет исчерпание каждого бюджета и отказ от выполнения слишком большой пачки.
    @Test fun `every budget can exhaust and batch is all or nothing`() {
        for (limits in listOf(Limits(modelRequests = 0), Limits(toolCalls = 0), Limits(sideEffects = 0), Limits(resultBytes = 0))) {
            val rt = runtime(listOf(plan(task()), reply(call("read", "read_file", "path" to "order.py"),
                call("write", "write_file", "path" to "order.py", "content" to fixed))))
            val id = create(rt, limits = limits); val run = rt.drive(id)
            assertEquals(RunStatus.EXHAUSTED, run.status)
            assertEquals(broken, Files.readString(workspace().resolve("order.py")))
            assertTrue(run.calls.none { it.request.id == "read" || it.request.id == "write" })
            assertEquals(json.toJson(run.spent), json.toJson(rt.drive(id).spent))
        }
        val rt = runtime(listOf(plan(task()), reply(call("a", "read_file", "path" to "order.py"), call("b", "read_file", "path" to "test_order.py"))))
        val run = rt.drive(create(rt, limits = Limits(toolCalls = 2)))
        assertEquals(RunStatus.EXHAUSTED, run.status)
        assertEquals(1, run.spent.toolCalls)
    }

    // проверяет ограничение размера ответа в байтах без повреждения многобайтовых символов.
    @Test fun `unknown output is bounded marked truncated and charged by UTF8 bytes`() {
        val root = workspace(); Files.writeString(root.resolve("large.txt"), "Привет 🌍\n".repeat(1000))
        val rt = runtime(listOf(plan(task("inspect", "file_read", "large.txt")),
            reply(call("large", "read_file", "path" to "large.txt")), reply(call("next", "read_file", "path" to "large.txt"))))
        val run = rt.drive(create(rt, limits = Limits(resultBytes = 2200)))
        assertTrue(result(run, "large").truncated)
        assertFalse(result(run, "large").output.contains('\uFFFD'))
        val bytes = run.messages.filter { it.role == "tool" }.sumOf { it.content.toByteArray().size }
        assertEquals(bytes, run.spent.resultBytes)
        assertTrue(bytes <= 2200)
        assertEquals(RunStatus.EXHAUSTED, run.status)
    }

    private class Crash : Error("simulated crash")
    // проверяет неопределённое состояние после сбоя записи, сохранение бюджета и завершённых задач.
    @Test fun `crash after effect is uncertain and retry retains budget and completed tasks`() {
        val rt = runtime(happyReplies()) { point, call -> if (point == "after_execute" && call.id == "write") throw Crash() }
        val id = create(rt)
        assertFailsWith<Crash> { rt.drive(id) }
        assertEquals(fixed, Files.readString(workspace().resolve("order.py")))
        val saved = store.load(id)
        val bytes = saved.spent.resultBytes
        val fresh = runtime(happyReplies())
        assertEquals(RunStatus.UNCERTAIN, fresh.drive(id).status)
        assertTrue(fresh.recoveryDiff(id).contains("+    if not"))
        assertFails { fresh.rollback(id) }
        assertFails { fresh.recover(id, "retry", null) }
        fresh.recover(id, "retry", true)
        val done = fresh.drive(id)
        assertEquals(RunStatus.COMPLETED, done.status)
        assertEquals(2, done.calls.single { it.request.id == "write" }.attempts.size)
        assertEquals(1, done.calls.single { it.request.id == "read" }.attempts.size)
        assertTrue(done.spent.resultBytes >= bytes)
        fresh.rollback(id)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
    }

    // проверяет сохранение списанного бюджета при сбое перед началом выполнения действия.
    @Test fun `crash after budget debit before action spends budget permanently`() {
        val rt = runtime(happyReplies()) { point, call -> if (point == "before_execute" && call.id == "write") throw Crash() }
        val id = create(rt); assertFailsWith<Crash> { rt.drive(id) }
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        val spent = json.toJson(store.load(id).spent)
        val fresh = runtime(happyReplies())
        fresh.drive(id)
        assertEquals(spent, json.toJson(store.load(id).spent))
        fresh.recover(id, "fail", null)
        assertEquals(spent, json.toJson(store.load(id).spent))
        assertFalse(result(store.load(id), "write").ok)
    }

    // проверяет запрет повторения неопределённой команды bash и возможность остановки запуска.
    @Test fun `uncertain Bash cannot be retried and can be aborted`() {
        val rt = runtime(happyReplies()) { point, call -> if (point == "after_execute" && call.id == "bash") throw Crash() }
        val id = create(rt); assertFailsWith<Crash> { rt.drive(id) }
        val fresh = runtime(happyReplies())
        assertFails { fresh.recover(id, "retry", null) }
        assertEquals(RunStatus.FAILED, fresh.recover(id, "abort", null).status)
    }

    // проверяет остановку при чужих изменениях и отсутствие частичного отката при конфликте.
    @Test fun `external changes block next write and rollback never partially overwrites on conflict`() {
        val rt = runtime(happyReplies()); val id = create(rt)
        Files.writeString(workspace().resolve("external.txt"), "external")
        assertEquals(RunStatus.CONFLICT, rt.drive(id).status)
        assertEquals(broken, Files.readString(workspace().resolve("order.py")))
        Files.delete(workspace().resolve("external.txt"))
        assertEquals(RunStatus.COMPLETED, rt.drive(id).status)
        Files.writeString(workspace().resolve("order.py"), "external edit")
        assertFails { runtime(happyReplies()).rollback(id) }
        assertEquals("external edit", Files.readString(workspace().resolve("order.py")))
    }

    // проверяет журнал создания и удаления файлов, сохраняя посторонние файлы при откате.
    @Test fun `creation deletion journal survives approval and rollback preserves unrelated files`() {
        Files.writeString(workspace().resolve("old.txt"), "original")
        val rt = runtime(listOf(plan(task("create", "file_written", "new.txt"), task("delete", "file_deleted", "old.txt", listOf("create"))),
            reply(call("create", "write_file", "path" to "new.txt", "content" to "new")), finish("done-create", "create"),
            reply(call("delete", "delete_file", "path" to "old.txt")), finish("done-delete", "delete"), Message("assistant", "Done")))
        val id = create(rt)
        assertEquals(RunStatus.WAITING_ACTION, rt.drive(id).status)
        assertTrue(Files.exists(workspace().resolve("old.txt")))
        rt.decideAction(id, true)
        assertEquals(RunStatus.COMPLETED, rt.drive(id).status)
        assertFalse(Files.exists(workspace().resolve("old.txt")))
        Files.writeString(workspace().resolve("old.txt"), "external")
        assertFails { rt.rollback(id) }
        assertEquals("new", Files.readString(workspace().resolve("new.txt")))
        assertEquals("external", Files.readString(workspace().resolve("old.txt")))
        Files.delete(workspace().resolve("old.txt"))
        Files.writeString(workspace().resolve("unrelated.txt"), "user")
        rt.rollback(id)
        assertFalse(Files.exists(workspace().resolve("new.txt")))
        assertEquals("original", Files.readString(workspace().resolve("old.txt")))
        assertEquals("user", Files.readString(workspace().resolve("unrelated.txt")))
    }

    // проверяет, что зависимости и результаты задач подтверждаются действиями, а не словами.
    @Test fun `dependencies and evidence cannot be satisfied by model declarations`() {
        val bad = runtime(listOf(plan(task("a", deps = listOf("missing")))))
        val rejected = bad.drive(create(bad))
        assertNull(rejected.plan)
        assertFalse(result(rejected, "plan").ok)
        val rt = runtime(listOf(plan(task()), finish("fake", "not-a-call"), Message("assistant", "Everything is finished")))
        val run = rt.drive(create(rt))
        assertFalse(run.plan!!.steps.single().done)
        assertFalse(result(run, "fake").ok)
        assertNotEquals(RunStatus.COMPLETED, run.status)
    }

    // проверяет отказ пользователя от присвоения изменений после сбоя и их сохранение.
    @Test fun `user may disown uncertain changes and rollback leaves them alone`() {
        val rt = runtime(happyReplies()) { point, call -> if (point == "after_execute" && call.id == "write") throw Crash() }
        val id = create(rt)
        assertFailsWith<Crash> { rt.drive(id) }
        val fresh = runtime(happyReplies())
        fresh.recover(id, "abort", false)
        assertTrue(store.load(id).journal.isEmpty())
        fresh.rollback(id)
        assertEquals(fixed, Files.readString(workspace().resolve("order.py")))
    }

    // проверяет ограничение времени bash и общего размера вывода обоих потоков.
    @Test fun `Bash timeout and combined stdout stderr limits are enforced`() {
        val p = Policy.load(workspace().toString(), config(timeout = 1, output = 1024).toString())
        val timeout = Tools.execute(call("sleep", "Bash", "command" to "sleep 2", "cwd" to "."), p, 1024)
        assertEquals(124, timeout.exitCode)
        Files.writeString(workspace().resolve("test_noise.py"), "import unittest\nclass T(unittest.TestCase):\n    def test_noise(self):\n        print('x' * 100000)\n")
        val noisy = Tools.execute(call("noise", "Bash", "command" to "python3 -m unittest -v", "cwd" to "."), p, 1024)
        assertTrue(noisy.truncated)
        assertTrue(noisy.stdout.orEmpty().toByteArray().size + noisy.stderr.toByteArray().size <= 1024)
    }
}
