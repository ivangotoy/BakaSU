package org.bakasu.bakasu.ui.screen.main

/**
 * The module-supplied URL as it may go into logcat (and so into a shared bugreport):
 * scheme://host[:port]/path, without user info, query or fragment, which can carry credentials.
 */
fun urlForLog(url: String): String {
    val uri = runCatching { java.net.URI(url) }.getOrNull()
    if (uri?.scheme == null || uri.host == null) return "<unparsable url>"
    val port = if (uri.port == -1) "" else ":${uri.port}"
    return "${uri.scheme}://${uri.host}$port${uri.rawPath.orEmpty()}"
}
