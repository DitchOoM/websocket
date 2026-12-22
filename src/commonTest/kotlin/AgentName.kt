expect fun agentName(): String

expect fun autobahnHost(): String

/** Host port of the fuzzingserver: `AUTOBAHN_PORT` (set by the start script / Gradle task), default 9001. */
expect fun autobahnPort(): Int
