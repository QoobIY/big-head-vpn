package app.bighead.vpn.core

import android.content.Context
import android.util.Base64
import app.bighead.vpn.vpn.BigHeadVpnService
import app.bighead.vpn.vpn.DebugLog
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.zip.Inflater

data class AmneziaCountry(
    val code: String,
    val name: String,
    val alreadyIssued: Boolean = false,
)

data class AmneziaAccountInfo(
    val activeDeviceCount: Int,
    val maxDeviceCount: Int,
    val countries: List<AmneziaCountry>,
    val userCountryCode: String,
)

object AmneziaPremiumClient {
    private const val BASE_URL = "https://cp.amnezia.org"
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 15000
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val VPN_URI_REGEX = Regex("""(?i)vpn://[A-Za-z0-9_+/=-]+""")

    fun extractVpnKey(text: String): String? = VPN_URI_REGEX.find(text)?.value

    fun isAmneziaPremiumKey(text: String): Boolean {
        return parseUserCountryCode(text) != null
    }

    fun parseUserCountryCode(text: String): String? {
        val vpnKey = extractVpnKey(text) ?: return null
        return runCatching {
            val payload = vpnKey.substring(6)
                .replace('-', '+')
                .replace('_', '/')
            val raw = Base64.decode(payload, Base64.DEFAULT)
            if (raw.size <= 4) return null
            val inflater = Inflater()
            try {
                inflater.setInput(raw, 4, raw.size - 4)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    }
                    out.write(buffer, 0, count)
                }
                val json = JSONObject(out.toString("UTF-8"))
                val apiConfig = json.optJSONObject("api_config") ?: return null
                if (apiConfig.optString("service_type") != "amnezia-premium") return null
                apiConfig.optString("user_country_code").ifBlank { "ru" }
            } finally {
                inflater.end()
            }
        }.getOrNull()
    }

    fun fetchAccountInfo(context: Context, vpnKey: String): AmneziaAccountInfo {
        val userCountryCode = parseUserCountryCode(vpnKey) ?: error("Неверный ключ Amnezia Premium")
        val cookies = login(context, vpnKey.trim())
        DebugLog.append(context, "amnezia premium: requesting account-info")
        val body = request(
            url = "$BASE_URL/api/account-info?appLanguage=en",
            method = "GET",
            cookies = cookies,
        )
        val data = JSONObject(body).optJSONObject("data")
            ?: error("Пустой ответ от cp.amnezia.org")

        val activeCount = data.optInt("active_device_count", 0)
        val maxCount = data.optInt("max_device_count", 7)

        val issuedCountryCodes = buildSet {
            val issued = data.optJSONArray("issued_configs")
            if (issued != null) {
                for (i in 0 until issued.length()) {
                    val item = issued.optJSONObject(i) ?: continue
                    if (item.optString("source_type") == "country_config") {
                        item.optString("server_country_code").takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
        }

        val countries = buildList {
            val arr = data.optJSONArray("available_countries")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val code = item.optString("server_country_code")
                    val name = item.optString("server_country_name").ifBlank { code }
                    if (code.isNotBlank()) {
                        add(
                            AmneziaCountry(
                                code = code,
                                name = name,
                                alreadyIssued = code in issuedCountryCodes,
                            )
                        )
                    }
                }
            }
        }

        return AmneziaAccountInfo(
            activeDeviceCount = activeCount,
            maxDeviceCount = maxCount,
            countries = countries,
            userCountryCode = userCountryCode,
        )
    }

    fun downloadCountryConfig(
        context: Context,
        vpnKey: String,
        countryCode: String,
        declaredCountryCode: String,
    ): String {
        val cookies = login(context, vpnKey.trim())
        DebugLog.append(context, "amnezia premium: downloading $countryCode")
        val payload = JSONObject()
            .put("countryCode", countryCode)
            .put("declaredCountryCode", declaredCountryCode)
            .toString()
        val conf = request(
            url = "$BASE_URL/api/download-config",
            method = "POST",
            cookies = cookies,
            jsonBody = payload,
        )
        if (!conf.contains("[Interface]", ignoreCase = true) || !conf.contains("[Peer]", ignoreCase = true)) {
            error("Сервер вернул некорректный .conf для $countryCode")
        }
        return conf
    }

    private fun login(context: Context, vpnKey: String): Map<String, String> {
        DebugLog.append(context, "amnezia premium: login start (socksPort=${BigHeadVpnService.activeSocksPort})")
        val payloadBytes = JSONObject()
            .put("vpnKey", vpnKey)
            .put("remember", false)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val connection = openConnection("$BASE_URL/api/login").apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setFixedLengthStreamingMode(payloadBytes.size)
            setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Origin", BASE_URL)
            setRequestProperty("Referer", "$BASE_URL/en/login")
        }

        return try {
            connection.outputStream.use { it.write(payloadBytes) }
            DebugLog.append(context, "amnezia premium: login reading response")
            val code = connection.responseCode
            DebugLog.append(context, "amnezia premium: login HTTP $code")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                error(parseErrorMessage(responseText) ?: "Ошибка входа cp.amnezia.org (HTTP $code)")
            }
            val cookies = mutableMapOf<String, String>()
            connection.headerFields
                .filterKeys { it != null && it.equals("Set-Cookie", ignoreCase = true) }
                .values
                .flatten()
                .forEach { header ->
                    runCatching { HttpCookie.parse(header) }.getOrNull()?.forEach { cookie ->
                        cookies[cookie.name] = cookie.value
                    }
                }
            if (cookies.isEmpty()) error("cp.amnezia.org не вернул cookie сессии")
            cookies
        } finally {
            connection.disconnect()
        }
    }

    private fun request(
        url: String,
        method: String,
        cookies: Map<String, String>,
        jsonBody: String? = null,
    ): String {
        val connection = openConnection(url).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Origin", BASE_URL)
            setRequestProperty("Referer", "$BASE_URL/en")
            setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }

        return try {
            if (jsonBody != null) {
                connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                error(parseErrorMessage(body) ?: "Ошибка cp.amnezia.org (HTTP $code)")
            }
            body
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val socksPort = BigHeadVpnService.activeSocksPort
        val target = URL(url)
        return if (socksPort != null) {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            target.openConnection(proxy) as HttpURLConnection
        } else {
            target.openConnection() as HttpURLConnection
        }
    }

    private fun parseErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val json = JSONObject(body)
            json.optString("error").takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
