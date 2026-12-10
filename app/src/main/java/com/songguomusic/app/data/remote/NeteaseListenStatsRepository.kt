package com.songguomusic.app.data.remote

import android.util.Base64
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** 官方听歌足迹三项时长，单位均为秒；拿不到的项为 null，卡片显示占位符。 */
data class NeteaseListenStats(
    val totalSeconds: Long?,
    val weekSeconds: Long?,
    val todaySeconds: Long?,
)

sealed interface NeteaseListenStatsState {
    data object LoggedOut : NeteaseListenStatsState
    data object Loading : NeteaseListenStatsState
    data class Loaded(val nickname: String, val stats: NeteaseListenStats) : NeteaseListenStatsState
    data object Failed : NeteaseListenStatsState
}

/**
 * 网易云官方「听歌足迹」时长（主页『听歌足迹』卡片的数据源）：
 * - 总时长：POST /api/content/activity/listen/data/total
 * - 本周时长 + 每日明细：POST /api/content/activity/listen/data/realtime/report?type=week
 *   今日时长从当天明细里取（响应若有专门的今日字段则优先）。
 *
 * 传输照本项目既有方式：先走 eapi（interface.music.163.com/eapi，AES/ECB + MD5，
 * 与 [NeteaseListenSyncReporter] 的对账请求同写法），业务 code 非 200 时再用 weapi
 * 后备（与 [NeteaseAccountRepository] 的 weapiPost 同算法）。cookie 取当前登录会话，
 * 与其他网易云功能同一账号边界。结果在内存里缓存约 10 分钟，失败不抛到 UI：
 * 有旧缓存就继续展示旧值，没有就进入 [NeteaseListenStatsState.Failed] 低调提示。
 */
