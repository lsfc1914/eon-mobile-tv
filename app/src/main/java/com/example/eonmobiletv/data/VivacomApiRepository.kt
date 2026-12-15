package com.example.eonmobiletv.data

import android.util.Base64
import com.example.eonmobiletv.model.EpgProgramme
import com.example.eonmobiletv.model.TvChannel
import org.json.JSONArray
import org.json.JSONObject
import java.net.CookieHandler
import java.net.CookieManager
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EonAccountData(
    val channels: List<TvChannel>,
    val epg: Map<String, List<EpgProgramme>>
)

class VivacomApiRepository {
    companion object {
        private const val BROKER_URL = "https://broker.global.united.cloud"
        private const val WEB_CLIENT_ID = "b8d9ade4-1093-46a7-a4f7-0e47be463c10"
        private const val WEB_CLIENT_SECRET = "1w4dmww87x1e9l89essqvc81pidrqsa0li1rva23"
        private const val VIVACOM_CLIENT_ID = "b5826897-1736-4646-af04-0a0cf891e0ac"
        private const val VIVACOM_CLIENT_SECRET = "9xk3m5f2e7q1z0r4h8c6dypoavwsgntulbjmi"
        private const val REDIRECT_URI = "https://eontv.bg"
        private const val LOGIN_HOST = "https://login.vivacom.bg"
        private val browserUa =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/109.0.0.0 Safari/537.36"
    }

    private var accessToken: String? = null
    private var refreshToken: String? = null
    private var streamKey: String? = null
    private var streamUser: String? = null
    private var deviceNumber: String? = null
    private var apiBase = ""
    private var imageBase = ""
    private var serviceProvider = "vivacom"

    suspend fun login(username: String, password: String): EonAccountData =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CookieHandler.setDefault(CookieManager())

            val genericToken = genericToken()
            val cdns = getJsonArray("$BROKER_URL/v1/cdninfo", genericToken)
            val brands = getJsonArray("$BROKER_URL/v2/brands", genericToken)
            val cdnIdentifier = brandCdn(brands, "vivacom")
            val baseApi = cdnBaseApi(cdns, cdnIdentifier)
                ?: cdnDefaultApi(cdns)
                ?: throw IllegalStateException("Не бе открит EON API host")
            apiBase = "https://api-web.$baseApi/"
            imageBase = "https://images-web.$baseApi/"

            val refresh = refreshToken ?: ""
            val tokens = if (refresh.isNotBlank()) {
                tokenExchange("grant_type=refresh_token&refresh_token=${encode(refresh)}")
            } else null

            val session = tokens ?: authorize(username, password)
            applySession(session)

