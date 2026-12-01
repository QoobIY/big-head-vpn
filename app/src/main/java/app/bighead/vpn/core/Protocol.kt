package app.bighead.vpn.core

import android.net.Uri
import android.util.Base64

enum class Protocol(val label: String) {
    VLESS("VLESS"),
    HYSTERIA("Hysteria"),
    AMNEZIA_WG("AmneziaWG");

    fun defaultName(uri: String): String {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
        val remark = parsed?.fragment?.takeIf { it.isNotBlank() }
        val host = parsed?.host?.takeIf { it.isNotBlank() && this != AMNEZIA_WG }
        return remark ?: host ?: label
    }

    companion object {
        private const val AWG_SCHEME = "awg://"
        private const val AWG_PREMIUM_SCHEME = "awg-premium://"

        fun fromUri(uri: String): Protocol? {
            val lower = uri.trim().lowercase()
            return when {
                lower.startsWith("vless://") -> VLESS
                lower.startsWith("hysteria://") || lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> HYSTERIA
                lower.startsWith(AWG_SCHEME) || lower.startsWith(AWG_PREMIUM_SCHEME) -> AMNEZIA_WG
                else -> null
            }
        }

        fun isAwgPremiumUri(uri: String): Boolean =
            uri.trim().lowercase().startsWith(AWG_PREMIUM_SCHEME)

        fun encodeAwgPremiumUri(countryCode: String, declaredCountryCode: String, name: String): String {
            val encodedDecl = Uri.encode(declaredCountryCode)
            val encodedName = Uri.encode(name)
            return "$AWG_PREMIUM_SCHEME${Uri.encode(countryCode)}?declared=$encodedDecl#$encodedName"
        }

        fun parseAwgPremiumUri(uri: String): Pair<String, String>? {
            if (!isAwgPremiumUri(uri)) return null
            val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
            val countryCode = parsed.host?.takeIf { it.isNotBlank() } ?: return null
            val declared = parsed.getQueryParameter("declared")?.takeIf { it.isNotBlank() } ?: "ru"
            return countryCode to declared
        }

        fun encodeAwgUri(confText: String, name: String? = null): String {
            val payload = Base64.encodeToString(
                confText.trim().toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            val cleanName = name?.trim()?.takeIf { it.isNotBlank() }
            return if (cleanName != null) "$AWG_SCHEME$payload#${Uri.encode(cleanName)}" else "$AWG_SCHEME$payload"
        }

        fun decodeAwgConf(uri: String): String {
            val body = uri.trim()
                .removePrefix(AWG_SCHEME)
                .substringBefore('#')
                .trim()
            if (body.isEmpty()) error("Пустой AmneziaWG профиль")
            return String(Base64.decode(body, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }
    }
}
