package com.songguomusic.app.data.remote

import android.net.Uri
import android.util.Log
import com.songguomusic.app.data.model.MusicSource
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal data class QqQrAuthorization(
    val uin: String,
    val ptsigx: String,
)

internal fun validatedQqCheckSigUrl(callbackUrl: String): HttpUrl? {
    val parsed = callbackUrl.replace("&amp;", "&").trim().toHttpUrlOrNull() ?: return null
    return parsed.takeIf {
        it.isHttps && it.host == "ssl.ptlogin2.graph.qq.com" && it.encodedPath == "/check_sig"
    }
}

internal fun parseQqQrAuthorization(callbackUrl: String): QqQrAuthorization? {
    val parsed = validatedQqCheckSigUrl(callbackUrl) ?: return null
    val uin = parsed.queryParameter("uin")?.trim().orEmpty()
    val ptsigx = parsed.queryParameter("ptsigx")?.trim().orEmpty()
    return if (uin.isBlank() || ptsigx.isBlank()) null else QqQrAuthorization(uin, ptsigx)
}

internal fun parseQqOAuthCode(baseUrl: HttpUrl, location: String): String? =
    baseUrl.resolve(location)?.queryParameter("code")?.trim()?.takeIf(String::isNotBlank)

/**
 * OkHttp intentionally rejects a Set-Cookie whose Domain attributes do not match the response
 * URL. QQ occasionally emits its cross-subdomain login cookies in exactly that form. Because the
 * response itself comes from a pinned HTTPS QQ host and we only forward the result to QQ's OAuth
 * endpoints, retain the leading name/value pair when strict parsing rejects the attributes.
 */
internal fun parseResponseCookies(url: HttpUrl, values: List<String>): Map<String, String> = buildMap {
    fun keep(name: String, value: String) {
        if (value.isNotBlank() || get(name).isNullOrBlank()) put(name, value)
    }
    values.forEach { raw ->
        Cookie.parse(url, raw)?.let { keep(it.name, it.value) }
        // Some gateways illegally fold several Set-Cookie fields into one comma-delimited header.
        // Match only the start of that header or text immediately after a comma, never attributes
        // following a semicolon (Domain, Path, Expires, SameSite, ...).
        RAW_SET_COOKIE.findAll(raw).forEach { match ->
            val name = match.groupValues[1]
            val value = match.groupValues[2].trim().removeSurrounding("\"")
            keep(name, value)
        }
    }
}

private val RAW_SET_COOKIE = Regex("(?:^|,\\s*)([!#$%&'*+.^_`|~0-9A-Za-z-]+)=([^;,\\r\\n]*)")

internal fun mergeQqSessionCookies(
    target: MutableMap<String, String>,
    responseUrl: HttpUrl,
    setCookieHeaders: List<String>,
) {
    parseResponseCookies(responseUrl, setCookieHeaders).forEach { (key, value) -> target[key] = value }
}

private fun safeCookieNames(names: Collection<String>): List<String> = names
    .map { name -> if (name.startsWith("ptnick_")) "ptnick_*" else name }
    .distinct()
    .sorted()

internal fun buildQqConnectLoginPayload(gTk: Long, code: String): String = buildJsonObject {
    put("comm", buildJsonObject {
        put("tmeAppID", "qqmusic")
        put("tmeLoginType", 2)
        put("g_tk", gTk)
        put("platform", "yqq")
        put("ct", 24)
        put("cv", 0)
    })
    put("req", buildJsonObject {
        put("module", "QQConnectLogin.LoginServer")
        put("method", "QQLogin")
        put("param", buildJsonObject { put("code", code) })
    })
}.toString()

/**
 * Converts the provider-specific QQ/WeChat credential object into the cookie-shaped session
 * used by the existing account repository. All primitive fields are retained so refresh and
 * expiry metadata cannot be lost when the upstream response grows.
 */
