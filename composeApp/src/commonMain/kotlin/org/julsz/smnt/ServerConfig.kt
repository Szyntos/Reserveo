package org.julsz.smnt

val LOCALHOST_URL: String get() = if (IS_ANDROID) "http://10.0.2.2:8080" else "http://localhost:8080"

/** Server-mode values persisted in settings. The old "deployment" mode is gone — the
 *  deployed URL is no longer shipped in the app and must be entered by hand. */
object ServerMode {
    const val LOCALHOST = "localhost"
    const val CUSTOM = "custom"
}

fun resolveServerUrl(mode: String, customUrl: String): String = when (migrateServerMode(mode)) {
    ServerMode.CUSTOM -> normalizeServerUrl(customUrl) ?: LOCALHOST_URL
    else              -> LOCALHOST_URL
}

/** Legacy settings files may still hold "deployment" — treat it as an unconfigured custom URL. */
fun migrateServerMode(mode: String): String = when (mode) {
    ServerMode.CUSTOM -> ServerMode.CUSTOM
    "deployment"      -> ServerMode.CUSTOM
    else              -> ServerMode.LOCALHOST
}

private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2", "0.0.0.0", "[::1]")

/**
 * Returns a cleaned URL, or null if it isn't usable. Requires `https://` for anything that
 * isn't a loopback/emulator host, so a mistyped `http://` can't send credentials in the clear.
 */
fun normalizeServerUrl(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase()
    val scheme = when {
        lower.startsWith("https://") -> "https"
        lower.startsWith("http://")  -> "http"
        else -> return null
    }
    val hostPart = trimmed.substringAfter("://").substringBefore('/').substringBefore(':')
    val isLocal = hostPart in LOCAL_HOSTS
    if (scheme == "http" && !isLocal) return null
    return trimmed
}