@Singleton
class NeteaseListenStatsRepository @Inject constructor(
    private val accounts: NeteaseAccountRepository,
    private val client: OkHttpClient,
) {
    private val mutableState = MutableStateFlow<NeteaseListenStatsState>(NeteaseListenStatsState.LoggedOut)
    val state: StateFlow<NeteaseListenStatsState> = mutableState.asStateFlow()

    private val refreshMutex = Mutex()
    private var cache: Cache? = null

    /** 与 NCBL 上报器一致：进程内稳定的随机设备 id，不落盘、不与账号绑定。 */
    private val deviceId: String by lazy { UUID.randomUUID().toString() }

    private data class Cache(val userId: Long, val stats: NeteaseListenStats, val fetchedAtMs: Long)

    /**
     * 卡片可见且已登录时由 HomeViewModel 调用；未登录时同步把状态收回 LoggedOut。
     * 缓存新鲜（同账号、TTL 内）时直接回放缓存，不发请求。
     */
    suspend fun refreshIfStale() {
        val session = accounts.session.first()
        if (session == null || session.profile.userId <= 0) {
            cache = null
            mutableState.value = NeteaseListenStatsState.LoggedOut
            return
        }
        refreshMutex.withLock {
            val cached = cache
            if (cached != null && cached.userId == session.profile.userId &&
                System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS
            ) {
                mutableState.value = NeteaseListenStatsState.Loaded(session.profile.nickname, cached.stats)
                return
            }
            if (cached == null || cached.userId != session.profile.userId) {
                mutableState.value = NeteaseListenStatsState.Loading
            }
            val stats = runCatching {
                withContext(Dispatchers.IO) { fetchStats(session.cookie) }
            }.getOrNull()
            if (stats == null) {
                mutableState.value = if (cached != null && cached.userId == session.profile.userId) {
                    NeteaseListenStatsState.Loaded(session.profile.nickname, cached.stats)
                } else {
                    NeteaseListenStatsState.Failed
                }
                return
            }
            cache = Cache(session.profile.userId, stats, System.currentTimeMillis())
            mutableState.value = NeteaseListenStatsState.Loaded(session.profile.nickname, stats)
        }
    }

    private fun fetchStats(cookie: String): NeteaseListenStats {
        val totalRoot = runCatching { postListenData(TOTAL_PATH, JSONObject(), cookie) }.getOrNull()
        val weekRoot = runCatching {
            postListenData(WEEK_REPORT_PATH, JSONObject().put("type", "week"), cookie)
        }.getOrNull()
        if (totalRoot == null && weekRoot == null) error("听歌足迹接口不可用")
        val today = LocalDate.now()
        val (weekSeconds, todaySeconds) = weekRoot?.let {
            NeteaseListenDataParser.weekSeconds(it, today)
        } ?: (null to null)
        return NeteaseListenStats(
            totalSeconds = totalRoot?.let(NeteaseListenDataParser::totalSeconds),
            weekSeconds = weekSeconds,
            todaySeconds = todaySeconds,
        )
    }

    /** 先 eapi，业务 code 非 200 再 weapi 后备；两边都失败才抛错。 */
    private fun postListenData(path: String, payload: JSONObject, cookie: String): JSONObject {
        val eapiBody = runCatching { eapiPost(path, payload, cookie) }.getOrNull()
        val eapiRoot = eapiBody?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (eapiRoot != null && isBusinessSuccess(eapiRoot)) {
            return eapiRoot
        }
        val weapiBody = weapiPost(path, payload, cookie)
        val weapiRoot = JSONObject(weapiBody)
        if (!isBusinessSuccess(weapiRoot)) {
            error("听歌足迹接口返回异常（${weapiRoot.optInt("code", -1)}）")
        }
        return weapiRoot
    }

    private fun isBusinessSuccess(root: JSONObject): Boolean =
        !root.has("code") || root.optInt("code", -1) == 200

    // ---------------------------------------------------------------------------
    // eapi：与 NeteaseListenSyncReporter.recentPlayedSongs 同一套写法
    // （payload 内嵌 PC header 对象，AES/ECB + MD5 摘要，interface 域名）。
    // ---------------------------------------------------------------------------

    private fun eapiPost(path: String, payload: JSONObject, cookie: String): String {
        val data = JSONObject(payload.toString()).put("header", neteaseRequestHeader(cookie))
        val params = encryptEapi(path, data.toString())
        val request = Request.Builder()
            .url("https://interface.music.163.com/eapi/${path.removePrefix("/api/")}")
            .header("User-Agent", NETEASE_PC_USER_AGENT)
            .header("Cookie", cookie)
            .post(FormBody.Builder().add("params", params).build())
            .build()
        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful || body.isBlank()) throw IOException("听歌足迹读取失败（${response.code}）")
            body
        }
    }

    private fun neteaseRequestHeader(cookie: String): JSONObject {
        val cookies = parseCookieValues(cookie)
        return JSONObject().put("os", "pc").put("osver", "Microsoft-Windows-10-Professional-build-19045-64bit")
            .put("appver", "3.0.18.203152").put("deviceId", deviceId)
            .put("versioncode", "203152").put("buildver", "203152")
            .put("resolution", "1920x1080").put("channel", "netease")
            .put("requestId", "${System.currentTimeMillis()}_${UUID.randomUUID()}")
            .put("__csrf", cookies["__csrf"].orEmpty()).apply {
                listOf("MUSIC_U", "MUSIC_A").forEach { name -> cookies[name]?.let { put(name, it) } }
            }
    }

    private fun encryptEapi(path: String, text: String): String {
        val message = "nobody${path}use${text}md5forencrypt"
        val digest = MessageDigest.getInstance("MD5")
            .digest(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val plain = "$path-36cd479b6b5-$text-36cd479b6b5-$digest"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(EAPI_KEY.toByteArray(), "AES"))
        return cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }
    }

    // ---------------------------------------------------------------------------
    // weapi 后备：与 NeteaseAccountRepository.weapiPost 同算法
    // （双层 AES-CBC + RSA 随机密钥，music.163.com/weapi）。
    // ---------------------------------------------------------------------------

    private fun weapiPost(path: String, payload: JSONObject, sessionCookie: String): String {
        val cookies = parseCookieValues(sessionCookie)
        val csrf = cookies["__csrf"].orEmpty()
        val data = JSONObject(payload.toString()).put("csrf_token", csrf)
        val secretKey = buildString(16) {
            repeat(16) { append(BASE62[secureRandom.nextInt(BASE62.length)]) }
        }
        val first = aesCbcBase64(data.toString(), WEAPI_PRESET_KEY)
        val params = aesCbcBase64(first, secretKey)
        val rsa = Cipher.getInstance("RSA/ECB/NoPadding")
        rsa.init(Cipher.ENCRYPT_MODE, weapiPublicKey)
        val encSecKey = rsa.doFinal(secretKey.reversed().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val cookieHeader = buildString {
            append(sessionCookie.trim().trimEnd(';'))
            if (isNotEmpty()) append("; ")
            append("__remember_me=true; os=pc; appver=3.1.17.204416")
        }
        val request = Request.Builder()
            .url("https://music.163.com/weapi/${path.removePrefix("/api/")}")
            .header("Referer", "https://music.163.com/")
            .header("User-Agent", WEAPI_USER_AGENT)
            .header("Cookie", cookieHeader)
            .post(FormBody.Builder().add("params", params).add("encSecKey", encSecKey).build())
            .build()
        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful || body.isBlank()) throw IOException("听歌足迹读取失败（${response.code}）")
            body
        }
    }

    private fun aesCbcBase64(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(WEAPI_IV.toByteArray(Charsets.UTF_8)),
        )
        return Base64.encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun parseCookieValues(cookie: String): Map<String, String> = cookie.split(';').mapNotNull { part ->
        val pair = part.trim().split('=', limit = 2)
        pair.takeIf { it.size == 2 && it[0].isNotBlank() }?.let { it[0].trim() to it[1].trim() }
    }.toMap()

    private companion object {
        const val TOTAL_PATH = "/api/content/activity/listen/data/total"
        const val WEEK_REPORT_PATH = "/api/content/activity/listen/data/realtime/report"
        const val CACHE_TTL_MS = 10 * 60_000L
        const val EAPI_KEY = "e82ckenh8dichen8"
        const val WEAPI_PRESET_KEY = "0CoJUm6Qyw8W8jud"
        const val WEAPI_IV = "0102030405060708"
        const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        const val NETEASE_PC_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36 NeteaseMusicDesktop/3.0.18.203152"
        const val WEAPI_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 Edg/124.0.0.0"
        val secureRandom = SecureRandom()
        val weapiPublicKey by lazy {
            val pem = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB"
            KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT))
            )
        }
    }
}