            loadAccount()
        }

    fun setStoredSession(access: String?, refresh: String?, streamKey: String?, streamUser: String?, deviceNumber: String?) {
        this.accessToken = access
        this.refreshToken = refresh
        this.streamKey = streamKey
        this.streamUser = streamUser
        this.deviceNumber = deviceNumber
    }

    fun clearSession() {
        accessToken = null
        refreshToken = null
        streamKey = null
        streamUser = null
        deviceNumber = null
        apiBase = ""
        imageBase = ""
        liveServer = null
        channelCatchupMetadata.clear()
    }

    fun buildStreamUrl(channel: TvChannel, isReplay: Boolean = false): String? {
        val metadata = channelCatchupMetadata[channel.id] ?: return channel.streamUrl.takeIf { it.startsWith("http") }
        val publishingPoint = metadata.publishingPoint ?: return null
        val streamProfile = metadata.streamProfile ?: "hp7000"
        val server = liveServer ?: return null
        val keyBase64 = streamKey ?: return null
        val user = streamUser ?: ""
        val device = deviceNumber ?: ""

        val plain = buildString {
            append("channel=").append(publishingPoint).append(";")
            append("stream=").append(streamProfile).append(";")
            append("sp=").append(serviceProvider).append(";")
            append("u=").append(user).append(";")
            append("ss=").append(keyBase64).append(";")
            append("minvbr=100;")
            append("sig=").append(metadata.sig).append(";")
            append("session=").append(UUID.randomUUID().toString()).append(";")
            append("m=").append(server.ip).append(";")
            append("device=").append(device).append(";")
            append("ctime=").append(System.currentTimeMillis()).append(";")
            append("conn=BROWSER;")
            append("adaptive=true;player=m3u8;")
            append("aa=false")
        }

        val keyBytes = urlSafe(keyBase64)
        val iv = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivEncoded = urlEncode(Base64.encodeToString(iv, Base64.NO_WRAP))
        val aesEncoded = urlEncode(Base64.encodeToString(encrypted, Base64.NO_WRAP))
        return "https://${server.hostname}/stream?i=$ivEncoded&a=$aesEncoded&sp=$serviceProvider&u=$user&player=m3u8&session=${UUID.randomUUID()}&sig=${metadata.sig}"
    }

    private data class ChannelMetadata(
        val publishingPoint: String?,
        val sig: String?,
        val streamProfile: String?
    )
    private data class Server(val ip: String, val hostname: String)
    private var liveServer: Server? = null
    private val channelCatchupMetadata = mutableMapOf<String, ChannelMetadata>()

    private fun genericToken(): String {
        val basic = android.util.Base64.encodeToString("$WEB_CLIENT_ID:$WEB_CLIENT_SECRET".toByteArray(), android.util.Base64.NO_WRAP)
        val result = request("$BROKER_URL/oauth/token?grant_type=client_credentials", "POST", "{}", mapOf("Authorization" to "Basic $basic", "Content-Type" to "application/json"))
        return JSONObject(result.body).getString("access_token")
    }

    private fun brandCdn(brands: JSONArray, identifier: String): String? {
        for (i in 0 until brands.length()) {
            val brand = brands.getJSONObject(i)
            if (brand.optString("identifier") == identifier) return brand.optString("cdnIdentifier")
        }
        return null
    }

    private fun cdnBaseApi(cdns: JSONArray, cdnIdentifier: String?): String? {
        for (i in 0 until cdns.length()) {
            val cdn = cdns.getJSONObject(i)
            if (cdn.optString("identifier") == cdnIdentifier) {
                return cdn.optJSONObject("domains")?.optJSONObject("baseApi")?.optString("be")
            }
        }
        return null
    }

    private fun cdnDefaultApi(cdns: JSONArray): String? {
        for (i in 0 until cdns.length()) {
            val cdn = cdns.getJSONObject(i)
            if (cdn.optBoolean("isDefault")) {
                return cdn.optJSONObject("domains")?.optJSONObject("baseApi")?.optString("be")
            }
        }
        return null
    }

    private fun authorize(username: String, password: String): JSONObject {
        val verifier = randomUrlSafe(64)
        val state = randomAlnum(24)
        val challenge = sha256UrlSafe(verifier)
        var url = "$apiBase/oauth2/authorize?" +
            "client_id=${encode(VIVACOM_CLIENT_ID)}&redirect_uri=${encode(REDIRECT_URI)}&response_type=code" +
            "&state=${encode(state)}&scope=openid&code_challenge=${encode(challenge)}&code_challenge_method=S256"

        var code: String? = null
        var identityKey: String? = null
        for (hop in 0 until 20) {
            val result = request(url, "GET", null, mapOf("User-Agent" to browserUa))
            val location = result.location
            val next = resolveLocation(url, location)
            if (next.isEmpty()) throw IllegalStateException("Vivacom: липсва redirect към вход")

            if (next.startsWith(REDIRECT_URI)) {
                code = queryParam(next, "code")
                identityKey = queryParam(next, "identity_key")
                if (!code.isNullOrBlank()) break
                val authError = queryParam(next, "authFailure")
                throw IllegalArgumentException(if (authError.isNotBlank()) "Vivacom отхвърли входа: $authError" else "Vivacom входът не завърши")
            }

            val loginUrl = when {
                next.isNotBlank() && isVivacomLoginUrl(next) -> next
                isVivacomLoginUrl(url) -> url
                else -> null
            }
            if (loginUrl != null) {
                val sessionKey = queryParam(loginUrl, "sessionDataKey")
                    .ifBlank { sessionDataKeyFromBody(result.body) }
                if (sessionKey.isBlank()) {
                    if (next.isNotBlank() && next != url) {
                        url = next
                        continue
                    }
                    throw IllegalStateException("Vivacom: липсва sessionDataKey")
                }
                val form = "usernameUserInput=${encode(username)}&username=${encode(username)}&password=${encode(password)}&sessionDataKey=${encode(sessionKey)}"
                val loginResult = request("$LOGIN_HOST/commonauth", "POST", form, mapOf(
                    "User-Agent" to browserUa,
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Origin" to LOGIN_HOST,
                    "Referer" to loginUrl
                ))
                if (!loginResult.location.isNotBlank()) throw IllegalArgumentException("Невалидно потребителско име или парола")
                url = resolveLocation("$LOGIN_HOST/commonauth", loginResult.location)
            } else {
                if (next.isEmpty()) throw IllegalStateException("Vivacom: липсва redirect към вход")
                url = next
            }
        }
        if (code.isNullOrBlank()) throw IllegalArgumentException("Vivacom входът не беше успешен")

        val serial = randomAlnum(35)
        val form = "grant_type=authorization_code&client_id=${encode(VIVACOM_CLIENT_ID)}" +
            "&code=${encode(code)}&redirect_uri=${encode(REDIRECT_URI)}&code_verifier=${encode(verifier)}" +
            "&serial_number=${encode(serial + (identityKey ?: ""))}&device_type=Browser&platform_identifier=web"
        val result = tokenExchange(form)
        return result ?: throw IllegalArgumentException("Неуспешен обмен на Vivacom токен")
    }

    private fun tokenExchange(form: String): JSONObject? {
        val basic = android.util.Base64.encodeToString("$VIVACOM_CLIENT_ID:$VIVACOM_CLIENT_SECRET".toByteArray(), android.util.Base64.NO_WRAP)
        val result = request("$apiBase/oauth2/token", "POST", form, mapOf(
            "User-Agent" to browserUa,
            "Accept" to "application/json, text/plain, */*",
            "Content-Type" to "application/x-www-form-urlencoded",
            "Authorization" to "Basic $basic",
            "Origin" to REDIRECT_URI,
            "Referer" to "$REDIRECT_URI/"
        ))
        return runCatching { JSONObject(result.body).takeIf { it.optString("access_token").isNotBlank() } }.getOrNull()
    }

    private fun applySession(session: JSONObject) {
        accessToken = session.optString("access_token").takeIf { it.isNotBlank() }
        refreshToken = session.optString("refresh_token").takeIf { it.isNotBlank() } ?: refreshToken
        streamKey = session.optString("stream_key").takeIf { it.isNotBlank() } ?: streamKey
        streamUser = session.optString("stream_un").takeIf { it.isNotBlank() } ?: streamUser
        deviceNumber = session.optString("device_number").takeIf { it.isNotBlank() } ?: deviceNumber
    }

    private fun loadAccount(): EonAccountData {
        val token = accessToken ?: throw IllegalStateException("Липсва Vivacom access token")
        val channelsJson = getJsonArray("$apiBase/v3/channels?channelType=TV", token)
        val profiles = getJsonArray("$apiBase/v1/rndprofiles", token)
        val servers = getJsonObject("$apiBase/v1/servers", token)
        val liveServers = servers.optJSONArray("live_servers")
        if (liveServers != null && liveServers.length() > 0) {
            val server = liveServers.getJSONObject(0)
            liveServer = Server(server.optString("ip"), server.optString("hostname"))
        }

        val profileMap = mutableMapOf<Int, JSONObject>()
        for (i in 0 until profiles.length()) {
            val profile = profiles.getJSONObject(i)
            profileMap[profile.optInt("id")] = profile
        }

        val channels = mutableListOf<TvChannel>()
        for (i in 0 until channelsJson.length()) {
            val item = channelsJson.getJSONObject(i)
            val subscribed = item.optBoolean("subscribed")
            if (!subscribed) continue
            val id = item.optInt("id")
            val name = item.optString("name").ifBlank { item.optString("shortName").ifBlank { "Канал $id" } }
            var logo: String? = null
            val images = item.optJSONArray("images")
            if (images != null) {
                for (j in 0 until images.length()) {
                    val image = images.getJSONObject(j)
                    if (image.optString("size") == "XL") {
                        logo = imageBase + image.optString("path")
                        break
                    }
                }
            }
            var publishingPoint: String? = null
            var sig: String? = null
            var profileId: Int? = null
            val publishingPoints = item.optJSONArray("publishingPoint")
            if (publishingPoints != null && publishingPoints.length() > 0) {
                val point = publishingPoints.getJSONObject(0)
                publishingPoint = point.optString("publishingPoint").takeIf { it.isNotBlank() }
                val ids = point.optJSONArray("profileIds")
                if (ids != null) {
                    var bestVideo = -1
                    for (k in 0 until ids.length()) {
                        val candidate = ids.optInt(k)
                        val profile = profileMap[candidate]
                        val video = profile?.optInt("videoBitrate") ?: 0
                        if (video > bestVideo) {
                            bestVideo = video
                            profileId = candidate
                        }
                    }
                }
                val configs = point.optJSONArray("playerCfgs")
                if (configs != null) {
                    for (k in 0 until configs.length()) {
                        val config = configs.getJSONObject(k)
                        if (config.optString("type") == "live") {
                            sig = config.optString("sig")
                            break
                        }
                    }
                }
            }
            val streamProfile = profileId?.let { profileMap[it]?.optString("coreStreamId") } ?: "hp7000"
            val catchup = item.optBoolean("cutvEnabled")
            val channel = TvChannel(
                id = id.toString(),
                number = i + 1,
                name = name,
                streamUrl = "",
                logoUrl = logo,
                groupTitle = "Vivacom",
                tvgId = id.toString(),
                catchupDays = 0
            )
            channelCatchupMetadata[channel.id] = ChannelMetadata(publishingPoint, sig, streamProfile)
            channels.add(channel)
        }

        val epg = mutableMapOf<String, List<EpgProgramme>>()
        val ids = channels.take(15).joinToString(",") { it.id }
        if (ids.isNotBlank()) {
            val now = Instant.now()
            val from = now.minusSeconds(7 * 24 * 60 * 60).epochSecond
            val to = now.plusSeconds(24 * 60 * 60).epochSecond
            val epgJson = getJsonObject("$apiBase/v1/events/epg?cid=$ids&fromTime=${from}000&toTime=${to}000", token)
            for (channel in channels) {
                val array = epgJson.optJSONArray(channel.id) ?: continue
                val programmes = mutableListOf<EpgProgramme>()
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val title = item.optString("title").ifBlank { item.optString("originalTitle") }
                    if (title.isBlank()) continue
                    programmes.add(
                        EpgProgramme(
                            title = title,
                            startTime = Instant.ofEpochMilli(item.optLong("startTime")),
                            endTime = Instant.ofEpochMilli(item.optLong("endTime")),
                            categoryTag = item.optString("genre").ifBlank { "EPG" },
                            description = item.optString("shortDescription")
                        )
                    )
                }
                epg[channel.id] = programmes
            }
        }
        return EonAccountData(channels, epg)
    }

    fun sessionForRestore(): Map<String, String?> = mapOf(
        "access" to accessToken,
        "refresh" to refreshToken,
        "streamKey" to streamKey,
        "streamUser" to streamUser,
        "deviceNumber" to deviceNumber
    )

    private fun getJsonArray(url: String, bearer: String): JSONArray {
        val result = request(url, "GET", null, mapOf(
            "Authorization" to "bearer $bearer",
            "Content-Type" to "application/json",
            "User-Agent" to "Mozilla/5.0",
            "x-ucp-time-format" to "timestamp"
        ))
        val text = result.body.trim()
        return if (text.startsWith("[")) JSONArray(text) else throw IllegalStateException("Очакваше се JSON списък")
    }

    private fun getJsonObject(url: String, bearer: String): JSONObject {
        val result = request(url, "GET", null, mapOf(
            "Authorization" to "bearer $bearer",
            "Content-Type" to "application/json",
            "User-Agent" to "Mozilla/5.0",
            "x-ucp-time-format" to "timestamp"
        ))
        return JSONObject(result.body)
    }

    private data class HttpResult(val body: String, val location: String)

    private fun request(url: String, method: String, body: String?, headers: Map<String, String>): HttpResult {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.requestMethod = method
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        val location = connection.getHeaderField("Location") ?: ""
        connection.disconnect()
        if (status == 400 || status == 401 || status == 403) throw IllegalArgumentException("Vivacom API грешка ($status)")
        if (status !in 200..399) throw IllegalStateException("Vivacom API връща статус $status")
        return HttpResult(text, location)
    }

    private fun resolveLocation(current: String, location: String): String {
        if (location.isBlank()) return ""
        return URL(URL(current), location).toString()
    }

    private fun isVivacomLoginUrl(url: String): Boolean =
        URL(url).host.equals("login.vivacom.bg", ignoreCase = true)

    private fun sessionDataKeyFromBody(body: String): String {
        val inputTags = Regex("""(?is)<input\b[^>]*>""")
        for (tagMatch in inputTags.findAll(body)) {
            val tag = tagMatch.value
            if (!htmlAttribute(tag, "name").equals("sessionDataKey", ignoreCase = true)) continue
            return htmlAttribute(tag, "value").orEmpty()
        }
        return ""
    }

    private fun htmlAttribute(tag: String, name: String): String? {
        val attribute = Regex(
            """(?is)(?:^|\s)${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))"""
        ).find(tag) ?: return null
        return (1..3).firstNotNullOfOrNull { attribute.groups[it]?.value }
    }

    private fun queryParam(url: String, name: String): String {
        val query = URL(url).query ?: return ""
        return query.split("&").firstNotNullOfOrNull { part ->
            val pair = part.split("=", limit = 2)
            if (pair.size == 2 && decode(pair[0]).equals(name, ignoreCase = true)) pair[1]
            else null
        }.orEmpty().let(::decode)
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.toString()).replace("+", "%20")

    private fun decode(value: String): String =
        java.net.URLDecoder.decode(value, StandardCharsets.UTF_8.toString())

    private fun urlEncode(value: String): String =
        value.replace("+", "-").replace("/", "_").replace("=", "")

    private fun urlSafe(value: String): ByteArray =
        Base64.decode(value.replace("-", "+").replace("_", "/"), Base64.DEFAULT)

    private fun randomAlnum(length: Int): String {
        val chars = ("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789").toCharArray()
        val random = java.security.SecureRandom()
        return (0 until length).map { chars[random.nextInt(chars.size)] }.joinToString("")
    }

    private fun randomUrlSafe(length: Int): String =
        urlEncode(android.util.Base64.encodeToString(randomBytes(length), android.util.Base64.NO_WRAP))

    private fun randomBytes(length: Int): ByteArray =
        ByteArray(length).also { java.security.SecureRandom().nextBytes(it) }

    private fun sha256UrlSafe(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII))
        return urlEncode(android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP))
    }
}
