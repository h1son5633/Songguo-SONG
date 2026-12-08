package com.songguomusic.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import com.songguomusic.app.player.listening.ListeningAccountScope
import com.songguomusic.app.player.listening.ListeningEndReason
import com.songguomusic.app.player.listening.ListeningWrite
import com.songguomusic.app.player.listening.ListeningWriteKind
import com.songguomusic.app.player.listening.TrackIdentity
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** play 日志的有效播放门槛：时长一半与 30 秒取小（与 MusicOne / X-Music 的门槛一致）。 */
internal fun ncblPlayThresholdMs(durationMs: Long): Long =
    if (durationMs > 0) minOf(durationMs / 2, 30_000L) else 30_000L

/** 同步诊断行：时间 · 日志类型 · 累计播放秒数 · 结果。不含任何凭据信息。 */
internal fun ncblDiagText(time: String, action: String, playedSeconds: Long, result: String): String =
    "$time · $action · 累计 $playedSeconds 秒 · $result"

/**
 * 网易云听歌时长同步（NCBL）：移植自 MusicOne 的 NeteaseListenReporter，协议见 [NeteasePlaybackLog]。
 *
 * 挂载点是松果本地监听账本的存储边界：PlayerController 的 PlaybackListeningStore.commit
 * 把每份累计快照同时喂给本地 Room 和这里。这里只认 NETEASE 在线曲目 + 已登录账号
 * （快照的 accountScope 为 Online 且与当前会话账号一致）；本地/其他音源/游客/试听
 * 一律零网络流量。本地账本的写入路径完全不变，本类只读快照。
 *
 * 语义与 MusicOne 对齐：
 * - 一首歌开始播放时发一条 _plv 开始日志（NCBL START），让它进官方最近播放；
 * - 会话结束（播完、切歌、停止）时结算：听够门槛（时长一半与 30 秒取小）才发 _pld
 *   完成日志，秒数是账本确认的真实累计收听时长（confirmedListenedMs，seek 不虚增）；
 * - 先占位再上报，失败不重试、不影响播放；上报后按 3/12/30/75/135 秒节奏查官方
 *   最近播放对账，命中才把诊断改写为「已确认入账」。
 * - 开关：设置「聆听与藏馆」里的『同步聆听时长到网易云』，默认开（与 MusicOne
 *   一致），由 PlayerController 从 SettingsRepository 同步到 [syncEnabled]；关闭时
 *   零 NCBL 流量，在途会话直接作废。诊断行写在独立的 SharedPreferences 里备查，不进日志。
 */