/**
 * 听歌足迹响应解析（集中一处）。字段与单位已经真机原始响应确认（2026-12-10），
 * 精确路径优先，读不到时才走后面的启发式候选扫描兜底：
 * - total：`data.totalDuration`，单位**秒**。
 * - realtime/report：`data.listenTimeDistributionBlock.playDuration` 是本周总时长，
 *   单位**分钟**；同块的 `durationDetails` 是每日明细，元素 `period` 为
 *   yyyy-MM-dd 日期、`duration` 单位**分钟**，今日取 period 等于今天的那条。
 * 启发式兜底仍按 realtime 侧默认分钟处理（键名自带 second/minute/hour/ms
 * 明确单位提示时按提示换算），并用上限过滤明显不是时长的数值（如时间戳）。
 */
internal object NeteaseListenDataParser {

    /** 总时长上限：约 31 年连续收听，超过必是误读（如时间戳）。 */
    private const val TOTAL_CAP_SECONDS = 1_000_000_000L
    /** 一周上限：两周的秒数，留足余量。 */
    private const val WEEK_CAP_SECONDS = 14 * 86_400L
    /** 单日上限：两天的秒数。 */
    private const val DAY_CAP_SECONDS = 2 * 86_400L

    /** 通用时长候选键片段，按优先级排列（越靠前越先命中）。 */
    private val DURATION_HINTS = listOf(
        "listenseconds", "listensecond", "listensec",
        "listenminutes", "listenminute", "listenhours", "listenhour",
        "listentime", "listeningtime",
        "durationseconds", "duration",
        "totalseconds", "totalminutes", "totalhours", "totaltime",
        "seconds", "second", "minutes", "minute", "hours", "hour",
        "playtime",
    )

    /** 周汇总优先认带 week 的键，避免误读成今日字段。 */
    private val WEEK_SUMMARY_HINTS = listOf(
        "weeklistentime", "weeklistenseconds", "weektotaltime", "weekduration", "weekseconds", "weektime",
    ) + DURATION_HINTS

    private val DATE_HINTS = listOf("date", "daytime", "timestamp", "datetime", "time", "day")
    private val ARRAY_KEY_HINTS = listOf("list", "detail", "daily", "days", "records", "items", "data", "week")

