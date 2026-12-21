actual fun agentName(): String =
    try {
        Class.forName("android.os.Build")
        "Android"
    } catch (e: ClassNotFoundException) {
        "JVM"
    }

actual fun autobahnHost(): String = System.getenv("AUTOBAHN_HOST") ?: "localhost"

actual fun autobahnPort(): Int =
    System.getenv("AUTOBAHN_PORT")?.toIntOrNull()
        ?: instrumentationArgument("autobahnPort")?.toIntOrNull()
        ?: 9001

// Android instrumented tests cannot see the host's environment: the build passes the port as an
// instrumentation argument. Read through reflection so the JVM test classpath needs no androidx.test.
private fun instrumentationArgument(name: String): String? =
    try {
        val registry = Class.forName("androidx.test.platform.app.InstrumentationRegistry")
        val args = registry.getMethod("getArguments").invoke(null)
        args.javaClass.getMethod("getString", String::class.java).invoke(args, name) as String?
    } catch (_: Throwable) {
        null
    }
