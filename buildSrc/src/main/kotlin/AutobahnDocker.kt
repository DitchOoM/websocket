import org.gradle.api.DefaultTask
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import javax.inject.Inject

/**
 * Where the running fuzzingserver is, handed from [AutobahnDockerTask] to the test and validation
 * tasks through `build/autobahn/server.properties` (the host port is chosen by the container
 * runtime, so it is only known once the container is up).
 */
object AutobahnServerState {
    fun file(projectDir: File): File = File(projectDir, "build/autobahn/server.properties")

    fun write(projectDir: File, host: String, port: Int, container: String, runtime: String, reportsDir: File) {
        val f = file(projectDir)
        f.parentFile.mkdirs()
        f.writeText(
            "host=$host\nport=$port\ncontainer=$container\nruntime=$runtime\nreportsDir=${reportsDir.absolutePath}\n"
        )
    }

    fun read(projectDir: File): Map<String, String> {
        val f = file(projectDir)
        if (!f.exists()) return emptyMap()
        return f.readLines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    }
}

abstract class AutobahnDockerTask : DefaultTask() {
    @Inject
    abstract fun getWorkerExecutor(): WorkerExecutor

    @TaskAction
    fun runDocker() {
        val workQueue = getWorkerExecutor().noIsolation()
        workQueue.submit(AutobahnDockerContainer::class.java) { parameters ->
            parameters.projectDir = project.projectDir
        }
    }
}

interface AutobahnDockerParams : WorkParameters {
    var projectDir: File
}