internal fun qqLoginDataCookies(data: JsonObject, loginType: String): Map<String, String> = buildMap {
    data.forEach { (key, element) ->
        (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let { put(key, it) }
    }

    fun value(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
        (data[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
    }.orEmpty()

    value("musicid", "musicId", "str_musicid", "strMusicid", "userid", "user_id", "uin")
        .takeIf(String::isNotBlank)?.let {
            put("musicid", it)
            put("str_musicid", it)
            put("uin", it)
            put("qqmusic_uin", it)
        }
    value("musickey", "music_key", "qqmusic_key", "qm_keyst", "strMusicKey", "str_music_key")
        .takeIf(String::isNotBlank)?.let {
            put("musickey", it)
            put("qqmusic_key", it)
            put("qm_keyst", it)
        }
    value("refresh_key", "refreshKey").takeIf(String::isNotBlank)?.let { put("refresh_key", it) }
    value("refresh_token", "refreshToken").takeIf(String::isNotBlank)?.let {
        put("refresh_token", it)
        if (loginType == "1") put("psrf_qqrefresh_token", it)
    }
    value("access_token", "accessToken", "wxaccess_token").takeIf(String::isNotBlank)?.let {
        put("access_token", it)
        if (loginType == "1") put("psrf_qqaccess_token", it) else put("wxaccess_token", it)
    }
    value("openid", "openId", "wxopenid", "strOpenid").takeIf(String::isNotBlank)?.let {
        put("openid", it)
        if (loginType == "1") put("psrf_qqopenid", it) else put("wxopenid", it)
    }
    value("unionid", "unionId", "wxunionid", "strUnionid").takeIf(String::isNotBlank)?.let {
        put("unionid", it)
        if (loginType == "1") put("psrf_qqunionid", it) else put("wxunionid", it)
    }
    value("nickname", "nick", "name").takeIf(String::isNotBlank)?.let { put("nickname", it) }
    value("avatar", "avatarUrl", "headpic", "head_url").takeIf(String::isNotBlank)?.let { put("qqmusic_avatar", it) }
    value("vipType", "vip_type", "viptype").takeIf(String::isNotBlank)?.let { put("vipType", it) }
    value("encryptUin", "encrypt_uin", "encryptuin").takeIf(String::isNotBlank)?.let { put("encryptUin", it) }
    value("encryptUin", "encrypt_uin", "encryptuin").takeIf(String::isNotBlank)?.let { put("euin", it) }
    value("expired_at", "expiredAt").takeIf(String::isNotBlank)?.let { put("psrf_access_token_expiresAt", it) }
    value("musickeyCreateTime", "musicKeyCreateTime").takeIf(String::isNotBlank)?.let { put("psrf_musickey_createtime", it) }
    value("loginType", "tmeLoginType").takeIf(String::isNotBlank)?.let {
        put("loginType", it)
        put("tmeLoginType", it)
    }
    put("login_type", loginType)
}

/** Never promotes generic QQ web cookies (p_skey/skey) to a QQ Music playback ticket. */
internal fun normalizeQqQrCookies(values: Map<String, String>): Map<String, String> = values.toMutableMap().apply {
    fun firstValue(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
        values[key]?.trim()?.takeIf(String::isNotBlank)
    }.orEmpty()

    val uin = firstValue(
        "uin", "ptui_loginuin", "luin", "pt2gguin", "superuin", "p_uin",
        "musicid", "str_musicid", "qqmusic_uin", "userid", "wxuin",
    )
    val musicKey = firstValue("qm_keyst", "qqmusic_key", "musickey", "music_key", "strMusicKey", "str_music_key")
    if (uin.isNotBlank()) {
        put("uin", uin)
        putIfAbsent("musicid", uin)
        putIfAbsent("qqmusic_uin", uin)
    }
    if (musicKey.isNotBlank()) {
        put("musickey", musicKey)
        put("qqmusic_key", musicKey)
        put("qm_keyst", musicKey)
    }
}

enum class PlatformQrLoginType(val source: MusicSource, val kugouEdition: KugouClientEdition? = null) {
    QQ(MusicSource.QQ),
    QQ_WECHAT(MusicSource.QQ),
    KUGOU(MusicSource.KUGOU, KugouClientEdition.STANDARD),
    KUGOU_CONCEPT(MusicSource.KUGOU, KugouClientEdition.CONCEPT),
    QISHUI(MusicSource.QISHUI),
}

data class PlatformQrLoginTicket(
    val id: String,
    val type: PlatformQrLoginType,
    val image: ByteArray? = null,
    val qrContent: String? = null,
    val expiresAt: Long,
)

sealed interface PlatformQrLoginResult {
    data object Waiting : PlatformQrLoginResult
    data object Scanned : PlatformQrLoginResult
    data class Success(val session: PlatformSession) : PlatformQrLoginResult
    data object Expired : PlatformQrLoginResult
    data class Failed(val message: String) : PlatformQrLoginResult
}

/** Direct QR protocols used by the official QQ/WeChat and Kugou login clients. */
@Singleton
class PlatformQrLoginRepository @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val accounts: PlatformAccountRepository,
    private val qishuiPassport: QishuiPassportWebRuntime,
) {
    private sealed interface Pending {
        data class Qq(
            val qrsig: String,
            val cookies: ConcurrentHashMap<String, String>,
        ) : Pending
        data class Wechat(val uuid: String, val state: String) : Pending
        data class Kugou(val key: String, val edition: KugouClientEdition, val cookies: MutableMap<String, String>) : Pending
        data class Qishui(
            val token: String,
            val cookies: MutableMap<String, String>,
        ) : Pending
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    suspend fun create(type: PlatformQrLoginType): PlatformQrLoginTicket = withContext(Dispatchers.IO) {
        when (type) {
            PlatformQrLoginType.QQ -> createQq()
            PlatformQrLoginType.QQ_WECHAT -> createWechat()
            PlatformQrLoginType.KUGOU, PlatformQrLoginType.KUGOU_CONCEPT -> createKugou(type)
            PlatformQrLoginType.QISHUI -> createQishui()
        }
    }

    suspend fun check(ticket: PlatformQrLoginTicket): PlatformQrLoginResult = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() >= ticket.expiresAt) {
            pending.remove(ticket.id)
            return@withContext PlatformQrLoginResult.Expired
        }
        when (val state = pending[ticket.id] ?: return@withContext PlatformQrLoginResult.Expired) {
            is Pending.Qq -> checkQq(ticket, state)
            is Pending.Wechat -> checkWechat(ticket, state)
            is Pending.Kugou -> checkKugou(ticket, state)
            is Pending.Qishui -> checkQishui(ticket, state)
        }
    }

    fun discard(ticket: PlatformQrLoginTicket?) {
        ticket?.let { pending.remove(it.id) }
    }

    private fun createQq(): PlatformQrLoginTicket {
        val url = url(QQ_QR_SHOW, linkedMapOf(
            "appid" to "716027609", "e" to "2", "l" to "M", "s" to "3", "d" to "72",
            "v" to "4", "t" to "%.17f".format(java.util.Locale.US, System.currentTimeMillis() / 1000.0),
            "daid" to "383", "pt_3rd_aid" to "100497308",
        ))
        val request = Request.Builder().url(url).get().header("User-Agent", DESKTOP_UA)
            .header("Referer", "https://y.qq.com/").build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "QQ 二维码创建失败（HTTP ${response.code}）" }
            val image = response.body?.bytes() ?: byteArrayOf()
            check(image.isNotEmpty()) { "QQ 二维码图片为空" }
            val qrCookies = responseCookies(response.request.url, response.headers.values("Set-Cookie"))
            val qrsig = qrCookies["qrsig"].orEmpty()
            check(qrsig.isNotBlank()) { "QQ 二维码缺少 qrsig" }
            return ticket(
                PlatformQrLoginType.QQ,
                Pending.Qq(qrsig, ConcurrentHashMap(qrCookies).apply { put("qrsig", qrsig) }),
                image,
                null,
                2 * 60_000L,
            )
        }
    }

    private suspend fun checkQq(ticket: PlatformQrLoginTicket, state: Pending.Qq): PlatformQrLoginResult {
        val params = linkedMapOf(
            "u1" to "https://graph.qq.com/oauth2.0/login_jump", "ptqrtoken" to hash33(state.qrsig).toString(),
            "ptredirect" to "0", "h" to "1", "t" to "1", "g" to "1", "from_ui" to "1",
            "ptlang" to "2052", "action" to "0-0-${System.currentTimeMillis()}", "js_ver" to "21072115",
            "js_type" to "1", "login_sig" to "", "pt_uistyle" to "40", "aid" to "716027609",
            "daid" to "383", "pt_3rd_aid" to "100497308", "has_onekey" to "1", "pttype" to "1",
            "service" to "ptqrlogin", "nodirect" to "0",
        )
        val request = Request.Builder().url(url(QQ_QR_CHECK, params)).get().header("User-Agent", DESKTOP_UA)
            .header("Referer", "https://xui.ptlogin2.qq.com/")
            .header("Cookie", joinCookies(state.cookies))
            .build()
        client.newCall(request).execute().use { response ->
            mergeQqSessionCookies(state.cookies, response.request.url, response.headers.values("Set-Cookie"))
            val raw = response.body?.string().orEmpty()
            val values = Regex("'([^']*)'").findAll(raw).map { it.groupValues[1] }.toList()
            if (values.size < 5) return PlatformQrLoginResult.Failed("QQ 登录状态返回格式异常")
            if (values[0] == "67" || values[0] == "0") {
                Log.i(LOGIN_LOG_TAG, "QQ poll status=${values[0]} cookieNames=${safeCookieNames(state.cookies.keys)}")
            }
            return when (values[0]) {
                "65" -> expired(ticket)
                "66" -> PlatformQrLoginResult.Waiting
                "67" -> PlatformQrLoginResult.Scanned
                "0" -> {
                    runCatching { completeQqConnectLogin(ticket, values[2], state.cookies.toMutableMap()) }
                        .getOrElse { error ->
                            pending.remove(ticket.id)
                            PlatformQrLoginResult.Failed(error.message ?: "QQ 音乐授权票据交换失败，请刷新二维码重试")
                        }
                }
                else -> PlatformQrLoginResult.Failed(values[4].ifBlank { "QQ 登录失败（${values[0]}）" })
            }
        }
    }

    /**
     * QQ's QR endpoint only authenticates the browser session. A usable QQ Music session needs
     * two additional explicit exchanges that a WebView would normally perform with JavaScript:
     * graph OAuth authorization followed by QQConnectLogin.QQLogin.
     */
    private suspend fun completeQqConnectLogin(
        ticket: PlatformQrLoginTicket,
        callbackUrl: String,
        cookies: MutableMap<String, String>,
    ): PlatformQrLoginResult {
        val authorization = parseQqQrAuthorization(callbackUrl)
            ?: error("QQ 授权完成，但登录回调缺少 uin 或 ptsigx，请刷新二维码重试")
        val checkSigUrl = validatedQqCheckSigUrl(callbackUrl)
            ?: error("QQ 授权完成，但 check_sig 回调地址无效，请刷新二维码重试")
        val noRedirect = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        val checkSigRequestCookieNames = safeCookieNames(cookies.keys)
        val checkSigRequest = Request.Builder().url(checkSigUrl).get()
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", "https://xui.ptlogin2.qq.com/")
            .apply {
                joinCookies(cookies).takeIf(String::isNotBlank)?.let { header("Cookie", it) }
            }.build()
        noRedirect.newCall(checkSigRequest).execute().use { response ->
            val setCookieHeaders = response.headers.values("Set-Cookie")
            val receivedCookies = responseCookies(response.request.url, setCookieHeaders)
            mergeQqSessionCookies(cookies, response.request.url, setCookieHeaders)
            Log.i(
                LOGIN_LOG_TAG,
                    "QQ check_sig http=${response.code} setCookie=${setCookieHeaders.size} " +
                    "cookieNames=${safeCookieNames(receivedCookies.keys)} redirect=${response.header("Location") != null} " +
                    "requestCookieNames=$checkSigRequestCookieNames " +
                    "queryNames=${checkSigUrl.queryParameterNames.sorted()} " +
                    "uinPresent=${authorization.uin.isNotBlank()} sigPresent=${authorization.ptsigx.isNotBlank()}",
            )
            check(response.code in 200..399) { "QQ check_sig 失败（HTTP ${response.code}）" }
        }

        val pSkey = cookies["p_skey"]?.takeIf(String::isNotBlank)
            ?: error("QQ 授权完成，但 check_sig 未返回 p_skey，请刷新二维码重试")
        val authorizeBody = FormBody.Builder()
            .add("response_type", "code")
            .add("client_id", QQ_CONNECT_APP_ID)
            .add("redirect_uri", QQ_REDIRECT)
            .add("scope", "get_user_info,get_app_friends")
            .add("state", "state")
            .add("switch", "")
            .add("from_ptlogin", "1")
            .add("src", "1")
            .add("update_auth", "1")
            .add("openapi", "1010_1030")
            .add("g_tk", qqGtkHash(pSkey).toString())
            .add("auth_time", System.currentTimeMillis().toString())
            .add("ui", UUID.randomUUID().toString())
            .build()
        val authorizeRequest = Request.Builder().url(QQ_AUTHORIZE).post(authorizeBody)
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", QQ_LOGIN_JUMP)
            .header("Origin", "https://graph.qq.com")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Cookie", joinCookies(cookies))
            .build()
        val oauthCode = noRedirect.newCall(authorizeRequest).execute().use { response ->
            responseCookies(response.request.url, response.headers.values("Set-Cookie"))
                .forEach { (key, value) -> cookies[key] = value }
            val location = response.header("Location").orEmpty()
            check(response.code in 300..399 && location.isNotBlank()) {
                "QQ OAuth 授权未返回跳转地址（HTTP ${response.code}）"
            }
            parseQqOAuthCode(response.request.url, location)
                ?: error("QQ OAuth 授权完成，但未返回 code")
        }

        val payload = buildQqConnectLoginPayload(qqGtkHash(pSkey), oauthCode)
        cookies["login_type"] = "1"
        cookies["tmeLoginType"] = "2"
        var lastError = "QQ 音乐播放票据交换失败"
        for (endpoint in QQ_MUSIC_ENDPOINTS) {
            try {
                // QQ's web client sends the JSON RPC envelope with this legacy content type.
                // Keep it for parity with the working browser protocol.
                val request = Request.Builder().url(endpoint).post(payload.toRequestBody(FORM))
                    .header("User-Agent", DESKTOP_UA)
                    .header("Referer", QQ_REDIRECT)
                    .header("Origin", "https://y.qq.com")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Cookie", joinCookies(cookies))
                    .build()
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    responseCookies(response.request.url, response.headers.values("Set-Cookie"))
                        .forEach { (key, value) -> cookies[key] = value }
                    val raw = response.body?.string().orEmpty()
                    val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                    val req = root?.get("req") as? JsonObject
                    if (root != null) {
                        check((root.int("code") ?: 0) == 0 && (req?.int("code") ?: 0) == 0) {
                            req?.text("message") ?: req?.text("msg") ?: root.text("message") ?: "接口拒绝登录"
                        }
                        val data = req?.get("data") as? JsonObject ?: JsonObject(emptyMap())
                        qqLoginDataCookies(data, loginType = "1").forEach { (key, value) -> cookies[key] = value }
                    }
                    return saveQq(ticket, cookies)
                }
            } catch (error: Exception) {
                lastError = error.message ?: lastError
            }
        }
        pending.remove(ticket.id)
        return PlatformQrLoginResult.Failed(lastError)
    }

    private fun createWechat(): PlatformQrLoginTicket {
        val state = "songguo-${System.nanoTime()}"
        val loginUrl = url(QQ_WX_CONNECT, linkedMapOf(
            "appid" to QQ_WX_APP_ID, "redirect_uri" to QQ_WX_REDIRECT, "response_type" to "code",
            "scope" to "snsapi_login", "state" to state,
            "href" to "https://y.qq.com/mediastyle/music_v17/src/css/popup_wechat.css#wechat_redirect",
        ))
        val pageRequest = Request.Builder().url(loginUrl).get().header("User-Agent", DESKTOP_UA)
            .header("Referer", "https://y.qq.com/").build()
        val uuid = client.newCall(pageRequest).execute().use { response ->
            check(response.isSuccessful) { "微信二维码创建失败（HTTP ${response.code}）" }
            parseWechatUuid(response.body?.string().orEmpty())
        }
        check(uuid.isNotBlank()) { "微信登录页没有返回二维码标识" }
        val imageUrl = "$QQ_WX_QRCODE/${Uri.encode(uuid)}"
        val image: ByteArray = client.newCall(Request.Builder().url(imageUrl).get().header("User-Agent", DESKTOP_UA)
            .header("Referer", QQ_WX_CONNECT).build()).execute().use { response ->
            check(response.isSuccessful) { "微信二维码图片下载失败（HTTP ${response.code}）" }
            response.body?.bytes() ?: byteArrayOf()
        }
        check(image.isNotEmpty()) { "微信二维码图片为空" }
        return ticket(PlatformQrLoginType.QQ_WECHAT, Pending.Wechat(uuid, state), image, null, 5 * 60_000L)
    }

    private suspend fun checkWechat(ticket: PlatformQrLoginTicket, state: Pending.Wechat): PlatformQrLoginResult {
        val request = Request.Builder().url(url(QQ_WX_CHECK, linkedMapOf(
            "uuid" to state.uuid, "_" to System.currentTimeMillis().toString(),
        ))).get().header("User-Agent", DESKTOP_UA).header("Referer", QQ_WX_CONNECT).build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val code = Regex("wx_errcode\\s*=\\s*'?([0-9]+)'?").find(raw)?.groupValues?.get(1).orEmpty()
            return when (code) {
                "402" -> expired(ticket)
                "404" -> PlatformQrLoginResult.Scanned
                "408" -> PlatformQrLoginResult.Waiting
                "405" -> {
                    val wxCode = Regex("wx_code\\s*=\\s*[\"']([^\"']*)[\"']").find(raw)?.groupValues?.get(1).orEmpty()
                    if (wxCode.isBlank()) PlatformQrLoginResult.Failed("微信授权成功，但未返回授权码")
                    else loginQqWithWechat(ticket, wxCode)
                }
                else -> PlatformQrLoginResult.Failed("微信登录状态异常${code.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()}")
            }
        }
    }

    private suspend fun loginQqWithWechat(ticket: PlatformQrLoginTicket, wxCode: String): PlatformQrLoginResult {
        val body = buildJsonObject {
            put("comm", buildJsonObject {
                put("tmeAppID", "qqmusic"); put("tmeLoginType", "1"); put("g_tk", 5381)
                put("platform", "yqq"); put("ct", 24); put("cv", 0)
            })
            put("req", buildJsonObject {
                put("module", "music.login.LoginServer"); put("method", "Login")
                put("param", buildJsonObject { put("strAppid", QQ_WX_APP_ID); put("code", wxCode) })
            })
        }.toString()
        var lastError = "QQ 音乐微信授权失败"
        QQ_MUSIC_ENDPOINTS.forEach { endpoint ->
            val request = Request.Builder().url(endpoint).post(body.toRequestBody(FORM))
                .header("User-Agent", DESKTOP_UA).header("Referer", QQ_WX_REDIRECT)
                .header("Origin", "https://y.qq.com").header("Accept", "*/*")
                .header("Cookie", "login_type=2").build()
            runCatching {
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val cookies = responseCookies(response.request.url, response.headers.values("Set-Cookie")).toMutableMap()
                    val root = json.parseToJsonElement(response.body?.string().orEmpty()) as JsonObject
                    val req = root["req"] as? JsonObject
                    check(root.int("code") == 0 && req?.int("code") == 0) {
                        req?.text("message") ?: req?.text("msg") ?: root.text("message") ?: "接口拒绝登录"
                    }
                    val data = req?.get("data") as? JsonObject ?: JsonObject(emptyMap())
                    qqLoginDataCookies(data, loginType = "2").forEach { (key, value) -> cookies[key] = value }
                    return saveQq(ticket, cookies)
                }
            }.onFailure { lastError = it.message ?: lastError }
        }
        return PlatformQrLoginResult.Failed(lastError)
    }

    private suspend fun saveQq(ticket: PlatformQrLoginTicket, input: MutableMap<String, String>): PlatformQrLoginResult {
        val normalized = normalizeQqQrCookies(input)
        val uin = first(normalized, "uin", "musicid", "qqmusic_uin")
        val musicKey = first(normalized, "qm_keyst", "qqmusic_key", "musickey", "music_key")
        if (uin.isBlank() || musicKey.isBlank()) {
            pending.remove(ticket.id)
            return PlatformQrLoginResult.Failed("QQ 授权完成，但 QQ 音乐返回的播放票据不完整，请刷新二维码重试")
        }
        val session = accounts.saveWebCookies(MusicSource.QQ, listOf(joinCookies(normalized)))
        pending.remove(ticket.id)
        return PlatformQrLoginResult.Success(session)
    }

    private fun createKugou(type: PlatformQrLoginType): PlatformQrLoginTicket {
        val edition = checkNotNull(type.kugouEdition)
        val device = initKugouDevice()
        val root = kugouLoginGet(KUGOU_QR_CREATE, linkedMapOf(
            "appid" to "1001", "type" to "1", "plat" to "4",
            "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=${edition.appId}&",
            "srcappid" to "2919",
        ), device, edition)
        val data = root["data"] as? JsonObject ?: root
        val key = data.text("qrcode").orEmpty().ifBlank { data.text("key").orEmpty() }
        check(key.isNotBlank()) { root.text("error") ?: "酷狗二维码创建失败" }
        val content = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=${Uri.encode(key)}"
        return ticket(type, Pending.Kugou(key, edition, device), null, content, 4 * 60_000L)
    }

    private suspend fun checkKugou(ticket: PlatformQrLoginTicket, state: Pending.Kugou): PlatformQrLoginResult {
        val root = kugouLoginGet(KUGOU_QR_CHECK, linkedMapOf(
            "plat" to "4", "srcappid" to "2919", "qrcode" to state.key,
            "dev" to state.cookies["KUGOU_API_MID"].orDash(),
        ), state.cookies, state.edition)
        val data = root["data"] as? JsonObject ?: root
        return when (data.int("status")) {
            1 -> PlatformQrLoginResult.Waiting
            2, 3 -> PlatformQrLoginResult.Scanned
            -1, 0, 5, 6 -> expired(ticket)
            4 -> {
                val token = data.text("token").orEmpty()
                val userId = data.text("userid").orEmpty().ifBlank { data["userid"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                if (token.isBlank() || userId.isBlank() || userId == "0") {
                    PlatformQrLoginResult.Failed("酷狗扫码成功，但账号票据不完整")
                } else {
                    // The QR result can also carry vip_token/vip_type and other account-scoped
                    // primitives required by the authenticated playback endpoint. Preserve them
                    // instead of reducing a successful login to token + userid only.
                    data.forEach { (key, value) ->
                        (value as? JsonPrimitive)?.contentOrNull
                            ?.takeIf(String::isNotBlank)
                            ?.let { state.cookies[key] = it }
                    }
                    state.cookies["token"] = token
                    state.cookies["userid"] = userId
                    state.cookies["kg_mid"] = state.cookies["KUGOU_API_MID"].orEmpty()
                    runCatching { registerKugouDevice(state.cookies, state.edition) }
                    state.cookies["kg_dfid"] = state.cookies["dfid"].orEmpty()
                    val session = accounts.saveKugouQrCookies(state.edition, kugouQrSessionCookie(state.cookies))
                    pending.remove(ticket.id)
                    PlatformQrLoginResult.Success(session)
                }
            }
            else -> PlatformQrLoginResult.Failed(root.text("error") ?: "酷狗登录状态异常")
        }
    }

    /** Official Qishui Passport QR flow, signed by the isolated Chromium security runtime. */
    private suspend fun createQishui(): PlatformQrLoginTicket {
        qishuiPassport.clearSessionCookies()
        val response = qishuiPassport.request(
            method = "GET",
            pathname = "/passport/web/get_qrcode/",
            params = linkedMapOf(
                "next" to QISHUI_API_BASE,
                "need_logo" to "false",
                "need_short_url" to "false",
            ),
        )
        val root = responseJson(response.body, "汽水登录")
        val data = root["data"] as? JsonObject ?: root
        val errorCode = data.int("error_code") ?: 0
        check(errorCode == 0) {
            data.text("description") ?: root.text("message") ?: "汽水二维码创建失败（$errorCode）"
        }
        val token = data.text("token").orEmpty()
        check(token.isNotBlank()) { "汽水二维码缺少登录令牌" }
        val scanUrl = qishuiScanUrl(data.text("qrcode_index_url").orEmpty(), token)
        val cookies = mutableMapOf<String, String>().apply { mergeCookieHeader(this, response.cookieHeader) }
        return ticket(
            PlatformQrLoginType.QISHUI,
            Pending.Qishui(token, cookies),
            image = null,
            content = scanUrl,
            life = 5 * 60_000L,
        )
    }

    private suspend fun checkQishui(
        ticket: PlatformQrLoginTicket,
        state: Pending.Qishui,
    ): PlatformQrLoginResult {
        val response = qishuiPassport.request(
            method = "POST",
            pathname = "/passport/web/check_qrconnect/",
            form = linkedMapOf(
                "need_logo" to "false",
                "need_short_url" to "false",
                "is_frontier" to "true",
                "token" to state.token,
                "is_new_login" to "1",
                "next" to QISHUI_API_BASE,
            ),
        )
        val root = responseJson(response.body, "汽水登录")
        val data = root["data"] as? JsonObject ?: root
        mergeCookieHeader(state.cookies, response.cookieHeader)
        mergeCookieHeader(state.cookies, data.text("session_cookie").orEmpty())

        val errorCode = data.int("error_code") ?: 0
        val status = data.text("status").orEmpty().lowercase()
        val hasSession = QISHUI_SESSION_COOKIE_NAMES.any { !state.cookies[it].isNullOrBlank() }
        return when {
            errorCode == 2 || status in setOf("expired", "timeout") -> expired(ticket)
            errorCode == 7 -> PlatformQrLoginResult.Failed("汽水登录安全校验暂时限流，正在等待后自动重试")
            errorCode == 2046 -> PlatformQrLoginResult.Failed("账号需要额外安全验证，请先在汽水音乐中完成确认，再刷新二维码")
            errorCode != 0 -> PlatformQrLoginResult.Failed(
                data.text("description") ?: root.text("message") ?: "汽水登录失败（$errorCode）",
            )
            hasSession || status in setOf("3", "confirmed", "success") -> {
                if (!hasSession) {
                    PlatformQrLoginResult.Failed("汽水授权完成，但未返回账号会话，请刷新二维码重试")
                } else {
                    val session = accounts.saveWebCookies(
                        MusicSource.QISHUI,
                        listOf(joinCookies(state.cookies)),
                    )
                    pending.remove(ticket.id)
                    PlatformQrLoginResult.Success(session)
                }
            }
            status in setOf("2", "scanned") -> PlatformQrLoginResult.Scanned
            else -> PlatformQrLoginResult.Waiting
        }
    }

    private fun kugouLoginGet(api: String, extra: Map<String, String>, cookies: Map<String, String>, edition: KugouClientEdition): JsonObject {
        val now = System.currentTimeMillis().div(1000).toString()
        val params = linkedMapOf(
            "dfid" to cookies["dfid"].orDash(), "mid" to cookies["KUGOU_API_MID"].orDash(), "uuid" to "-",
            "appid" to edition.appId, "clientver" to edition.clientVersion, "clienttime" to now,
        ).apply { putAll(extra) }
        params["signature"] = kugouWebSignature(params)
        val request = Request.Builder().url(url(api, params)).get().applyKugouHeaders(params, cookies).build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            check(response.isSuccessful) { "酷狗登录服务 HTTP ${response.code}" }
            return json.parseToJsonElement(raw) as? JsonObject ?: error("酷狗登录返回格式无效")
        }
    }

    private fun registerKugouDevice(cookies: MutableMap<String, String>, edition: KugouClientEdition) {
        val seed = randomKugou(6).lowercase()
        val digest = md5(seed)
        val key = digest.substring(0, 16).toByteArray()
        val iv = digest.substring(16, 32).toByteArray()
        val guid = cookies["KUGOU_API_GUID"].orEmpty()
        val deviceJson = """{"availableRamSize":4983533568,"availableRomSize":48114719,"availableSDSize":48114717,"basebandVer":"","batteryLevel":100,"batteryStatus":3,"brand":"Redmi","buildSerial":"unknown","device":"marble","imei":"$guid","imsi":"","manufacturer":"Xiaomi","uuid":"$guid","accelerometer":false,"accelerometerValue":"","gravity":false,"gravityValue":"","gyroscope":false,"gyroscopeValue":"","light":false,"lightValue":"","magnetic":false,"magneticValue":"","orientation":false,"orientationValue":"","pressure":false,"pressureValue":"","step_counter":false,"step_counterValue":"","temperature":false,"temperatureValue":""}"""
        val encrypted = aesCbc(deviceJson.toByteArray(), key, iv, Cipher.ENCRYPT_MODE)
        val data = Base64.getEncoder().encodeToString(encrypted)
        val rsaPayload = """{"aes":"$seed","token":"${cookies["token"]}","uid":"${cookies["userid"]}"}"""
        val p = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.ENCRYPT_MODE, edition.devicePublicKey())
            doFinal(rsaPayload.toByteArray())
        }.joinToString("") { "%02X".format(it) }
        val now = System.currentTimeMillis().div(1000).toString()
        val params = linkedMapOf(
            "dfid" to cookies["dfid"].orDash(), "mid" to cookies["KUGOU_API_MID"].orDash(), "uuid" to "-",
            "appid" to edition.appId, "clientver" to edition.clientVersion, "clienttime" to now,
            "token" to cookies["token"].orEmpty(), "userid" to cookies["userid"].orEmpty(),
            "part" to "1", "platid" to "1", "p" to p,
        )
        params["signature"] = kugouAndroidSignature(params, data, edition.androidSalt)
        val request = Request.Builder().url(url(KUGOU_REGISTER, params)).post(data.toRequestBody(null))
            .applyKugouHeaders(params, cookies).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "酷狗设备注册 HTTP ${response.code}" }
            var bytes = response.body?.bytes() ?: byteArrayOf()
            if (!String(bytes).trimStart().startsWith("{")) bytes = aesCbc(bytes, key, iv, Cipher.DECRYPT_MODE)
            val root = json.parseToJsonElement(String(bytes)) as? JsonObject ?: error("酷狗设备注册返回格式无效")
            check(root.int("status") == 1) { root.text("error") ?: "酷狗设备注册失败" }
            (root["data"] as? JsonObject)?.text("dfid")?.takeIf(String::isNotBlank)?.let { cookies["dfid"] = it }
        }
    }

    private fun ticket(type: PlatformQrLoginType, state: Pending, image: ByteArray?, content: String?, life: Long): PlatformQrLoginTicket {
        val id = UUID.randomUUID().toString()
        pending[id] = state
        return PlatformQrLoginTicket(id, type, image, content, System.currentTimeMillis() + life)
    }

    private fun expired(ticket: PlatformQrLoginTicket): PlatformQrLoginResult {
        pending.remove(ticket.id)
        return PlatformQrLoginResult.Expired
    }

    private fun initKugouDevice(): MutableMap<String, String> {
        val guid = UUID.randomUUID().toString().lowercase()
        val sum = MessageDigest.getInstance("MD5").digest(guid.toByteArray())
        return mutableMapOf(
            "KUGOU_API_GUID" to guid,
            "KUGOU_API_MID" to BigInteger(1, sum).toString(),
            "KUGOU_API_MAC" to randomKugou(12),
            "KUGOU_API_DEV" to randomKugou(16),
        )
    }

    private fun Request.Builder.applyKugouHeaders(params: Map<String, String>, cookies: Map<String, String>) =
        header("User-Agent", KUGOU_UA).header("dfid", params["dfid"].orDash())
            .header("clienttime", params["clienttime"].orEmpty()).header("mid", params["mid"].orDash())
            .header("kg-rc", "1").header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").header("Cookie", kugouRequestCookie(cookies))

    private fun kugouWebSignature(params: Map<String, String>) =
        md5(KUGOU_WEB_SIGN + params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" } + KUGOU_WEB_SIGN)

    private fun aesCbc(value: ByteArray, key: ByteArray, iv: ByteArray, mode: Int): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS7Padding").run {
            init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(value)
        }

    private fun randomKugou(length: Int): String {
        val bytes = ByteArray(length).also(SecureRandom()::nextBytes)
        return String(CharArray(length) { KUGOU_CHARS[(bytes[it].toInt() and 0xff) % KUGOU_CHARS.length] })
    }

    private fun parseWechatUuid(raw: String): String = listOf(
        "connect/l/qrconnect\\?uuid=([A-Za-z0-9_-]+)",
        "window\\.QRLogin\\.uuid\\s*=\\s*\"([^\"]+)\"",
        "/connect/qrcode/([A-Za-z0-9_-]+)",
    ).firstNotNullOfOrNull { Regex(it).find(raw)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

    private fun hash33(value: String): Int {
        var hash = 0
        value.forEach { hash += (hash shl 5) + it.code }
        return hash and 0x7fffffff
    }

    private fun responseCookies(url: HttpUrl, values: List<String>) = parseResponseCookies(url, values)

    private fun responseJson(raw: String, provider: String): JsonObject =
        json.parseToJsonElement(raw) as? JsonObject ?: error("${provider}返回格式无效")

    private fun mergeCookieHeader(target: MutableMap<String, String>, raw: String) {
        raw.split(';').forEach { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@forEach
            val name = part.substring(0, separator).trim()
            val value = part.substring(separator + 1).trim()
            if (name.isNotBlank() && value.isNotBlank() && name.lowercase() !in COOKIE_ATTRIBUTES) {
                target[name] = value
            }
        }
    }

    private fun joinCookies(values: Map<String, String>) = values.entries.filter { it.key.isNotBlank() && it.value.isNotBlank() }
        .sortedBy { it.key }.joinToString("; ") { "${it.key}=${it.value}" }

    private fun first(values: Map<String, String>, vararg keys: String) = keys.firstNotNullOfOrNull {
        values[it]?.trim()?.takeIf(String::isNotBlank)
    }.orEmpty()

    private fun url(base: String, params: Map<String, String>): String = base.toHttpUrl().newBuilder().apply {
        params.forEach { (key, value) -> addQueryParameter(key, value) }
    }.build().toString()

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull
    private fun String?.orDash() = this?.takeIf(String::isNotBlank) ?: "-"
    private fun md5(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val QQ_QR_SHOW = "https://ssl.ptlogin2.qq.com/ptqrshow"
        const val QQ_QR_CHECK = "https://ssl.ptlogin2.qq.com/ptqrlogin"
        const val QQ_LOGIN_JUMP = "https://graph.qq.com/oauth2.0/login_jump"
        const val QQ_AUTHORIZE = "https://graph.qq.com/oauth2.0/authorize"
        const val QQ_CONNECT_APP_ID = "100497308"
        const val QQ_REDIRECT = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/"
        const val QQ_WX_CONNECT = "https://open.weixin.qq.com/connect/qrconnect"
        const val QQ_WX_QRCODE = "https://open.weixin.qq.com/connect/qrcode"
        const val QQ_WX_CHECK = "https://lp.open.weixin.qq.com/connect/l/qrconnect"
        const val QQ_WX_REDIRECT = "https://y.qq.com/portal/wx_redirect.html?login_type=2&surl=https://y.qq.com/"
        const val QQ_WX_APP_ID = "wx48db31d50e334801"
        val QQ_MUSIC_ENDPOINTS = listOf("https://u.y.qq.com/cgi-bin/musicu.fcg", "https://szu.y.qq.com/cgi-bin/musicu.fcg", "https://shu.y.qq.com/cgi-bin/musicu.fcg")
        val FORM = "application/x-www-form-urlencoded".toMediaType()
        const val KUGOU_QR_CREATE = "https://login-user.kugou.com/v2/qrcode"
        const val KUGOU_QR_CHECK = "https://login-user.kugou.com/v2/get_userinfo_qrcode"
        const val KUGOU_REGISTER = "https://userservice.kugou.com/risk/v2/r_register_dev"
        const val KUGOU_WEB_SIGN = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        const val KUGOU_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
        const val QISHUI_API_BASE = "https://api.qishui.com"
        val QISHUI_SESSION_COOKIE_NAMES = setOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt")
        val COOKIE_ATTRIBUTES = setOf("path", "domain", "expires", "max-age", "samesite", "secure", "httponly")
        const val KUGOU_CHARS = "1234567890ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        const val LOGIN_LOG_TAG = "PlatformQrLogin"
    }
}

internal fun qishuiScanUrl(indexUrl: String, fallbackToken: String): String {
    val token = indexUrl.toHttpUrlOrNull()?.queryParameter("token")
        ?.takeIf(String::isNotBlank)
        ?: fallbackToken.trim()
    require(token.isNotBlank()) { "汽水二维码缺少 token" }
    return "https://bff-pc.qishui.com/light/invoke/scan_login".toHttpUrl().newBuilder()
        .addQueryParameter("token", token)
        .addQueryParameter("os", "Windows")
        .addQueryParameter("computer_name", "SONG")
        .build()
        .toString()
}