    /** 总时长：优先已确认字段 data.totalDuration（秒）；兜底再走候选扫描。 */
    fun totalSeconds(root: JSONObject): Long? {
        (root.optJSONObject("data")?.opt("totalDuration") as? Number)?.let { number ->
            val seconds = number.toDouble()
            if (seconds.isFinite() && seconds >= 0) {
                seconds.roundToLong().takeIf { it in 0..TOTAL_CAP_SECONDS }?.let { return it }
            }
        }
        (root.opt("data") as? Number)?.let { number ->
            return toSeconds("data", number.toDouble(), TOTAL_CAP_SECONDS)
        }
        return summaryObjects(root).firstNotNullOfOrNull { findDuration(it, DURATION_HINTS, TOTAL_CAP_SECONDS) }
    }

    /** 已确认的周数据块：data.listenTimeDistributionBlock，拿不到返回 null。 */
    private fun weekBlock(root: JSONObject): JSONObject? =
        root.optJSONObject("data")?.optJSONObject("listenTimeDistributionBlock")

    /** 分钟数转秒（realtime/report 侧已确认单位），超上限视为误读返回 null。 */
    private fun minutesToSeconds(value: Any?, capSeconds: Long): Long? {
        val minutes = when (value) {
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull() ?: return null
            else -> return null
        }
        if (!minutes.isFinite() || minutes < 0) return null
        return (minutes * 60).roundToLong().takeIf { it in 0..capSeconds }
    }

