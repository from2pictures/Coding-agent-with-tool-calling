package agent

import domain.ExecutionMode
import domain.RunPhase
import domain.RunStatus
import entity.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.io.IOException

class AgentRuntime(
    private val store: Store, private val model: Model,
    private val fault: (String, ProposedCall) -> Unit = { _, _ -> },
    private val output: (String) -> Unit = ::println,
    private val extensions: List<ToolSpec> = emptyList(),
    private val dispatch: (ProposedCall) -> ToolResult = { error("Unknown extension") },
    private val event: (String, Any) -> Unit = { _, _ -> }
) {
    // создаёт запуск, сохраняет исходные файлы, задачу пользователя и первые сообщения.
    fun create(task: String, workspace: Path, policyFile: Path, mode: ExecutionMode, planMode: Boolean, limits: Limits = Limits(), id: java.util.UUID = java.util.UUID.randomUUID()): AgentRun {
        require(task.isNotBlank())
        require(listOf(limits.modelRequests, limits.toolCalls, limits.sideEffects, limits.resultBytes).all { it >= 0 })
        val run = AgentRun(id = id, userTask = task, workspaceRoot = workspace.toRealPath().toString(), policyPath = policyFile.toRealPath().toString(),
            mode = mode, requirePlanApproval = planMode, limits = limits)
        val policy = policy(run)
        run.expectedTree = Journal(policy).snapshot()
        run.messages += Prompts.initial
        run.messages += Message("user", task)
        store.save(run)
        return run
    }

    // продолжает запуск, по очереди запрашивая модель и выполняя предложенные действия.
    fun drive(id: String): AgentRun {
        val run = store.load(id)
        if (run.status in setOf(RunStatus.CONFLICT, RunStatus.WAITING_MODEL) ||
            (run.status == RunStatus.FAILED && run.pending.isEmpty() &&
                (run.note.startsWith("ошибка модели:") || run.note.startsWith("Model request failed:")))) {
            run.status = RunStatus.RUNNING
            store.save(run)
        }
        if (run.status == RunStatus.RUNNING) run.note = ""
        while (run.status == RunStatus.RUNNING) {
            if (run.pending.isNotEmpty()) executeNext(run)
            else askModel(run)
        }
        return run
    }

    // проверяет бюджет, передаёт модели историю и доступные инструменты, принимает ответ.
    private fun askModel(run: AgentRun) {
        if (run.spent.modelRequests >= run.limits.modelRequests) {
            exhaust(run, "modelRequests")
            return
        }
        val policy = policy(run)
        val task = currentTask(run)
        run.messages += Prompts.context(run, task, evidenceCalls(run), policy.config)
        run.spent.modelRequests++
        store.save(run)
        output("запрос к модели ${run.spent.modelRequests}/${run.limits.modelRequests}; после остановки: ./agent resume ${run.id}")
        val availableTools = Tools.specs.filter {
            if (run.phase == RunPhase.PLANNING) it.name in setOf("read_file", "list_files", "submit_plan")
            else task != null && (it.name == "finish_task" || it.name in task.tools)
        }
        val reply = try {
            event("model_call", mapOf("number" to run.spent.modelRequests))
            model.reply(run.messages.toList(), availableTools + extensions)
        } catch (e: Exception) {
            val retryable = e is IOException || e is InterruptedException || (e is ModelRequestException && e.retryable)
            saveStatus(run, if (retryable) RunStatus.WAITING_MODEL else RunStatus.FAILED, "ошибка модели: ${e.message}")
            return
        }
        event("usage", reply.usage.orEmpty())
        acceptReply(run, reply)
    }

    // сохраняет ответ модели, добавляет действия в очередь или завершает запуск.
    private fun acceptReply(run: AgentRun, reply: Message) {
        require(reply.role == "assistant") { "Model must return assistant message" }
        run.messages += reply
        if (reply.calls.isNotEmpty()) acceptBatch(run, reply.calls)
        else if (run.phase == RunPhase.EXECUTION && run.plan!!.steps.all { it.done }) {
            run.phase = RunPhase.FINISHED
            saveStatus(run, RunStatus.COMPLETED, reply.content)
        } else if (run.phase == RunPhase.PLANNING && run.plan == null && reply.content.isNotBlank()) {
            run.phase = RunPhase.FINISHED
            saveStatus(run, RunStatus.ANSWERED, reply.content)
        } else {
            run.messages += Message("user", "Work is incomplete. Submit a structured plan or complete the current task with tool evidence.")
            store.save(run)
        }
    }

    // проверяет бюджет всей пачки вызовов и сохраняет их в очередь.
    private fun acceptBatch(run: AgentRun, requests: List<ProposedCall>) {
        val newCalls = requests.distinctBy { it.id }.filter { proposal -> run.calls.none { it.request.id == proposal.id } }
        val effects = newCalls.count { Tools.sideEffect(it.name) }
        val exceeded = when {
            run.spent.toolCalls.toLong() + requests.size > run.limits.toolCalls -> "toolCalls"
            run.spent.sideEffects.toLong() + effects > run.limits.sideEffects -> "sideEffects"
            run.spent.resultBytes.toLong() + requests.size * 1024L > run.limits.resultBytes -> "resultBytes"
            else -> null
        }
        if (exceeded != null) {
            exhaust(run, "$exceeded: entire batch rejected")
            return
        }
        if (requests.any { it.id.isBlank() || it.id.length > 256 }) {
            saveStatus(run, RunStatus.FAILED, "Protocol error: invalid tool_call_id")
            return
        }
        run.spent.toolCalls += requests.size
        run.spent.sideEffects += effects
        val controlInBatch = requests.size > 1 && requests.any { it.name in setOf("submit_plan", "finish_task") }
        newCalls.forEach { run.calls += Call(it, if (run.phase == RunPhase.EXECUTION) currentTask(run)?.id else null,
            state = if (controlInBatch) CallState.INVALID_BATCH else CallState.QUEUED) }
        requests.forEach { event("tool_call", it) }
        run.pending += requests
        store.save(run)
    }

    // проверяет и выполняет очередное действие, сохраняя начало попытки и результат.
    private fun executeNext(run: AgentRun) {
        val request = run.pending.first()
        val call = run.calls.first { it.request.id == request.id }
        if (call.request.name != request.name || !sameArguments(call.request.arguments, request.arguments)) {
            emitWithoutExecution(run, request, null, ToolResult(false, "Protocol error: reused tool_call_id with different name/arguments"))
            return
        }
        if (call.state == CallState.DONE) {
            emitWithoutExecution(run, request, null, call.result!!)
            return
        }
        if (call.state == CallState.STARTED) {
            saveStatus(run, RunStatus.UNCERTAIN, "Uncertain call ${request.id}; inspect recovery changes and explicitly recover")
            return
        }
        val policy = policy(run)
        try {
            policy.validate(run, request, extensions)
            require(call.state != CallState.INVALID_BATCH) { "submit_plan/finish_task must be called alone" }
            if (run.phase == RunPhase.EXECUTION) {
                val task = currentTask(run) ?: error("No runnable task")
                require(call.taskId == task.id) { "Call belongs to a different/completed task" }
                require(request.name == "finish_task" || extensions.any { it.name == request.name } || request.name in task.tools) { "Tool is not declared for this task" }
            }
        } catch (e: Exception) {
            emitWithoutExecution(run, request, call, ToolResult(false, "Rejected: ${e.message}"))
            return
        }
        if (policy.approval(run, request.name) && !call.approved) {
            saveStatus(run, RunStatus.WAITING_ACTION, "Approval required: ${json.toJson(request)}")
            return
        }
        val journal = Journal(policy)
        if (Tools.sideEffect(request.name)) {
            val before = journal.snapshot()
            if (before != run.expectedTree) {
                saveStatus(run, RunStatus.CONFLICT, "External changes before action: ${Journal.changed(run.expectedTree, before)}")
                return
            }
        }
        val cap = capacity(run, policy)
        if (cap < 1024) {
            exhaust(run, "resultBytes")
            return
        }
        val attempt = Attempt(reservedBytes = cap)
        call.attempts += attempt
        call.state = CallState.STARTED
        run.spent.resultBytes += cap
        store.save(run)
        fault("before_execute", request)
        val result = executeTool(run, request, policy, journal, cap) ?: return
        fault("after_execute", request)
        result.facts["call_id"] = request.id
        val fitted = fit(result, cap)
        run.spent.resultBytes -= cap - resultSize(fitted)
        attempt.state = AttemptState.DONE
        attempt.result = fitted
        call.state = CallState.DONE
        call.result = fitted
        appendResult(run, request, fitted)
        val recent = run.calls.takeLast(3)
        if (run.status == RunStatus.RUNNING && request.name == "write_file" && recent.size == 3 && recent.all {
                it.taskId == call.taskId && it.state == CallState.DONE && it.result?.ok == true &&
                    it.request.name == request.name && sameArguments(it.request.arguments, request.arguments)
            }) {
            run.status = RunStatus.WAITING_MODEL
            run.note = "модель повторила одну запись трижды. запуск приостановлен, чтобы сохранить лимит. смени модель в .env и используй resume либо отмени изменения через rollback."
        }
        store.save(run)
        report(run, request, fitted)
    }

    // выполняет выбранный инструмент и записывает фактические изменения файлов в журнал.
    private fun executeTool(run: AgentRun, request: ProposedCall, policy: Policy, journal: Journal, capacity: Int): ToolResult? {
        val before = run.expectedTree
        var result = try {
            when (request.name) {
                "submit_plan" -> submitPlan(run, request, policy)
                "finish_task" -> finishTask(run, request, policy)
                else -> if (extensions.any { it.name == request.name }) dispatch(request) else Tools.execute(request, policy, capacity)
            }
        } catch (e: Exception) { ToolResult(false, "Tool error: ${e.message}") }
        if (Tools.sideEffect(request.name)) {
            val after = try { journal.snapshot() } catch (e: Exception) {
                saveStatus(run, RunStatus.UNCERTAIN, "Cannot snapshot after action: ${e.message}")
                return null
            }
            journal.record(run, after)
            result.facts["treeHash"] = Journal.fingerprint(after)
            val protectedChanges = Journal.changed(before, after).filter { name -> runCatching { policy.path(name, true) }.isFailure }
            if (protectedChanges.isNotEmpty()) {
                result = result.copy(ok = false)
                run.status = RunStatus.FAILED
                run.note = "Command changed protected files: $protectedChanges. Inspect diff."
            }
        }
        return result
    }

    // вычисляет доступный размер ответа с учётом бюджета и оставшейся очереди.
    private fun capacity(run: AgentRun, policy: Policy) = minOf(policy.config.maxOutputBytes,
        run.limits.resultBytes - run.spent.resultBytes - (run.pending.size - 1).coerceAtLeast(0) * 1024)
    // подсчитывает размер результата инструмента в байтах после преобразования в json.
    private fun resultSize(result: ToolResult) = json.toJson(result).toByteArray().size
    // добавляет результат инструмента в историю сообщений и удаляет ожидающий вызов.
    private fun appendResult(run: AgentRun, request: ProposedCall, result: ToolResult) {
        event("tool_result", mapOf("id" to request.id, "name" to request.name, "result" to result))
        run.messages += Message("tool", json.toJson(result), callId = request.id)
        check(run.pending.removeAt(0) == request)
    }
    // возвращает сохранённый результат или ошибку без повторного выполнения самого инструмента.
    private fun emitWithoutExecution(run: AgentRun, request: ProposedCall, call: Call?, result: ToolResult) {
        val cap = capacity(run, policy(run))
        if (cap < 1024) {
            exhaust(run, "resultBytes")
            return
        }
        val fitted = fit(result.copy(facts = LinkedHashMap(result.facts)), cap)
        run.spent.resultBytes += resultSize(fitted)
        if (call != null) {
            call.state = CallState.DONE
            call.result = fitted
        }
        appendResult(run, request, fitted)
        store.save(run)
        report(run, request, fitted)
    }

    // показывает результат действия: ошибку, список задач или сообщение об успехе.
    private fun report(run: AgentRun, request: ProposedCall, result: ToolResult) {
        if (!result.ok) output("${request.name}: ошибка: ${result.output}")
        else if (request.name in setOf("submit_plan", "finish_task")) output(checklist(run))
        else output("${request.name}: готово")
    }

    // находит последние успешные вызовы инструментов, которые относятся к текущей задаче.
    private fun evidenceCalls(run: AgentRun): List<Call> {
        val task = currentTask(run) ?: return emptyList()
        return run.calls.filter { it.taskId == task.id && it.state == CallState.DONE && it.result?.ok == true }.takeLast(8)
    }

    // проверяет задачи и зависимости плана, затем сохраняет его для выполнения.
    private fun submitPlan(run: AgentRun, request: ProposedCall, policy: Policy): ToolResult {
        val plan = json.fromJson(request.arguments, Plan::class.java)
        val seen = mutableSetOf<String>()
        plan.steps.forEach { step ->
            require(step.id.length <= 128 && step.id !in seen) { "Task IDs must be unique" }
            require(step.dependencies.all { it in seen }) { "Dependencies must reference earlier tasks (no cycles)" }
            val expectedTool = when (step.check.kind) {
                "file_read" -> "read_file"
                "file_written" -> "write_file"
                "file_deleted" -> "delete_file"
                "tests_passed" -> "Bash"
                else -> error("Unsupported evidence check")
            }
            require(expectedTool in step.tools) { "Task must include its evidence tool" }
            policy.path(step.check.path, step.check.kind in setOf("file_written", "file_deleted"))
            seen += step.id
        }
        run.plan = plan
        if (run.requirePlanApproval) {
            run.status = RunStatus.WAITING_PLAN; run.note = "Approve or reject the saved plan"
        } else {
            run.phase = RunPhase.EXECUTION
            run.events += "${Instant.now()}: plan accepted by direct execution mode"
        }
        return ToolResult(output = if (run.requirePlanApproval) "Plan saved; waiting for user" else "Plan accepted; start the first task")
    }

    // завершает текущую задачу только после проверки файла или результата тестов.
    private fun finishTask(run: AgentRun, request: ProposedCall, policy: Policy): ToolResult {
        val task = currentTask(run) ?: error("No runnable task")
        val evidenceId = obj(request.arguments)["evidence_call_id"].asString
        val evidence = run.calls.find { it.request.id == evidenceId }
            ?: error("Unknown evidence_call_id '$evidenceId'. Copy an exact successful call ID: ${evidenceCalls(run).map { it.request.id }}")
        require(evidence.state == CallState.DONE && evidence.taskId == task.id && evidence.result?.ok == true) { "Evidence must be a successful call of this task" }
        val result = evidence.result!!
        val expectedPath = policy.path(task.check.path)
        val args = obj(evidence.request.arguments)
        when (task.check.kind) {
            "file_read", "file_written" -> {
                val tool = if (task.check.kind == "file_read") "read_file" else "write_file"
                require(evidence.request.name == tool && !result.truncated && policy.path(args["path"].asString) == expectedPath) {
                    "Task ${task.id} requires successful $tool for '${task.check.path}'; call '$evidenceId' refers to ${evidence.request.name} '${result.facts["path"]}'. Choose matching evidence, not another file."
                }
                require(Files.isRegularFile(expectedPath) && sha(Files.readAllBytes(expectedPath)) == result.facts["hash"]) { "Evidence is stale" }
            }
            "file_deleted" -> require(evidence.request.name == "delete_file" && policy.path(args["path"].asString) == expectedPath && !Files.exists(expectedPath)) {
                "Need a successful delete_file call for '${task.check.path}' and the file must be absent"
            }
            "tests_passed" -> {
                require(evidence.request.name == "Bash" && result.exitCode == 0 &&
                    args["command"].asString.matches(Regex("python3? (?:-B )?-m unittest(?: -v)?")) && policy.path(args["cwd"].asString) == expectedPath) { "Need a successful unittest Bash call" }
                require(result.facts["treeHash"] == Journal.fingerprint(Journal(policy).snapshot())) { "Tests refer to an older workspace" }
                require((result.stdout.orEmpty() + result.stderr).contains(Regex("Ran [1-9][0-9]* tests?"))) { "No tests were reported; use a sufficient output budget" }
            }
        }
        task.done = true
        task.evidence = evidenceId
        return ToolResult(output = "Task ${task.id} completed with evidence $evidenceId")
    }

    // сохраняет решение пользователя по плану и разрешает выполнение либо перепланирование.
    fun decidePlan(id: String, approve: Boolean): AgentRun {
        val run = store.load(id)
        require(run.status == RunStatus.WAITING_PLAN) { "план не ожидает решения: ${run.status}. проверь ./agent status $id; после остановки используй ./agent resume $id" }
        run.note = ""
        run.events += "${Instant.now()}: plan ${if (approve) "approved" else "rejected"} by user"
        run.status = RunStatus.RUNNING
        if (approve) run.phase = RunPhase.EXECUTION
        else {
            run.plan = null
            run.messages += Message("user", "Plan rejected. Inspect further or propose a different plan.")
        }
        store.save(run)
        return run
    }

    // сохраняет разрешение на действие либо возвращает модели причину отказа пользователя.
    fun decideAction(id: String, approve: Boolean, reason: String = "User declined"): AgentRun {
        val run = store.load(id)
        require(run.status == RunStatus.WAITING_ACTION) { "нет действия для подтверждения: ${run.status}. после остановки используй ./agent resume $id" }
        run.note = ""
        val request = run.pending.first()
        val call = run.calls.first { it.request.id == request.id }
        run.events += "${Instant.now()}: ${request.id} ${if (approve) "approved" else "denied: $reason"}"
        run.status = RunStatus.RUNNING
        if (approve) { call.approved = true; store.save(run) }
        else emitWithoutExecution(run, request, call, ToolResult(false, "Permission denied: $reason"))
        return run
    }

    // сравнивает текущие файлы с сохранёнными и показывает изменения после сбоя.
    fun recoveryDiff(id: String): String {
        val run = store.load(id)
        require(run.calls.any { it.state == CallState.STARTED }) { "No uncertain call" }
        val current = Journal(policy(run)).snapshot()
        return Journal.diff(Journal.changed(run.expectedTree, current).associateWith { Change(run.expectedTree[it], current[it]) }).ifEmpty { "No file changes detected" }
    }

    // разрешает неопределённую попытку после сбоя согласно решению пользователя и бюджету.
    fun recover(id: String, decision: String, adopt: Boolean?): AgentRun {
        require(decision in setOf("retry", "fail", "abort"))
        val run = store.load(id)
        val call = run.calls.firstOrNull { it.state == CallState.STARTED } ?: error("No uncertain call")
        val policy = policy(run)
        val journal = Journal(policy)
        val actual = journal.snapshot()
        if (actual != run.expectedTree) require(adopt != null) { "Inspect recovery-diff, then specify --adopt yes|no" }
        if (decision == "retry") {
            require(Tools.repeatable(call.request.name)) { "Bash is not safely repeatable; choose fail or abort" }
            policy.validate(run, call.request)
            require(run.spent.toolCalls < run.limits.toolCalls &&
                (!Tools.sideEffect(call.request.name) || run.spent.sideEffects < run.limits.sideEffects) &&
                run.limits.resultBytes - run.spent.resultBytes >= 1024) { "Insufficient budget for retry; choose fail or abort" }
        }
        journal.record(run, actual, adopt == true)
        run.events += "${Instant.now()}: recovery ${call.request.id}: $decision, adopt=$adopt"
        call.attempts.last().state = AttemptState.UNKNOWN
        run.status = RunStatus.RUNNING
        run.note = ""
        if (decision == "retry") {
            run.spent.toolCalls++
            if (Tools.sideEffect(call.request.name)) run.spent.sideEffects++
            call.state = CallState.QUEUED
            call.approved = false
        } else {
            val result = fit(ToolResult(false, "Uncertain attempt marked unsuccessful by user ($decision)"), call.attempts.last().reservedBytes)
            call.state = CallState.DONE
            call.result = result
            appendResult(run, run.pending.first(), result)
            if (decision == "abort") run.status = RunStatus.FAILED
        }
        store.save(run)
        return run
    }

    // проверяет отсутствие чужих правок, восстанавливает исходные файлы и сохраняет результат.
    fun rollback(id: String): AgentRun {
        val run = store.load(id)
        require(run.calls.none { it.state == CallState.STARTED }) { "Resolve uncertain call and attribute changes before rollback" }
        require(run.status != RunStatus.ROLLED_BACK) { "Already rolled back" }
        val journal = Journal(policy(run))
        journal.preflightRollback(run)
        run.status = RunStatus.ROLLING_BACK
        store.save(run)
        journal.restore(run)
        run.expectedTree = journal.snapshot()
        run.status = RunStatus.ROLLED_BACK
        run.note = "изменения отменены"
        run.events += "${Instant.now()}: rollback requested and completed"
        store.save(run)
        return run
    }

    // записывает новое состояние запуска и пояснение к нему в базу.
    private fun saveStatus(run: AgentRun, status: RunStatus, note: String): AgentRun {
        run.status = status
        run.note = note
        store.save(run)
        return run
    }

    // останавливает запуск при исчерпании бюджета и сохраняет причину этой остановки.
    private fun exhaust(run: AgentRun, why: String) = saveStatus(run, RunStatus.EXHAUSTED, "Budget exhausted: $why")
    // загружает правила доступа к файлам и командам для текущего запуска.
    private fun policy(run: AgentRun) = Policy.load(run.workspaceRoot, run.policyPath)
    // выбирает первую незавершённую задачу, у которой уже выполнены все зависимости.
    private fun currentTask(run: AgentRun): Task? = run.plan?.steps?.firstOrNull { task ->
        !task.done && task.dependencies.all { dep -> run.plan!!.steps.any { it.id == dep && it.done } }
    }
    // показывает задачи плана списком, отмечая завершённые шаги и отсутствие плана.
    fun checklist(run: AgentRun): String = run.plan?.steps?.joinToString("\n") { "[${if (it.done) "x" else " "}] ${it.id}: ${it.description}" } ?: "[ ] Plan not yet submitted"
}