class NeteaseListenSyncReporter(
    context: Context,
    private val sessionProvider: suspend () -> NeteaseSession?,
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)

    /**
     * 设置开关（默认开）：由 PlayerController 订阅 SettingsRepository 后写入。
     * 关闭后 [onSnapshot] 直接丢弃快照并作废在途会话，后续 END 快照也不会再结算上报；
     * 已发出的协程在真正上传前会再查一次本标记。
     */
    @Volatile
    var syncEnabled: Boolean = true

    /** 与 MusicOne 的 fallback 一致：进程内稳定的随机设备 id，不落盘、不与账号绑定。 */
    private val deviceId: String by lazy { UUID.randomUUID().toString() }

    private data class Session(
        val eventId: String,
        val trackId: Long,
        val userId: String,
        /** 首份快照可能还不知道时长，后续快照可补（见 handle）。 */
        var durationMs: Long,
        val startedAtEpochMs: Long,
        var playedMs: Long = 0,
        /** 已占位：start 日志已发或正在发；仅「未登录被挡下」时撤掉以便后续补发。 */
        var startAttempted: Boolean = false,
        var playLogged: Boolean = false,
    )

    private var active: Session? = null
    private val finishedEventIds = java.util.ArrayDeque<String>()

    /**
     * 由存储边界在每次 commit 时同步调用（调用方是记录器的串行 worker，簿记在这里
     * 同步完成，只有网络请求才切到协程）。任何异常都吞掉，绝不影响本地记账。
     */
    fun onSnapshot(write: ListeningWrite) {
        try {
            handle(write)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 上报不能影响播放与本地账本。
        }
    }

    private fun handle(write: ListeningWrite) {
        if (!syncEnabled) {
            // 关闭期间不建会话；在途会话一并作废，开关重开后从新会话重新计数。
            active = null
            return
        }
        val snapshot = write.snapshot
        val identity = snapshot.context.trackIdentity as? TrackIdentity.Online ?: return
        if (identity.source != NETEASE_SOURCE) return
        val account = snapshot.context.accountScope as? ListeningAccountScope.Online ?: return
        val trackId = identity.id.toLongOrNull()?.takeIf { it > 0 } ?: return
        if (snapshot.hasTrialPlayback) return

        var session = active
        if (session != null && session.eventId != snapshot.eventId) {
            // 上一首没等到 END 就切过来了：先按它已累计的时长结算，不能让记录随会话对象被丢掉。
            finalizePlay(session)
            active = null
            session = null
        }
        if (session == null) {
            if (snapshot.eventId in finishedEventIds) return
            session = Session(
                eventId = snapshot.eventId,
                trackId = trackId,
                userId = account.userId,
                durationMs = snapshot.durationForRuleMs ?: 0,
                startedAtEpochMs = snapshot.startedAt.epochMs,
                // END 先于任何 CHECKPOINT 到达时没有开播时机，跳过 start 日志。
                startAttempted = write.kind == ListeningWriteKind.END,
            )
            active = session
        }
        if (session.trackId != trackId || session.userId != account.userId) {
            // 同一事件内曲目/账号变了：旧会话无法再用正确账号上报，直接丢弃不开新会话。
            active = null
            return
        }
        if (snapshot.confirmedListenedMs > session.playedMs) {
            session.playedMs = snapshot.confirmedListenedMs
        }
        if (session.durationMs <= 0) {
            snapshot.durationForRuleMs?.takeIf { it > 0 }?.let { session.durationMs = it }
        }
        maybeStartLog(session)
        if (write.kind == ListeningWriteKind.END) {
            val completed = snapshot.endReason == ListeningEndReason.FINISHED ||
                (session.durationMs > 0 && session.playedMs >= session.durationMs - COMPLETED_SLACK_MS)
            finalizePlay(session, completed)
            active = null
            finishedEventIds.addLast(session.eventId)
            while (finishedEventIds.size > MAX_FINISHED_IDS) finishedEventIds.removeFirst()
        }
    }

    private fun recordDiag(key: String, action: String, playedSeconds: Long, result: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        prefs.edit().putString(key, ncblDiagText(time, action, playedSeconds, result)).apply()
    }

    /** 开播同步最近播放：一会话一次。未登录不占位，账号随后就绪时由后续快照补发。 */
    private fun maybeStartLog(session: Session) {
        if (session.startAttempted) return
        // 同步占位（本方法在记录器串行线程上调用）：防止后续快照在协程完成前重复触发。
        session.startAttempted = true
        val seconds = session.playedMs / 1000
        scope.launch {
            val account = sessionProvider()
            if (account == null || account.profile.userId.toString() != session.userId) {
                // 未登录/账号未就绪：撤掉占位，等下一份快照再试（与 MusicOne 的补发语义一致）。
                session.startAttempted = false
                recordDiag(KEY_STATUS_RECENT, "startplay", seconds, "已跳过：未登录")
                return@launch
            }
            if (!syncEnabled) return@launch
            try {
                val received = withContext(Dispatchers.IO) {
                    uploadPlaybackLogNcbl(account.cookie, session.ncblSong(),
                        NeteasePlaybackLog.Event.START, 0, completed = false)
                }
                recordDiag(KEY_STATUS_RECENT, "startplay", seconds,
                    if (received) "已上报（NCBL 接收确认）" else "已上报，服务器未确认接收")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordDiag(KEY_STATUS_RECENT, "startplay", seconds,
                    "请求失败：${error.message.orEmpty().take(60)}")
            }
        }
    }

    /**
     * 会话结算时同步听歌排行：一会话一次，只在结束/切歌时调用，秒数为整段真实累计时长。
     * 未达门槛、未登录都写一行跳过诊断，不再静默消失。
     */
    private fun finalizePlay(session: Session, completed: Boolean = false) {
        if (session.playLogged) return
        val seconds = session.playedMs / 1000
        if (session.playedMs < ncblPlayThresholdMs(session.durationMs)) {
            recordDiag(KEY_STATUS_RECORD, "play", seconds, "已跳过：未达有效播放门槛")
            return
        }
        // 先占位再上报：上报失败也不重复打卡，避免异常节奏触发风控。
        session.playLogged = true
        val startedAtMs = session.startedAtEpochMs
        scope.launch {
            val account = sessionProvider()
            if (account == null || account.profile.userId.toString() != session.userId) {
                recordDiag(KEY_STATUS_RECORD, "play", seconds, "已跳过：未登录")
                return@launch
            }
            if (!syncEnabled) return@launch
            try {
                val received = withContext(Dispatchers.IO) {
                    uploadPlaybackLogNcbl(account.cookie, session.ncblSong(),
                        NeteasePlaybackLog.Event.FINISH, seconds.toInt(), completed)
                }
                // 接收确认 ≠ 入账：先写「待对账确认」，随后查官方最近播放对账再定性。
                recordDiag(KEY_STATUS_RECORD, "play", seconds,
                    if (received) "已上报（NCBL 接收确认），待对账确认" else "已上报，服务器未确认接收，待对账确认")
                scheduleReconciliation(account.cookie, session.trackId, startedAtMs, seconds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordDiag(KEY_STATUS_RECORD, "play", seconds,
                    "请求失败：${error.message.orEmpty().take(60)}")
            }
        }
    }

    /** NCBL 记录的歌曲信息：来源 id 与 fee 从监听快照拿不到，按协议约定填 0，不伪造。 */
    private fun Session.ncblSong() = NeteasePlaybackLog.Song(
        id = trackId,
        sourceId = 0,
        durationSec = (durationMs / 1000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        quality = null,
        fee = 0,
    )

    /**
     * 上报后对账（与 MusicOne / Coda 一致）：延迟多次查官方最近播放，
     * 命中本会话的歌且 playTime 不早于会话开始（留时钟偏差容差）才改写诊断为「已确认入账」；
     * 全部落空只写「已上报，未确认入账」。请求成功不等于入账，未确认前绝不声称已同步。
     */
    private fun scheduleReconciliation(cookie: String, trackId: Long, startedAtMs: Long, seconds: Long) {
        scope.launch {
            for (delayMs in RECONCILE_DELAYS_MS) {
                if (!syncEnabled) return@launch
                delay(delayMs)
                val records = try {
                    withContext(Dispatchers.IO) { recentPlayedSongs(cookie) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                val confirmed = records.any { (id, playTime) ->
                    id == trackId && playTime >= startedAtMs - RECONCILE_TOLERANCE_MS
                }
                if (confirmed) {
                    recordDiag(KEY_STATUS_RECORD, "play", seconds, "已确认入账（官方最近播放已出现）")
                    return@launch
                }
            }
            recordDiag(KEY_STATUS_RECORD, "play", seconds, "已上报，未确认入账")
        }
    }

    // ---------------------------------------------------------------------------
    // 传输层：与 MusicOne 的 NeteaseApiClient.uploadPlaybackLogNcbl / postNcblMultipart
    // 等价，HTTP 客户端换成松果的 OkHttp（SongHttpClients.api）。
    // ---------------------------------------------------------------------------

    /**
     * NCBL 播放日志上报：返回 true 当且仅当服务器回执 data.successfiles 包含本次文件名
     * ——HTTP 200 不算接收凭证。只有连接类失败（域名解析/连接/TLS 握手，请求未达服务器）
     * 才换官方备用域名重试一次；收到任何回执（含拒绝）都不重试，避免重复日志。
     */
    private fun uploadPlaybackLogNcbl(
        cookie: String,
        song: NeteasePlaybackLog.Song,
        event: NeteasePlaybackLog.Event,
        seconds: Int,
        completed: Boolean,
    ): Boolean {
        if (cookie.isBlank()) return false
        val upload = NeteasePlaybackLog.buildUpload(
            song, event, seconds, completed, cookie.ncblCookieValues(), deviceId,
        )
        val response = try {
            postNcblMultipart(NCBL_UPLOAD_URL, upload)
        } catch (error: Exception) {
            if (!error.isNcblConnectionFailure()) throw error
            postNcblMultipart(NCBL_UPLOAD_FALLBACK_URL, upload)
        }
        val files = response.optJSONObject("data")?.optJSONArray("successfiles") ?: return false
        return (0 until files.length()).any { files.optString(it) == upload.filename }
    }

    private fun Exception.isNcblConnectionFailure(): Boolean =
        this is java.net.UnknownHostException || this is java.net.ConnectException ||
            this is javax.net.ssl.SSLException

    private fun postNcblMultipart(url: String, upload: NeteasePlaybackLog.Upload): JSONObject {
        // upload.body 已是 MusicOne 逐字节组装好的完整 multipart 体（含其 boundary，
        // 见 upload.contentType），直接原样发送，不再套一层 OkHttp 的 MultipartBody。
        val request = Request.Builder()
            .url(url)
            .header("Referer", "https://music.163.com/di")
            .header("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 Chrome/91.0.4472.164 NeteaseMusicDesktop/3.1.35")
            .header("Accept-Language", "zh-CN,zh;q=0.8")
            .header("Cookie", upload.cookieHeader)
            .post(upload.body.toRequestBody(upload.contentType.toMediaType()))
            .build()
        return client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        }
    }

    // ---------------------------------------------------------------------------
    // 官方最近播放（对账用）：eapi /play-record/song/list。
    // header 与 MusicOne 的 neteaseRequestHeader 一致（PC 档案、对象形式），
    // 加密与松果 NeteaseLyricsProvider 的 eapi 实现同算法（AES/ECB + MD5 摘要）。
    // ---------------------------------------------------------------------------

    /** 返回 (trackId, playTimeMs) 列表；解析防御式，拿不到就空表，对账只会得出「未确认」。 */
    private fun recentPlayedSongs(cookie: String): List<Pair<Long, Long>> {
        if (cookie.isBlank()) return emptyList()
        val path = "/api/play-record/song/list"
        val payload = JSONObject().put("limit", 50).put("header", neteaseRequestHeader(cookie))
        val params = encryptEapi(path, payload.toString())
        val request = Request.Builder()
            .url("https://interface.music.163.com/eapi/play-record/song/list")
            .header("User-Agent", NETEASE_PC_USER_AGENT)
            .header("Cookie", cookie)
            .post(FormBody.Builder().add("params", params).build())
            .build()
        val raw = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("最近播放读取失败（${response.code}）")
            response.body?.string().orEmpty()
        }
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val list = root.optJSONArray("list") ?: root.optJSONObject("data")?.optJSONArray("list")
            ?: return emptyList()
        return buildList {
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val data = item.optJSONObject("data") ?: item
                val id = data.optLong("id").takeIf { it > 0 } ?: continue
                val playTime = item.optLong("playTime").takeIf { it > 0 } ?: data.optLong("playTime")
                add(id to playTime)
            }
        }
    }

    private fun neteaseRequestHeader(cookie: String): JSONObject {
        val cookies = cookie.ncblCookieValues()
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

    private companion object {
        const val NETEASE_SOURCE = "NETEASE"
        /** NCBL finish 的 completed 兜底判定：播到距结尾 1.5 秒内算播完（playend）。 */
        const val COMPLETED_SLACK_MS = 1_500L
        /** 对账轮询间隔（增量）：累计约 3s / 12s / 30s / 75s / 135s 后各查一次。 */
        val RECONCILE_DELAYS_MS = longArrayOf(3_000L, 9_000L, 18_000L, 45_000L, 60_000L)
        const val RECONCILE_TOLERANCE_MS = 120_000L
        const val MAX_FINISHED_IDS = 32
        const val SYNC_PREFS = "songguo_ncbl_sync"
        const val KEY_STATUS_RECENT = "sync_status_recent"
        const val KEY_STATUS_RECORD = "sync_status_record"
        const val EAPI_KEY = "e82ckenh8dichen8"
        const val NETEASE_PC_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36 NeteaseMusicDesktop/3.0.18.203152"
        const val NCBL_UPLOAD_URL =
            "https://clientlog3.music.163.com/api/clientlog/encrypt/upload?multiupload=true"
        const val NCBL_UPLOAD_FALLBACK_URL =
            "https://music.163.com/api/clientlog/encrypt/upload?multiupload=true"
    }
}

private fun String.ncblCookieValues(): Map<String, String> = split(';').mapNotNull { part ->
    val pair = part.trim().split('=', limit = 2)
    pair.takeIf { it.size == 2 && it[0].isNotBlank() }?.let { it[0].trim() to it[1].trim() }
}.toMap()