    /**
     * 返回 (本周总时长, 今日时长)；本周优先用汇总字段，没有就把每日明细求和。
     * realtime/report 的时长单位是分钟（已真机校准），故本函数内所有时长读取
     * 都传 defaultMinutes = true，键名自带单位提示的仍按提示换算。
     */
    fun weekSeconds(root: JSONObject, today: LocalDate): Pair<Long?, Long?> {
        // 精确路径（已真机确认）：playDuration 是本周总时长（分钟）；
        // durationDetails 是每日明细，period 为 yyyy-MM-dd、duration 为分钟。
        val block = weekBlock(root)
        val exactWeek = block?.let { minutesToSeconds(it.opt("playDuration"), WEEK_CAP_SECONDS) }
        val details = block?.optJSONArray("durationDetails")
        val detailSeconds = details?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { minutesToSeconds(it.opt("duration"), DAY_CAP_SECONDS) }
            }
        }
        val exactToday = details?.let { array ->
            (0 until array.length()).firstNotNullOfOrNull { index ->
                val item = array.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                if (item.optString("period") == today.toString()) {
                    minutesToSeconds(item.opt("duration"), DAY_CAP_SECONDS)
                } else {
                    null
                }
            }
        }
        val summary = summaryObjects(root).firstNotNullOfOrNull {
            findDuration(it, WEEK_SUMMARY_HINTS, WEEK_CAP_SECONDS, defaultMinutes = true)
        }
        val entries = dailyEntries(root, today)
        val entrySeconds = entries.mapNotNull { entry ->
            findDuration(entry, DURATION_HINTS, DAY_CAP_SECONDS, defaultMinutes = true)
        }
        // 兜底：明细数组恰好 7 条且完全没有可解析日期时，整组按「周日开头的一周明细」处理，
        // 本周求和与今日下标都走这组（与官方足迹页的周界一致）。
        val positional = if (entries.isEmpty()) {
            weekArrayEntries(root).takeIf { days -> days.all { entryDate(it, today) == null } }
        } else {
            null
        }
        val positionalSeconds = positional?.mapNotNull {
            findDuration(it, DURATION_HINTS, DAY_CAP_SECONDS, defaultMinutes = true)
        }
        val week = exactWeek
            ?: detailSeconds?.takeIf { it.isNotEmpty() }?.sum()?.takeIf { it <= WEEK_CAP_SECONDS }
            ?: summary ?: (entrySeconds.takeIf { it.isNotEmpty() }?.sum()
            ?: positionalSeconds?.takeIf { it.isNotEmpty() }?.sum())
            ?.takeIf { it <= WEEK_CAP_SECONDS }
        val todaySeconds = exactToday
            ?: dedicatedTodaySeconds(root)
            ?: entries.firstOrNull { entryDate(it, today) == today }
                ?.let { findDuration(it, DURATION_HINTS, DAY_CAP_SECONDS, defaultMinutes = true) }
            ?: positional?.let { days ->
                // 周日为第一天：Calendar.DAY_OF_WEEK 取值 1(周日)..7(周六)，减 1 即下标。
                val index = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1
                days.getOrNull(index)?.let {
                    findDuration(it, DURATION_HINTS, DAY_CAP_SECONDS, defaultMinutes = true)
                }
            }
        return week to todaySeconds
    }

    /** 响应若有专门的今日字段/子对象（键名含 today），优先于每日明细。 */
    private fun dedicatedTodaySeconds(root: JSONObject): Long? {
        for (obj in summaryObjects(root)) {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!normalizeKey(key).contains("today")) continue
                when (val value = obj.opt(key)) {
                    // 裸数字必须同时带时长类键名，避免把「今日歌曲数」之类的计数误当秒数。
                    is Number -> if (DURATION_HINTS.any { normalizeKey(key).contains(it) }) {
                        toSeconds(key, value.toDouble(), DAY_CAP_SECONDS, defaultMinutes = true)?.let { return it }
                    }
                    is JSONObject -> findDuration(value, DURATION_HINTS, DAY_CAP_SECONDS, defaultMinutes = true)
                        ?.let { return it }
                }
            }
        }
        return null
    }

    /**
     * 汇总字段的搜索范围：root、root.data 以及它们下一层的对象值（不进入数组元素，
     * 避免把某一天的时长当成汇总）。
     */
    private fun summaryObjects(root: JSONObject): List<JSONObject> {
        val out = mutableListOf(root)
        val data = root.optJSONObject("data")
        if (data != null) out += data
        for (obj in out.toList()) {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val value = obj.opt(keys.next())
                if (value is JSONObject && value !== root && value !== data) out += value
            }
        }
        return out
    }

    /** 每日明细：数组元素里带可解析日期的对象才算，避免误收歌曲榜之类的数组。 */
    private fun dailyEntries(root: JSONObject, today: LocalDate): List<JSONObject> {
        val entries = mutableListOf<JSONObject>()
        fun visit(obj: JSONObject, depth: Int) {
            if (depth > 3) return
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                when (val value = obj.opt(key)) {
                    is JSONArray -> {
                        if (ARRAY_KEY_HINTS.any { normalizeKey(key).contains(it) }) {
                            for (index in 0 until value.length()) {
                                val item = value.optJSONObject(index) ?: continue
                                if (entryDate(item, today) != null) entries += item
                            }
                        }
                    }
                    is JSONObject -> visit(value, depth + 1)
                }
            }
        }
        visit(root, 0)
        return entries
    }

    /** 第一条恰好 7 个对象元素的候选数组（按周日开头排列的一周明细），找不到返回空。 */
    private fun weekArrayEntries(root: JSONObject): List<JSONObject> {
        var found: List<JSONObject>? = null
        fun visit(obj: JSONObject, depth: Int) {
            if (found != null || depth > 3) return
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                when (val value = obj.opt(key)) {
                    is JSONArray -> {
                        if (value.length() == 7 &&
                            ARRAY_KEY_HINTS.any { normalizeKey(key).contains(it) }
                        ) {
                            val items = (0 until value.length()).mapNotNull { value.optJSONObject(it) }
                            if (items.size == 7) {
                                found = items
                                return
                            }
                        }
                    }
                    is JSONObject -> visit(value, depth + 1)
                }
                if (found != null) return
            }
        }
        visit(root, 0)
        return found.orEmpty()
    }

    private fun findDuration(
        obj: JSONObject,
        hints: List<String>,
        capSeconds: Long,
        defaultMinutes: Boolean = false,
    ): Long? {
        for (hint in hints) {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!normalizeKey(key).contains(hint)) continue
                val number = numericValue(obj, key) ?: continue
                toSeconds(key, number, capSeconds, defaultMinutes)?.let { return it }
            }
        }
        return null
    }

    private fun entryDate(entry: JSONObject, today: LocalDate): LocalDate? {
        for (hint in DATE_HINTS) {
            val keys = entry.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!normalizeKey(key).contains(hint)) continue
                parseDateValue(entry.opt(key), today)?.let { return it }
            }
        }
        return null
    }

    private fun parseDateValue(value: Any?, today: LocalDate): LocalDate? = when (value) {
        is Number -> {
            val raw = value.toLong()
            when {
                raw > 100_000_000_000L -> epochDate(raw) // 毫秒时间戳
                raw > 1_000_000_000L -> epochDate(raw * 1000) // 秒时间戳
                raw in 20_000_000L..20_991_231L -> parseCompactDate(raw.toString()) // yyyyMMdd
                // 纯日号：数值恰好等于今天的日期数时视为今天（如明细只给 day=10）。
                raw in 1L..31L && raw.toInt() == today.dayOfMonth -> today
                else -> null
            }
        }
        is String -> {
            val text = value.trim()
            if (text.isEmpty()) {
                null
            } else {
                runCatching { LocalDate.parse(text.take(10), DateTimeFormatter.ISO_LOCAL_DATE) }.getOrNull()
                    ?: monthDayDate(text, today) // MM-dd / M.d / yyyy/MM/dd 的月日部分 / 12月10日
                    ?: text.filter(Char::isDigit).let { digits ->
                        when (digits.length) {
                            8 -> parseCompactDate(digits)
                            10 -> digits.toLongOrNull()?.let { epochDate(it * 1000) }
                            13 -> digits.toLongOrNull()?.let(::epochDate)
                            // 纯日号字符串（如 "10"）等于今天日期数时视为今天。
                            in 1..2 -> digits.toIntOrNull()
                                ?.takeIf { it == today.dayOfMonth }?.let { today }
                            else -> null
                        }
                    }
            }
        }
        else -> null
    }

    /**
     * 只有月日的日期写法（MM-dd、M.d、yyyy/MM/dd、12月10日 等）：年份取今年，
     * 若落在今天前后一周窗口之外则按跨年周调整到相邻年份。
     */
    private fun monthDayDate(text: String, today: LocalDate): LocalDate? {
        val match = MONTH_DAY_REGEX.find(text) ?: CHINESE_MONTH_DAY_REGEX.find(text) ?: return null
        val month = match.groupValues[1].toIntOrNull() ?: return null
        val day = match.groupValues[2].toIntOrNull() ?: return null
        val candidate = runCatching { LocalDate.of(today.year, month, day) }.getOrNull() ?: return null
        return when {
            candidate.isAfter(today.plusDays(3)) -> candidate.minusYears(1)
            candidate.isBefore(today.minusDays(10)) -> candidate.plusYears(1)
            else -> candidate
        }
    }

    private val MONTH_DAY_REGEX = Regex("""^(\d{1,2})[-/.](\d{1,2})$""")
    private val CHINESE_MONTH_DAY_REGEX = Regex("""^(\d{1,2})月(\d{1,2})日?$""")

    private fun parseCompactDate(digits: String): LocalDate? = runCatching {
        LocalDate.parse(digits, DateTimeFormatter.BASIC_ISO_DATE)
    }.getOrNull()

    private fun epochDate(epochMs: Long): LocalDate? = runCatching {
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate()
    }.getOrNull()

    private fun numericValue(obj: JSONObject, key: String): Double? = when (val value = obj.opt(key)) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    /**
     * 单位归一化为秒；结果超出上限视为误读（多半是时间戳之类），返回 null 继续找。
     * 键名带明确单位提示（ms/minute/hour/second）时永远按提示换算；
     * 没有提示时按 [defaultMinutes] 决定默认单位：realtime/report 传 true（分钟，
     * 已真机校准），total 接口传 false（秒，含毫秒量级兜底）。
     */
    private fun toSeconds(key: String, raw: Double, capSeconds: Long, defaultMinutes: Boolean = false): Long? {
        if (!raw.isFinite() || raw < 0) return null
        val normalized = normalizeKey(key)
        val seconds = when {
            "millisecond" in normalized || normalized.endsWith("ms") -> raw / 1000
            "minute" in normalized -> raw * 60
            "hour" in normalized -> raw * 3600
            "second" in normalized || "sec" in normalized -> raw
            defaultMinutes -> raw * 60
            raw >= 86_400_000.0 -> raw / 1000 // 无单位提示但量级只可能是毫秒
            else -> raw
        }
        return seconds.roundToLong().takeIf { it in 0..capSeconds }
    }

    private fun normalizeKey(key: String): String = key.lowercase().filter { it.isLetterOrDigit() }
}
