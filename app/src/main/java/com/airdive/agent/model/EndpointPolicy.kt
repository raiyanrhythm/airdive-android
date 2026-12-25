package com.airdive.agent.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Decides which AI endpoints may be used without encryption or a key.
 * Plain http is allowed only for servers on the phone or the local network (e.g. Ollama on a laptop).
 */
object EndpointPolicy {

    fun isLocalNetwork(baseUrl: String): Boolean {
        val host = baseUrl.trim().toHttpUrlOrNull()?.host ?: return false
        if (host == "localhost" || host == "::1" || host.endsWith(".local")) return true
        val octets = host.split('.').map { it.toIntOrNull() ?: return false }
        if (octets.size != 4) return false
        val (a, b) = octets
        return a == 127 || a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 100 && b in 64..127) // private VPNs such as Tailscale
    }

    /** Returns a message for the user when [baseUrl] cannot be used, or null when it is fine. */
    fun problemWith(baseUrl: String): String? {
        val url = baseUrl.trim().toHttpUrlOrNull()
            ?: return "The base URL is not valid. It should look like https://openrouter.ai/api/v1"
        if (!url.isHttps && !isLocalNetwork(baseUrl)) {
            return "Use https:// for this server. Plain http is only allowed on your own network."
        }
        return null
    }
}
