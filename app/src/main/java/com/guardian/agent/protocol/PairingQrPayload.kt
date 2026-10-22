package com.guardian.agent.protocol

import org.json.JSONObject

/**
 * QR payload emitted by the Guardian server for Android (and Linux) agent setup.
 */
data class PairingQrPayload(
    val serverUrl: String,
    val registrationToken: String?,
) {
    companion object {
        const val TYPE = "guardian_pairing"
        const val LEGACY_TYPE = "timekpr_pairing"

        fun isAcceptableServerUrl(serverUrl: String): Boolean {
            val value = serverUrl.trim()
            if (value.isEmpty()) return false
            val lower = value.lowercase()
            if (lower.startsWith("wss://") || lower.startsWith("https://")) return true
            val loopback = lower.startsWith("ws://localhost") ||
                lower.startsWith("ws://127.0.0.1") ||
                lower.startsWith("ws://[::1]") ||
                lower.startsWith("http://localhost") ||
                lower.startsWith("http://127.0.0.1") ||
                lower.startsWith("http://[::1]")
            return loopback
        }

        fun parse(raw: String): PairingQrPayload? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            return try {
                val json = JSONObject(trimmed)
                val type = json.optString("type")
                if (type != TYPE && type != LEGACY_TYPE) {
                    return null
                }
                val serverUrl = json.optString("server_url").trim()
                if (!isAcceptableServerUrl(serverUrl)) {
                    return null
                }
                PairingQrPayload(
                    serverUrl = serverUrl,
                    registrationToken = json.optString("registration_token").takeIf { it.isNotBlank() },
                )
            } catch (_: Exception) {
                // Allow plain WebSocket URL for manual QR encodings.
                if (isAcceptableServerUrl(trimmed)) {
                    PairingQrPayload(serverUrl = trimmed, registrationToken = null)
                } else {
                    null
                }
            }
        }
    }
}
