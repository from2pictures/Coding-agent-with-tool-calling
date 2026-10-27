package agent

import entity.Message
import entity.ProposedCall
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CodexModelTest {
    @TempDir lateinit var temp: Path

    // создаёт временную исполняемую программу, которая заменяет codex во время проверок.
    private fun executable(body: String): String {
        val script = temp.resolve("codex-test")
        Files.writeString(script, "#!/usr/bin/env python3\nimport json,sys,pathlib,os,time\n" + body.trimIndent() + "\n")
        check(script.toFile().setExecutable(true))
        return script.toString()
    }

    // проверяет передачу истории и схем без ключей, сохраняя только предложения действий.
    @Test fun `process receives history and schemas without API credentials and returns proposals only`() {
        val captured = temp.resolve("captured.json")
        val binary = executable("""
            args=sys.argv[1:]
            data=json.load(sys.stdin)
            pathlib.Path(${json.toJson(captured.toString())}).write_text(json.dumps({"args":args,"data":data,"env":list(os.environ),"cwd":os.getcwd()}))
            result={"content":"", "calls":[{"id":"read-1","name":"read_file","arguments":"{\"path\":\"order.py\"}"},{"id":"read-2","name":"read_file","arguments":"{\"path\":\"test_order.py\"}"}]}
            pathlib.Path(args[args.index('--output-last-message')+1]).write_text(json.dumps(result))
            print(json.dumps({"type":"item.completed","item":{"type":"error","message":"Configured approval policy replaced by stricter managed requirements"}}))
            print(json.dumps({"type":"item.completed","item":{"type":"agent_message","text":json.dumps(result)}}))
            print('{"type":"turn.completed"}')
        """)
        val history = listOf(Message("user", "inspect"), Message("assistant", calls = listOf(ProposedCall("old", "list_files", "{}"))),
            Message("tool", "order.py", callId = "old"))
        val reply = CodexModel(binary, model = null).reply(history, Tools.specs)
        assertEquals(listOf("read-1", "read-2"), reply.calls.map { it.id })
        assertEquals("assistant", reply.role)
        val sent = obj(Files.readString(captured))
        assertEquals(json.toJsonTree(history), sent.getAsJsonObject("data")["messages"])
        assertEquals(json.toJsonTree(Tools.specs), sent.getAsJsonObject("data")["available_tools"])
        val args = sent.getAsJsonArray("args").map { it.asString }
        assertEquals("read-only", args[args.indexOf("--sandbox") + 1])
        assertTrue("--ignore-user-config" in args)
        assertTrue("--ephemeral" in args)
        for (feature in listOf("shell_tool", "apps", "plugins", "hooks", "multi_agent")) {
            assertEquals("--disable", args[args.indexOf(feature) - 1])
        }
        val env = sent.getAsJsonArray("env").map { it.asString }
        assertTrue(listOf("OPENAI_API_KEY", "OPENAI_BASE_URL", "CODEX_API_KEY", "MONGODB_URI").none { it in env })
        assertFalse(Files.exists(Path.of(sent["cwd"].asString)))
    }

    // проверяет отклонение ошибки codex и попытки выполнения его собственных инструментов.
    @Test fun `failed turn and own Codex tools cannot masquerade as successful reply`() {
        for (event in listOf("""{"type":"turn.failed"}""",
            """{"type":"item.completed","item":{"type":"command_execution"}}""")) {
            val binary = executable("""
                args=sys.argv[1:]
                sys.stdin.read()
                pathlib.Path(args[args.index('--output-last-message')+1]).write_text('{"content":"done","calls":[]}')
                print(${json.toJson(event)})
                print('{"type":"turn.completed"}')
            """)
            val error = assertFails { CodexModel(binary, model = null).reply(listOf(Message("user", "hello")), emptyList()) }
            if (event.contains("turn.failed")) assertTrue((error as ModelRequestException).retryable)
            else assertTrue(error.message.orEmpty().contains("собственный инструмент"))
        }
    }

    // проверяет отклонение неполного ответа json и неуспешного завершения процесса codex.
    @Test fun `incomplete JSON and nonzero exit are rejected`() {
        for (exit in listOf(0, 7)) {
            val binary = executable("""
                args=sys.argv[1:]
                sys.stdin.read()
                pathlib.Path(args[args.index('--output-last-message')+1]).write_text('{"content":"incomplete"}')
                print('{"type":"turn.completed"}')
                sys.exit($exit)
            """)
            val error = assertFails { CodexModel(binary, model = null).reply(emptyList(), emptyList()) }
            if (exit == 7) assertTrue((error as ModelRequestException).retryable)
            else assertTrue(error.message.orEmpty().contains("поля ответа"))
        }
    }

    // проверяет остановку зависшего процесса codex и возможность повторного запроса модели.
    @Test fun `timeout stops the child process and preserves a retryable failure`() {
        val pid = temp.resolve("pid")
        val binary = executable("""
            sys.stdin.read()
            pathlib.Path(${json.toJson(pid.toString())}).write_text(str(os.getpid()))
            time.sleep(30)
        """)
        val error = assertFailsWith<ModelRequestException> {
            CodexModel(binary, model = null, timeoutSeconds = 1).reply(emptyList(), emptyList())
        }
        assertTrue(error.retryable)
        val child = ProcessHandle.of(Files.readString(pid).toLong())
        child.ifPresent { it.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS) }
        assertFalse(child.map { it.isAlive }.orElse(false))
    }

    // проверяет, что обрезанный вывод процесса не принимается за полный ответ модели.
    @Test fun `truncated process output cannot be accepted as a complete model response`() {
        val binary = executable("""
            args=sys.argv[1:]
            sys.stdin.read()
            pathlib.Path(args[args.index('--output-last-message')+1]).write_text('{"content":"done","calls":[]}')
            print('x' * 1100000)
            print('{"type":"turn.completed"}')
        """)
        val error = assertFailsWith<ModelRequestException> {
            CodexModel(binary, model = null).reply(emptyList(), emptyList())
        }
        assertFalse(error.retryable)
        assertTrue(error.message.orEmpty().contains("превысил"))
    }
}