abstract class AutobahnDockerContainer : WorkAction<AutobahnDockerParams> {
    override fun execute() {
        // One container per checkout (name derived from the project path): a second checkout, or a
        // second CI job on the same machine, gets its own container and its own host port instead
        // of removing this one. AUTOBAHN_CONTAINER_NAME / AUTOBAHN_REPORTS_DIR override both.
        val containerName =
            System.getenv("AUTOBAHN_CONTAINER_NAME")
                ?: "fuzzingserver-" + Integer.toHexString(parameters.projectDir.absolutePath.hashCode())
        val reportsRoot = System.getenv("AUTOBAHN_REPORTS_DIR")?.let { File(it) }
            ?: File(parameters.projectDir, ".docker/reports")
        AutobahnServerState.file(parameters.projectDir).delete()
        // Port of an already-running remote server (AUTOBAHN_HOST); the local container's port is
        // chosen by the runtime below.
        val remotePort = System.getenv("AUTOBAHN_PORT")?.toIntOrNull() ?: 9001
        val remoteHost = System.getenv("AUTOBAHN_HOST")
        // Image + runtime overrides, mirroring .github/scripts/start_fuzzingserver.sh.
        // AUTOBAHN_IMAGE selects the multi-arch Alpine image built from .docker/autobahn
        // (native arm64); default stays the historical amd64-only Docker Hub image.
        // CONTAINER_RUNTIME supports `container` (Apple Containerization) and podman.
        val image = System.getenv("AUTOBAHN_IMAGE") ?: "crossbario/autobahn-testsuite"
        val runtime = System.getenv("CONTAINER_RUNTIME") ?: "docker"

        // Check if remote server is available first (e.g., tailscale host)
        if (!remoteHost.isNullOrEmpty() && isServerReady(remoteHost, remotePort)) {
            println("Using remote Autobahn server at $remoteHost:$remotePort")
            AutobahnServerState.write(parameters.projectDir, remoteHost, remotePort, "", runtime, reportsRoot)
            return
        }

        // Always restart the container with clean reports.
        // Gradle executes this task once per invocation, so multiple platforms
        // (JVM + Linux) share the same fresh container within a single build.

        // 1. Stop and remove existing container (if any)
        try {
            ProcessBuilder(runtime, "stop", containerName)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        } catch (e: Exception) { /* container may not exist */ }
        try {
            ProcessBuilder(runtime, "rm", containerName)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        } catch (e: Exception) { /* container may not exist */ }

        // 2. Clean stale reports (files owned by root from Docker bind mount)
        reportsRoot.mkdirs()
        val reportsDir = reportsRoot.absolutePath
        try {
            val cleanProcess = ProcessBuilder(
                runtime, "run", "--rm",
                "-v", "$reportsDir:/reports",
                "alpine", "sh", "-c", "rm -rf /reports/clients/*"
            )
                .redirectErrorStream(true)
                .start()
            cleanProcess.waitFor()
            println("Cleaned stale Autobahn reports")
        } catch (e: Exception) {
            println("Warning: Could not clean reports: ${e.message}")
        }

        // 3. Start fresh container
        println("Starting Autobahn fuzzing server...")
        println("  config: ${parameters.projectDir.absolutePath}/.docker/config:/config")
        println("  reports: $reportsDir:/reports")

        // Start the container in detached mode with memory limits, mirroring
        // .github/scripts/start_fuzzingserver.sh: the PyPy-based crossbario image keeps the
        // proven 8g (+6g swap) for its in-memory wire logs; the in-repo Alpine/CPython image
        // peaks at ~340 MiB for a full 517-case single-agent run, so 2g is ~6x headroom.
        // Apple `container` sizes a per-container VM with -m and has no --memory-swap.
        val isUpstreamImage = image.startsWith("crossbario/")
        val memory = System.getenv("AUTOBAHN_MEMORY") ?: if (isUpstreamImage) "8g" else "2g"
        val memorySwap = System.getenv("AUTOBAHN_MEMORY_SWAP") ?: if (isUpstreamImage) "14g" else "3g"
        val memoryArgs =
            if (runtime == "container") {
                listOf("-m", memory)
            } else {
                listOf("--memory=$memory", "--memory-swap=$memorySwap")
            }
        // Let the runtime choose a free host port (`-p 9001` publishes the container's 9001 on a random
        // one) and read it back with `<runtime> port`. Apple `container` cannot pick one, so for it
        // we ask the OS for a free port and publish exactly that.
        val publish = if (runtime == "container") "${freePort()}:9001" else "9001"
        val process = ProcessBuilder(
            listOf(runtime, "run", "-d", "--rm") + memoryArgs + listOf(
                "-v", "${parameters.projectDir.absolutePath}/.docker/config:/config",
                "-v", "$reportsDir:/reports",
                "-p", publish,
                "--name", containerName,
                image
            )
        )
            .redirectErrorStream(true)
            .start()

        val exitCode = process.waitFor()
        if (exitCode != 0) {
            val output = process.inputStream.bufferedReader().readText()
            println("Warning: Docker container may have failed to start: $output")
        }

        val port = if (runtime == "container") {
            publish.substringBefore(':').toInt()
        } else {
            publishedPort(runtime, containerName)
        }

        // Wait until wstest SERVES (the runtime's port proxy binds the host port before the server
        // inside listens, so a TCP connect is not enough: poll for a real HTTP response). Readiness,
        // not a deadline: keep polling while the container is alive, fail as soon as it has exited.
        while (!isServerReady("127.0.0.1", port)) {
            if (!isContainerRunning(runtime, containerName)) {
                throw RuntimeException("Autobahn container $containerName exited before it became ready")
            }
            Thread.sleep(500)
        }
        AutobahnServerState.write(parameters.projectDir, "127.0.0.1", port, containerName, runtime, reportsRoot)
        println("Autobahn fuzzing server is ready on port $port (container $containerName)")
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** Host port the runtime published for the container's 9001 (`docker port` prints `0.0.0.0:49153`). */
    private fun publishedPort(runtime: String, container: String): Int {
        val p = ProcessBuilder(runtime, "port", container, "9001/tcp").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out.lineSequence().firstOrNull { it.isNotBlank() }?.substringAfterLast(':')?.trim()?.toIntOrNull()
            ?: throw RuntimeException("Could not read the published port of $container: $out")
    }

    private fun isContainerRunning(runtime: String, container: String): Boolean {
        val args = if (runtime == "container") listOf(runtime, "list") else listOf(runtime, "ps", "--format", "{{.Names}}")
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out.lineSequence().any { line -> line.trim().split(Regex("\\s+")).firstOrNull() == container }
    }

    private fun isServerReady(host: String, port: Int): Boolean {
        return try {
            val url = URL("http://$host:$port")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 2000
            connection.readTimeout = 2000
            connection.requestMethod = "GET"
            val responseCode = connection.responseCode
            connection.disconnect()
            responseCode in 200..499 // Any response means server is up
        } catch (e: Exception) {
            false
        }
    }
}
