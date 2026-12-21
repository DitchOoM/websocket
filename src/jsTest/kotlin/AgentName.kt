
import com.ditchoom.websocket.isNodeJs

actual fun agentName(): String =
    if (isNodeJs) {
        "NodeJS"
    } else {
        "BrowserJS"
    }

actual fun autobahnHost(): String =
    if (isNodeJs) {
        js("process.env.AUTOBAHN_HOST || 'localhost'").unsafeCast<String>()
    } else {
        "localhost"
    }

// Node reads AUTOBAHN_PORT from the environment; the browser has no environment, so karma.config.d
// copies it into the client config (window.__karma__.config.autobahnPort).
actual fun autobahnPort(): Int =
    (
        if (isNodeJs) {
            js("process.env.AUTOBAHN_PORT")
        } else {
            js("window.__karma__.config.autobahnPort")
        }
    )?.toString()?.toIntOrNull() ?: 9001
