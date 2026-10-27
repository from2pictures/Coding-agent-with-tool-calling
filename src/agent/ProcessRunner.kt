package agent

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ProcessOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean
)

// запускает процесс, собирает его вывод и ограничивает время работы и размер.
fun runProcess(builder: ProcessBuilder, timeoutSeconds: Long, maxBytes: Int): ProcessOutput {
    val process = builder.start()
    process.outputStream.close()
    // принудительно завершает запущенный процесс и его дочерние процессы при остановке.
    fun stop() {
        process.descendants().forEach { it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
    }

    val shutdownHook = Thread { stop() }
    Runtime.getRuntime().addShutdownHook(shutdownHook)
    val readers = Executors.newFixedThreadPool(2) { Thread(it, "process-output").apply { isDaemon = true } }
    val lock = Any()
    var remaining = maxBytes
    var truncated = false

    // читает поток вывода в отдельном потоке, соблюдая общий предел размера.
    fun read(stream: InputStream) = readers.submit<String> {
        stream.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                synchronized(lock) {
                    val keep = minOf(count, remaining)
                    output.write(buffer, 0, keep)
                    remaining -= keep
                    if (keep < count) truncated = true
                }
            }
            output.toString(Charsets.UTF_8)
        }
    }

    val stdout = read(process.inputStream)
    val stderr = read(process.errorStream)
    try {
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            stop()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val out = stdout.get(5, TimeUnit.SECONDS)
        val err = stderr.get(5, TimeUnit.SECONDS)
        return ProcessOutput(if (finished) process.exitValue() else 124, out, err, truncated, !finished)
    } finally {
        stop()
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        process.inputStream.close()
        process.errorStream.close()
        readers.shutdownNow()
    }
}
