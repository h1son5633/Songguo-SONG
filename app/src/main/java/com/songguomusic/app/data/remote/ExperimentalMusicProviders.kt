package com.songguomusic.app.data.remote

import com.songguomusic.app.data.remote.catalog.QqCatalogProvider
import com.songguomusic.app.data.remote.catalog.parseQqCatalogSong
import com.songguomusic.app.data.remote.catalog.qqFileMid
import com.songguomusic.app.data.remote.catalog.qqTrackMid
import com.songguomusic.app.data.remote.catalog.parseKugouCatalogReferences

import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.model.PlaybackQuality
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.data.model.nominalBitrate
import com.songguomusic.app.data.model.playbackQualityFallbackChain
import com.songguomusic.app.data.model.withPlaybackQuality
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal data class QqPlaybackCandidate(
    val quality: PlaybackQuality,
    val prefix: String,
    val extension: String,
) {
    fun filename(mediaMid: String): String = "$prefix$mediaMid.$extension"
}

internal fun qqPlaybackCandidates(requested: PlaybackQuality): List<QqPlaybackCandidate> {
    val allowed = playbackQualityFallbackChain(MusicSource.QQ, requested).toSet()
    return listOf(
        QqPlaybackCandidate(PlaybackQuality.JYMASTER, "AI00", "flac"),
        QqPlaybackCandidate(PlaybackQuality.LOSSLESS, "F000", "flac"),
        QqPlaybackCandidate(PlaybackQuality.HIGH, "M800", "mp3"),
        QqPlaybackCandidate(PlaybackQuality.STANDARD, "M500", "mp3"),
        // AAC remains a proven decoder-compatible fallback for the standard tier. It is not
        // represented as QQ's NAC/TL01 option, which stays disabled until a decoder exists.
        QqPlaybackCandidate(PlaybackQuality.STANDARD, "C400", "m4a"),
    ).filter { it.quality in allowed }
}

internal fun qqPlaybackCandidateForResponse(
    candidates: List<QqPlaybackCandidate>,
    responseIndex: Int,
    filename: String?,
): QqPlaybackCandidate? {
    val responseName = filename.orEmpty().substringAfterLast('/').uppercase()
    return candidates.firstOrNull { responseName.startsWith(it.prefix) }
        ?: candidates.getOrNull(responseIndex)
}

internal data class KugouHashCandidate(
    val hash: String,
    val quality: PlaybackQuality,
    val apiQuality: String,
    val privilegedQuality: String,
)

private val KUGOU_VIPER_QUALITIES = setOf(
    PlaybackQuality.JYMASTER,
    PlaybackQuality.VIVID,
    PlaybackQuality.SKY,
)

internal fun kugouPlaybackCandidates(
    song: Song,
    fallback: String,
    requested: PlaybackQuality,
): List<KugouHashCandidate> {
    fun exactHash(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        song.platformData[key]?.trim()?.lowercase()?.takeIf { it.length == 32 }
    }
    val higherHashes = listOf(
        exactHash("res_hash", "ResFileHash", "hash_high", "hash_hires"),
        exactHash("sq_hash", "SQFileHash", "hash_flac", "sqhash"),
        exactHash("hq_hash", "HQFileHash", "hash_320", "320hash"),
    ).mapNotNull { it?.trim()?.lowercase()?.takeIf { value -> value.length == 32 } }.toSet()
    val legacyFallback = fallback.trim().lowercase().takeIf {
        it.length == 32 && it !in higherHashes
    }
    val viperHash = exactHash("res_hash", "ResFileHash", "hash_high", "hash_hires")
        ?: exactHash("sq_hash", "SQFileHash", "hash_flac", "sqhash")
        ?: exactHash("hq_hash", "HQFileHash", "hash_320", "320hash")
        ?: exactHash("file_hash", "FileHash", "hash_128", "hash")
        ?: legacyFallback
    val fields = mapOf(
        // The v5/v6 endpoints derive Viper renditions from the strongest available source hash;
        // the `quality` parameter selects the actual effect tier.
        PlaybackQuality.JYMASTER to listOf(
            Triple(viperHash, "viper_tape", "viper_tape"),
        ),
        PlaybackQuality.VIVID to listOf(
            Triple(viperHash, "viper_clear", "viper_clear"),
        ),
        PlaybackQuality.SKY to listOf(
            Triple(viperHash, "viper_atmos", "viper_atmos"),
        ),
        PlaybackQuality.HI_RES to listOf(
            // Current tracker profiles use `high`; older H5 profiles accept `hires`. Probe both
            // with the same exact ResFileHash before moving down to the SQ resource.
            Triple(exactHash("res_hash", "ResFileHash", "hash_high", "hash_hires"), "high", "high"),
            Triple(exactHash("res_hash", "ResFileHash", "hash_high", "hash_hires"), "hires", "hires"),
        ),
        PlaybackQuality.LOSSLESS to listOf(
            Triple(exactHash("sq_hash", "SQFileHash", "hash_flac", "sqhash"), "flac", "flac"),
        ),
        PlaybackQuality.HIGH to listOf(
            Triple(exactHash("hq_hash", "HQFileHash", "hash_320", "320hash"), "320", "320"),
        ),
        PlaybackQuality.STANDARD to listOf(
            Triple(
                exactHash("file_hash", "FileHash", "hash_128", "hash") ?: legacyFallback,
                "128",
                "128",
            ),
        ),
    )
    // The same media hash can legitimately be requested with a lower compatibility quality. Only
    // de-duplicate identical requests; de-duplicating by hash alone used to remove the 128 fallback
    // whenever a playlist exposed the same hash for HQ and standard, leaving no playable candidate.
    val seen = mutableSetOf<Triple<String, String, String>>()
    return playbackQualityFallbackChain(MusicSource.KUGOU, requested).flatMap { quality ->
        fields[quality].orEmpty().mapNotNull { (rawHash, apiQuality, privilegedQuality) ->
            val normalizedHash = rawHash?.trim()?.lowercase().orEmpty()
            val requestKey = Triple(normalizedHash, apiQuality, privilegedQuality)
            normalizedHash.takeIf { it.length == 32 && seen.add(requestKey) }?.let {
                KugouHashCandidate(it, quality, apiQuality, privilegedQuality)
            }
        }
    }
}

/**
 * QQ / 酷狗的实验性网页端适配器。
 *
 * 只使用平台匿名网页端实际返回的搜索数据和可播放 URL。空 URL、付费、会员、
 * 地域或版权受限内容一律作为不可播放处理，不尝试绕过。
 */
@Singleton
class ExperimentalMusicProviders @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val accounts: PlatformAccountRepository,
    private val qqCatalog: QqCatalogProvider,
) {
    suspend fun search(source: MusicSource, query: String, limit: Int, offset: Int = 0): List<Song> =
        when (source) {
            MusicSource.QQ -> searchQq(query, limit, offset)
            MusicSource.KUGOU -> searchKugou(query, limit, offset)
            MusicSource.QISHUI -> searchQishui(query, limit, offset)
            else -> emptyList()
        }

    suspend fun resolve(
        song: Song,
        requestedQuality: PlaybackQuality,
        playbackCookie: String? = null,
    ): RemoteMusicRepository.PlaybackResolution = when (song.source) {
        MusicSource.QQ -> resolveQq(song, requestedQuality)
        MusicSource.KUGOU -> resolveKugou(
            song.copy(title = stripAudioFileExtension(song.title)),
            requestedQuality,
            playbackCookie,
        )
        MusicSource.QISHUI -> RemoteMusicRepository.PlaybackResolution(
            null,
            "汽水音乐未返回可交给本播放器的明文播放地址；可登录后同步红心与歌单",
        )
        else -> RemoteMusicRepository.PlaybackResolution(song)
    }

    private suspend fun searchQq(query: String, limit: Int, offset: Int): List<Song> = withContext(Dispatchers.IO) {
        val cookie = accounts.cookieOrNull(MusicSource.QQ)
        val uin = qqUin(cookie)
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", "19")
                put("cv", "1859")
                put("uin", uin)
            })
            put("req", buildJsonObject {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicDesktop")
                put("param", buildJsonObject {
                    put("query", query)
                    put("num_per_page", limit)
                    put("page_num", offset / limit.coerceAtLeast(1) + 1)
                    put("search_type", 0)
                })
            })
        }
        val root = postJson(QQ_API, payload, cookie)
        val songs = root.obj("req")?.obj("data")?.obj("body")?.obj("song")?.array("list")
            ?: JsonArray(emptyList())
        // Preserve the provider's order; playback authorization is checked when a track is selected.
        songs.mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogSong) }
    }

    private suspend fun resolveQq(
        song: Song,
        requestedQuality: PlaybackQuality,
    ): RemoteMusicRepository.PlaybackResolution =
        withContext(Dispatchers.IO) {
            val track = try {
                qqCatalog.playbackMetadata(song)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A metadata outage must not prevent an already identified file from playing.
                if (song.qqFileMid == null || song.qqTrackMid == null) {
                    return@withContext RemoteMusicRepository.PlaybackResolution(null, "QQ 音乐歌曲资料暂时无法读取，请重试")
                }
                song
            }
            val songMid = track.qqTrackMid
                ?: return@withContext RemoteMusicRepository.PlaybackResolution(null, "QQ 音乐缺少歌曲标识")
            val mediaMid = track.qqFileMid
                ?: return@withContext RemoteMusicRepository.PlaybackResolution(null, "QQ 音乐未提供这首歌的音频文件信息")
            val songType = track.platformData["songtype"]?.toIntOrNull() ?: 0
            val cookie = accounts.cookieOrNull(MusicSource.QQ)
            val uin = qqUin(cookie)
            val cookieValues = cookieMap(cookie.orEmpty())
            val musicKey = listOf(
                "qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey",
                "psrf_qqaccess_token", "psrf_qqrefresh_token", "wxrefresh_token", "wxskey",
            ).firstNotNullOfOrNull { key -> cookieValues[key]?.takeIf(String::isNotBlank) }.orEmpty()
            val guid = (SecureRandom().nextLong().ushr(1) % 9_000_000_000L + 1_000_000_000L).toString()
            val candidates = qqPlaybackCandidates(requestedQuality)
            val filenames = candidates.map { it.filename(mediaMid) }
            val payload = buildJsonObject {
                put("comm", buildJsonObject {
                    put("cv", 0); put("ct", if (musicKey.isBlank()) 24 else 19); put("format", "json")
                    put("inCharset", "utf-8"); put("outCharset", "utf-8")
                    put("notice", 0); put("platform", "yqq.json"); put("needNewCode", 1); put("uin", uin)
                    if (musicKey.isNotBlank()) put("authst", musicKey)
                })
                put("req_0", buildJsonObject {
                    put("module", "vkey.GetVkeyServer")
                    put("method", "CgiGetVkey")
                    put("param", buildJsonObject {
                        put("guid", guid)
                        // filename 使用 file.media_mid，官方 vkey 的 songmid 仍必须是歌曲 MID。
                        put("songmid", buildJsonArray { filenames.forEach { add(kotlinx.serialization.json.JsonPrimitive(songMid)) } })
                        put("songtype", buildJsonArray { filenames.forEach { add(kotlinx.serialization.json.JsonPrimitive(songType)) } })
                        put("filename", buildJsonArray { filenames.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                        put("uin", uin)
                        put("loginflag", 1)
                        put("platform", "20")
                    })
                })
            }
            runCatching {
                val response = postJson(QQ_API, payload, cookie, coroutineContext[Job])
                val result = response.obj("req_0")
                val data = result?.obj("data")
                val responseInfos = data?.array("midurlinfo")
                if (response.long("code") != 0L || result?.long("code") != 0L || responseInfos == null) {
                    return@runCatching RemoteMusicRepository.PlaybackResolution(null, "QQ 音乐播放地址获取失败，请稍后重试")
                }
                val responseKeepsCandidatePositions = responseInfos.size == candidates.size
                val playable = responseInfos
                    .mapIndexedNotNull { index, raw ->
                        val item = raw as? JsonObject ?: return@mapIndexedNotNull null
                        val purl = item.string("purl").orEmpty().takeIf(String::isNotBlank)
                            ?: return@mapIndexedNotNull null
                        val responseFilename = item.string("filename")
                        val candidate = (if (!responseFilename.isNullOrBlank()) {
                            qqPlaybackCandidateForResponse(candidates, -1, responseFilename)
                        } else if (responseKeepsCandidatePositions) {
                            candidates.getOrNull(index)
                        } else {
                            // 压缩响应且未回传 filename 时无法证明真实档位，保守标成兼容档，
                            // 不把用户请求的 Hi-Res 冒充成实际 Hi-Res。
                            candidates.lastOrNull { it.quality == PlaybackQuality.STANDARD }
                        }) ?: return@mapIndexedNotNull null
                        candidate to purl
                    }
                    .firstOrNull()
                val sip = data.array("sip")?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
                Log.i(
                    "SongguoMusicPlayback",
                    "QQ vkey response cookie=${cookie != null} uin=${uin != "0"} key=${musicKey.isNotBlank()} entries=${responseInfos.size} actual=${playable?.first?.quality}",
                )
                if (playable == null) {
                    RemoteMusicRepository.PlaybackResolution(
                        null,
                        if (cookie == null) "请先登录 QQ 音乐后播放" else "QQ 音乐暂未向当前账号提供这首歌的播放地址",
                    )
                } else {
                    val base = sip.takeIf(String::isNotBlank) ?: "https://ws.stream.qqmusic.qq.com/"
                    val streamUrl = playable.second.takeIf {
                        it.startsWith("http://") || it.startsWith("https://")
                    } ?: (base + playable.second)
                    RemoteMusicRepository.PlaybackResolution(
                        track.copy(remoteStreamUrl = https(streamUrl)).withPlaybackQuality(
                            requested = requestedQuality,
                            resolved = playable.first.quality,
                        ),
                    )
                }
            }.getOrElse {
                if (it is CancellationException) throw it
                coroutineContext.ensureActive()
                Log.w("SongguoMusicPlayback", "QQ vkey request failed: ${it.javaClass.simpleName}")
                RemoteMusicRepository.PlaybackResolution(null, "QQ 音乐播放地址获取失败，请稍后重试")
            }
        }

    private suspend fun searchKugou(query: String, limit: Int, offset: Int): List<Song> = withContext(Dispatchers.IO) {
        val page = offset / limit.coerceAtLeast(1) + 1
        val cookie = accounts.cookieOrNull(MusicSource.KUGOU)
        val auth = cookieMap(cookie.orEmpty())
        val userId = auth["userid"] ?: auth["UserId"] ?: "-1"
        val token = auth["token"] ?: auth["Token"].orEmpty()
        val mid = auth["kg_mid"] ?: auth["KUGOU_API_MID"] ?: auth["mid"].orEmpty()
        val url = "https://songsearch.kugou.com/song_search_v2".toHttpUrl().newBuilder().apply {
            addQueryParameter("keyword", query)
            addQueryParameter("page", page.toString())
            addQueryParameter("pagesize", limit.toString())
            addQueryParameter("userid", userId)
            addQueryParameter("clientver", "2000")
            addQueryParameter("platform", "WebFilter")
            addQueryParameter("tag", "em")
            addQueryParameter("filter", "2")
            addQueryParameter("iscorrection", "1")
            addQueryParameter("privilege_filter", "0")
            addQueryParameter("filter_ver", "2")
            addQueryParameter("appid", KUGOU_WEB_APPID)
            addQueryParameter("token", token)
            addQueryParameter("mid", mid)
        }.build().toString()
        val root = getJson(
            url,
            referer = "https://www.kugou.com/",
            cookie = cookie?.let(::kugouRequestCookie),
        )
        root.obj("data")?.array("lists").orEmpty().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val catalog = parseKugouCatalogReferences(item)
            val audioInfo = item.obj("audio_info")
            fun resource(vararg keys: String): String? = first(item, *keys)
                ?: audioInfo?.let { first(it, *keys) }
            val privilege = item.string("Privilege") ?: item.string("privilege")
            val hash = resource("FileHash", "filehash", "file_hash", "hash_128", "Hash_128", "hash", "Hash")
                ?: return@mapNotNull null
            val albumId = item.string("AlbumID").orEmpty()
            Song(
                id = item.long("MixSongID") ?: item.long("ID") ?: stableLong("KUGOU:$hash"),
                title = stripAudioFileExtension(cleanKugouText(item.string("SongName").orEmpty())),
                artist = cleanKugouText(item.string("SingerName").orEmpty()),
                album = cleanKugouText(item.string("AlbumName").orEmpty()),
                albumId = albumId.toLongOrNull() ?: stableLong("KUGOU_ALBUM:$albumId"),
                durationMs = (item.long("Duration") ?: 0L) * 1_000L,
                path = null,
                dateAddedSec = 0,
                track = 0,
                source = MusicSource.KUGOU,
                remoteId = hash,
                catalogArtists = catalog.artists,
                catalogAlbum = catalog.album,
                remoteArtworkUrl = item.string("Image")?.replace("{size}", "500")?.let(::https),
                platformData = buildMap {
                    put("album_id", albumId)
                    put("hash", hash)
                    put("file_hash", hash)
                    first(item, "MixSongID", "mixsongid", "EMixSongID", "AlbumAudioID", "album_audio_id", "Audioid")
                        ?.let { put("album_audio_id", it) }
                    resource("SQFileHash", "sqfilehash", "sq_hash", "hash_flac", "sqhash", "SQHash", "Hash_flac")
                        ?.takeIf(String::isNotBlank)?.let { put("sq_hash", it) }
                    resource("HQFileHash", "hqfilehash", "hq_hash", "hash_320", "320hash", "HQHash", "Hash_320")
                        ?.takeIf(String::isNotBlank)?.let { put("hq_hash", it) }
                    resource("ResFileHash", "resfilehash", "res_hash", "hash_high", "hash_hires", "Hash_high")
                        ?.takeIf(String::isNotBlank)?.let { put("res_hash", it) }
                    item.obj("trans_param")?.string("ogg_320_hash")?.takeIf(String::isNotBlank)?.let { put("ogg_320_hash", it) }
                    item.obj("trans_param")?.string("ogg_128_hash")?.takeIf(String::isNotBlank)?.let { put("ogg_128_hash", it) }
                    privilege?.let { put("privilege", it) }
                },
            )
        }
    }

    private suspend fun searchQishui(query: String, limit: Int, offset: Int): List<Song> = withContext(Dispatchers.IO) {
        val url = "https://api-vehicle.volcengine.com/v2/search/type" +
            "?keyword=${encode(query)}&search_type=music&limit=${limit.coerceIn(1, 30)}&real_offset=${offset.coerceAtLeast(0)}&search_source=qishui"
        val root = getJson(url, referer = "https://www.qishui.com/")
        root.obj("data")?.array("list").orEmpty().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item.string("item_id") ?: return@mapNotNull null
            Song(
                id = stableLong("QISHUI:$id"),
                title = item.string("title").orEmpty(),
                artist = item.obj("author_info")?.string("name").orEmpty(),
                album = item.string("collection_name").orEmpty(),
                albumId = stableLong("QISHUI_ALBUM:${item.string("collection_id").orEmpty()}"),
                durationMs = (item.long("duration") ?: 0L) * 1_000L,
                path = null,
                dateAddedSec = 0,
                track = 0,
                source = MusicSource.QISHUI,
                remoteId = id,
                remoteArtworkUrl = item.string("cover_url"),
            )
        }
    }

    private suspend fun resolveKugou(
        song: Song,
        requestedQuality: PlaybackQuality,
        playbackCookie: String? = null,
    ): RemoteMusicRepository.PlaybackResolution =
        withContext(Dispatchers.IO) {
            // Account playlist metadata may be cached for days. Treat its old VIP snapshot only as
            // a final explanation: the current cookie and official URL endpoints remain authoritative.
            val cachedUnplayableReason = song.platformData["unplayable_reason"]
            val resolvedSong = runCatching { accounts.enrichKugouPlaybackSong(song, playbackCookie) }
                .getOrDefault(song)
            coroutineContext.ensureActive()
            val hash = resolvedSong.remoteId
                ?: return@withContext RemoteMusicRepository.PlaybackResolution(null, "酷狗音乐缺少歌曲标识")
            runCatching resolveAttempt@ {
                val cookie = playbackCookie ?: accounts.cookieOrNull(MusicSource.KUGOU)
                val candidates = kugouPlaybackCandidates(resolvedSong, hash, requestedQuality)
                if (cookie != null) {
                    candidates.forEachIndexed { fallbackIndex, candidate ->
                        runCatching {
                            resolveKugouAuthenticated(
                                resolvedSong,
                                candidate,
                                cookie,
                                requestedQuality,
                                fallbackIndex,
                                cancellationJob = coroutineContext[Job],
                            )
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            coroutineContext.ensureActive()
                            Log.w(
                                "SongguoMusicPlayback",
                                "Kugou v5 probe failed quality=${candidate.apiQuality} error=${error.javaClass.simpleName}",
                            )
                        }.getOrNull()?.let {
                            return@resolveAttempt it
                        }
                        runCatching {
                            resolveKugouH5(
                                resolvedSong,
                                candidate,
                                cookie,
                                requestedQuality,
                                fallbackIndex,
                                cancellationJob = coroutineContext[Job],
                            )
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            coroutineContext.ensureActive()
                            Log.w(
                                "SongguoMusicPlayback",
                                "Kugou H5 v5 probe failed quality=${candidate.apiQuality} error=${error.javaClass.simpleName}",
                            )
                        }.getOrNull()?.let {
                            return@resolveAttempt it
                        }
                        runCatching {
                            resolveKugouPrivileged(
                                resolvedSong,
                                candidate,
                                cookie,
                                requestedQuality,
                                fallbackIndex,
                                cancellationJob = coroutineContext[Job],
                            )
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            coroutineContext.ensureActive()
                            Log.w(
                                "SongguoMusicPlayback",
                                "Kugou v6 probe failed quality=${candidate.privilegedQuality} error=${error.javaClass.simpleName}",
                            )
                        }.getOrNull()?.let {
                            return@resolveAttempt it
                        }
                    }
                }
                var reason: String? = null
                for ((fallbackIndex, candidate) in candidates.withIndex()) {
                    // The legacy endpoint ignores Viper's quality parameter. Calling it here can
                    // return a regular file and falsely label it as a Super-VIP rendition.
                    if (candidate.quality in KUGOU_VIPER_QUALITIES) continue
                    val root = runCatching {
                        getJson(
                            "https://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=${encode(candidate.hash)}",
                            referer = "https://www.kugou.com/",
                            cookie = cookie?.let(::kugouRequestCookie),
                            cancellationJob = coroutineContext[Job],
                        )
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        coroutineContext.ensureActive()
                        Log.w(
                            "SongguoMusicPlayback",
                            "Kugou legacy probe failed quality=${candidate.apiQuality} error=${error.javaClass.simpleName}",
                        )
                    }.getOrNull() ?: continue
                    val url = root.string("url").orEmpty()
                    logKugouQuality(
                        root = root,
                        requestedQuality = requestedQuality,
                        candidate = candidate,
                        fallbackIndex = fallbackIndex,
                        endpoint = "legacy",
                        url = url.takeIf(String::isNotBlank),
                    )
                    if (url.isNotBlank()) {
                        val artwork = root.string("album_img")?.replace("{size}", "500")?.let(::https)
                        return@resolveAttempt RemoteMusicRepository.PlaybackResolution(
                            resolvedSong.copy(
                                // Some Kugou legacy media CDNs still return signed HTTP URLs.
                                // Upgrading them to HTTPS breaks hostname verification.
                                remoteStreamUrl = url, remoteArtworkUrl = artwork ?: resolvedSong.remoteArtworkUrl,
                                durationMs = root.long("timeLength")?.times(1_000L)?.takeIf { it > 0 }
                                    ?: resolvedSong.durationMs,
                            ).withPlaybackQuality(
                                requested = requestedQuality,
                                resolved = candidate.quality,
                            )
                        )
                    }
                    reason = root.string("error")?.takeIf(String::isNotBlank) ?: reason
                }
                RemoteMusicRepository.PlaybackResolution(
                    null,
                    reason?.let { "酷狗音乐：$it" }
                        ?: cachedUnplayableReason
                        ?: if (cookie == null) "请先登录酷狗音乐后播放" else "当前酷狗账号没有这首歌的播放权益",
                )
            }.getOrElse {
                if (it is CancellationException) throw it
                coroutineContext.ensureActive()
                Log.w("SongguoMusicPlayback", "Kugou playback request failed: ${it.javaClass.simpleName}: ${it.message}")
                RemoteMusicRepository.PlaybackResolution(null, "酷狗音乐播放地址获取失败，请稍后重试")
            }
        }

    private fun postJson(url: String, payload: JsonObject): JsonObject {
        return postJson(url, payload, null)
    }

    private fun postJson(url: String, payload: JsonObject, cookie: String?, cancellationJob: Job? = null): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Referer", "https://y.qq.com/")
            .apply { cookie?.let { header("Cookie", it) } }
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeJson(request, cancellationJob)
    }

    private fun getJson(url: String, referer: String, cookie: String? = null, cancellationJob: Job? = null): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Referer", referer)
            .apply { cookie?.let { header("Cookie", it) } }
            .get()
            .build()
        return executeJson(request, cancellationJob)
    }

    private fun executeJson(request: Request, cancellationJob: Job? = null): JsonObject {
        val call = client.newCall(request)
        // A child job observes parent cancellation even while synchronous OkHttp execute() is
        // blocked. Completing it in finally also keeps successful callers from waiting on it.
        val relay = cancellationJob?.let { parent ->
            Job(parent).also { child ->
                child.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
            }
        }
        try {
            cancellationJob?.ensureActive()
            return call.execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val body = response.body?.string().orEmpty()
                json.parseToJsonElement(body).jsonObject
            }
        } finally {
            relay?.complete()
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.longOrNull ?: this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

    private fun first(item: JsonObject, vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        item.string(key)?.trim()?.takeIf(String::isNotBlank)
    }

    private fun resolveKugouAuthenticated(
        song: Song,
        candidate: KugouHashCandidate,
        cookie: String,
        requestedQuality: PlaybackQuality,
        fallbackIndex: Int,
        cancellationJob: Job?,
    ): RemoteMusicRepository.PlaybackResolution? {
        val values = cookieMap(cookie)
        val edition = KugouClientEdition.fromStoredValue(values[KugouClientEdition.CookieKey])
        val token = values["token"].orEmpty()
        val userId = values["userid"].orEmpty()
        val mid = values["KUGOU_API_MID"] ?: values["kg_mid"].orEmpty()
        if (token.isBlank() || userId.isBlank() || mid.isBlank()) return null
        val now = System.currentTimeMillis().div(1000).toString()
        val playbackVersion = if (edition == KugouClientEdition.CONCEPT) "11440" else "11430"
        val protocolVersion = if (edition == KugouClientEdition.CONCEPT) "11436" else playbackVersion
        val params = linkedMapOf(
            "dfid" to (values["dfid"] ?: "-"), "mid" to mid, "uuid" to "-", "appid" to edition.appId,
            "clientver" to playbackVersion, "clienttime" to now, "token" to token, "userid" to userId,
            "album_id" to song.platformData["album_id"].orEmpty().ifBlank { "0" }, "area_code" to "1",
            "hash" to candidate.hash, "ssa_flag" to "is_fromtrack", "version" to protocolVersion,
            "page_id" to edition.playbackPage, "quality" to candidate.apiQuality,
            "album_audio_id" to song.platformData["album_audio_id"].orEmpty().ifBlank { "0" },
            "behavior" to "play", "pid" to edition.playbackPid, "cmd" to "26", "pidversion" to "3001",
            "IsFreePart" to "0", "ppage_id" to edition.playbackParentPages, "cdnBackup" to "1",
            "kcard" to "0", "module" to "",
        )
        params["key"] = md5(candidate.hash + edition.playbackKeySalt + edition.appId + mid + userId)
        params["signature"] = kugouAndroidSignature(params, "", edition.androidSalt)
        val endpoint = "https://gateway.kugou.com/v5/url".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val request = Request.Builder().url(endpoint).get().header("Cookie", kugouRequestCookie(cookie))
            .header("User-Agent", KUGOU_UA).header("x-router", "trackercdn.kugou.com")
            .header("dfid", params["dfid"].orEmpty()).header("clienttime", now).header("mid", mid)
            .header("kg-rc", "1").header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").build()
        val root = executeJson(request, cancellationJob)
        val playbackUrl = findUrl(root)
        logKugouQuality(
            root = root,
            requestedQuality = requestedQuality,
            candidate = candidate,
            fallbackIndex = fallbackIndex,
            endpoint = "lite_v5",
            url = playbackUrl,
        )
        if (playbackUrl == null) {
            Log.i(
                "SongguoMusicPlayback",
                "Kugou v5 unavailable quality=${candidate.apiQuality} status=${root.string("status")} code=${root.string("error_code") ?: root.string("errcode")} error=${root.string("error")}",
            )
            return null
        }
        val artwork = findString(root, setOf("img", "image", "album_img", "cover"))
            ?.replace("{size}", "500")?.let(::https)
        val bitrate = kugouReportedBitrate(root)
        val resolvedQuality = inferKugouReportedQuality(root, bitrate, candidate)
        return RemoteMusicRepository.PlaybackResolution(
            song.copy(
                remoteStreamUrl = playbackUrl,
                remoteArtworkUrl = artwork ?: song.remoteArtworkUrl,
            ).withPlaybackQuality(
                requested = requestedQuality,
                resolved = resolvedQuality,
                bitrate = bitrate.takeIf { it > 0L } ?: resolvedQuality.nominalBitrate(),
            ),
        )
    }

    /** Web/H5 tracker profile used by current Kugou clients when the Lite profile rejects a tier. */
    private fun resolveKugouH5(
        song: Song,
        candidate: KugouHashCandidate,
        cookie: String,
        requestedQuality: PlaybackQuality,
        fallbackIndex: Int,
        cancellationJob: Job?,
    ): RemoteMusicRepository.PlaybackResolution? {
        val values = cookieMap(cookie)
        val token = values["token"] ?: values["Token"].orEmpty()
        val userId = values["userid"] ?: values["UserId"].orEmpty()
        val mid = values["kg_mid"] ?: values["KUGOU_API_MID"] ?: values["mid"].orEmpty()
        if (token.isBlank() || userId.isBlank() || mid.isBlank()) return null
        val now = System.currentTimeMillis().toString()
        val params = linkedMapOf(
            "srcappid" to KUGOU_H5_SRC_APPID,
            "clientver" to KUGOU_H5_CLIENTVER,
            "clienttime" to now,
            "mid" to mid,
            "uuid" to now,
            "dfid" to (values["dfid"] ?: values["kg_dfid"] ?: "-"),
            "appid" to KUGOU_WEB_APPID,
            "token" to token,
            "userid" to userId,
            "album_id" to song.platformData["album_id"].orEmpty().ifBlank { "0" },
            "area_code" to "1",
            "hash" to candidate.hash,
            "ssa_flag" to "is_fromtrack",
            "version" to "11430",
            "quality" to candidate.apiQuality,
            "album_audio_id" to song.platformData["album_audio_id"].orEmpty().ifBlank { "0" },
            "behavior" to "play",
            "pid" to "2",
            "cmd" to "26",
            "pidversion" to "3001",
            "IsFreePart" to "0",
            "cdnBackup" to "1",
            "module" to "",
        )
        params["key"] = md5(candidate.hash + KUGOU_SIGN_KEY_SALT + KUGOU_WEB_APPID + mid + userId)
        val signText = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
        params["signature"] = md5(KUGOU_H5_SIGN + signText + KUGOU_H5_SIGN)
        val endpoint = "https://gateway.kugou.com/v5/url".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val request = Request.Builder()
            .url(endpoint)
            .get()
            .header("Referer", "https://www.kugou.com/")
            .header("User-Agent", KUGOU_H5_UA)
            .header("x-router", "trackercdn.kugou.com")
            .header("Cookie", kugouRequestCookie(cookie))
            .build()
        val root = executeJson(request, cancellationJob)
        val playbackUrl = findUrl(root)
        logKugouQuality(
            root = root,
            requestedQuality = requestedQuality,
            candidate = candidate,
            fallbackIndex = fallbackIndex,
            endpoint = "h5_v5",
            url = playbackUrl,
        )
        if (playbackUrl == null) return null
        val artwork = findString(root, setOf("img", "image", "album_img", "cover"))
            ?.replace("{size}", "500")?.let(::https)
        val bitrate = kugouReportedBitrate(root)
        val resolvedQuality = inferKugouReportedQuality(root, bitrate, candidate)
        return RemoteMusicRepository.PlaybackResolution(
            song.copy(
                remoteStreamUrl = playbackUrl,
                remoteArtworkUrl = artwork ?: song.remoteArtworkUrl,
            ).withPlaybackQuality(
                requested = requestedQuality,
                resolved = resolvedQuality,
                bitrate = bitrate.takeIf { it > 0L } ?: resolvedQuality.nominalBitrate(),
            ),
        )
    }

    private fun resolveKugouPrivileged(
        song: Song,
        candidate: KugouHashCandidate,
        cookie: String,
        requestedQuality: PlaybackQuality,
        fallbackIndex: Int,
        cancellationJob: Job?,
    ): RemoteMusicRepository.PlaybackResolution? {
        val values = cookieMap(cookie)
        val edition = KugouClientEdition.fromStoredValue(values[KugouClientEdition.CookieKey])
        val token = values["token"].orEmpty()
        val userId = values["userid"].orEmpty()
        val mid = values["KUGOU_API_MID"] ?: values["kg_mid"].orEmpty()
        if (token.isBlank() || userId.isBlank() || mid.isBlank()) return null
        val nowMs = System.currentTimeMillis()
        val now = nowMs.div(1_000).toString()
        val dfid = values["dfid"] ?: values["kg_dfid"] ?: "-"
        val albumAudioId = song.platformData["album_audio_id"]
            ?: song.platformData["audio_id"] ?: "0"
        val vipType = values["vip_type"] ?: values["vipType"] ?: "0"
        val body = buildJsonObject {
            put("area_code", "1"); put("behavior", "play")
            put("qualities", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive(candidate.privilegedQuality))
            })
            put("resource", buildJsonObject {
                put("album_audio_id", albumAudioId); put("collect_list_id", "3")
                put("collect_time", nowMs); put("hash", candidate.hash); put("id", 0)
                put("page_id", 1); put("type", "audio")
            })
            put("token", token)
            put("tracker_param", buildJsonObject {
                put("all_m", 1); put("auth", ""); put("is_free_part", 0)
                put("key", md5(candidate.hash + edition.playbackKeySalt + edition.appId + mid + userId))
                put("module_id", 0); put("need_climax", 1); put("need_xcdn", 1); put("open_time", "")
                put("pid", edition.playbackPid); put("pidversion", "3001"); put("priv_vip_type", vipType)
                put("viptoken", values["vip_token"] ?: values["viptoken"].orEmpty())
            })
            put("userid", userId)
            put("vip", vipType)
        }
        val params = linkedMapOf(
            "dfid" to dfid, "mid" to mid, "uuid" to "-", "appid" to edition.appId,
            "clientver" to edition.clientVersion, "clienttime" to now, "token" to token, "userid" to userId,
        )
        params["signature"] = kugouAndroidSignature(params, body.toString(), edition.androidSalt)
        val endpoint = "https://tracker.kugou.com/v6/priv_url".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val request = Request.Builder().url(endpoint).post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Cookie", kugouRequestCookie(cookie)).header("User-Agent", KUGOU_UA).header("dfid", dfid)
            .header("clienttime", now).header("mid", mid).header("kg-rc", "1")
            .header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").build()
        val root = executeJson(request, cancellationJob)
        val playbackUrl = findUrl(root)
        logKugouQuality(
            root = root,
            requestedQuality = requestedQuality,
            candidate = candidate,
            fallbackIndex = fallbackIndex,
            endpoint = "priv_v6",
            url = playbackUrl,
        )
        if (playbackUrl == null) {
            Log.i(
                "SongguoMusicPlayback",
                "Kugou v6 unavailable status=${root.string("status")} code=${root.string("error_code") ?: root.string("errcode")} error=${root.string("error")}",
            )
            return null
        }
        val artwork = findString(root, setOf("img", "image", "album_img", "cover"))
            ?.replace("{size}", "500")?.let(::https)
        val bitrate = kugouReportedBitrate(root)
        val resolvedQuality = inferKugouReportedQuality(root, bitrate, candidate)
        return RemoteMusicRepository.PlaybackResolution(
            song.copy(
                remoteStreamUrl = playbackUrl,
                remoteArtworkUrl = artwork ?: song.remoteArtworkUrl,
            ).withPlaybackQuality(
                requested = requestedQuality,
                resolved = resolvedQuality,
                bitrate = bitrate.takeIf { it > 0L } ?: resolvedQuality.nominalBitrate(),
            ),
        )
    }

    /** Only accept documented playback fields, matching the reference adapter's selection rules. */
    private fun findUrl(element: kotlinx.serialization.json.JsonElement): String? {
        val root = element as? JsonObject ?: return null
        val data = root["data"] as? JsonObject
        fun pick(container: JsonObject?): String? {
            if (container == null) return null
            return listOf("url", "play_url", "backupUrl", "play_backup_url", "backup_url")
                .firstNotNullOfOrNull { key ->
                    when (val value = container[key]) {
                        is JsonArray -> value.firstNotNullOfOrNull {
                            (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                        }
                        is kotlinx.serialization.json.JsonPrimitive -> value.contentOrNull
                        else -> null
                    }?.replace("\\/", "/")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                }
        }
        return pick(root) ?: pick(data)
    }

    private fun findString(element: kotlinx.serialization.json.JsonElement, keys: Set<String>): String? = when (element) {
        is JsonObject -> keys.firstNotNullOfOrNull { key ->
            (element[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        } ?: element.values.firstNotNullOfOrNull { findString(it, keys) }
        is JsonArray -> element.firstNotNullOfOrNull { findString(it, keys) }
        else -> null
    }

    private fun findLong(element: kotlinx.serialization.json.JsonElement, keys: Set<String>): Long? = when (element) {
        is JsonObject -> keys.firstNotNullOfOrNull { key ->
            element[key]?.jsonPrimitive?.longOrNull
                ?: element[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        } ?: element.values.firstNotNullOfOrNull { findLong(it, keys) }
        is JsonArray -> element.firstNotNullOfOrNull { findLong(it, keys) }
        else -> null
    }

    private fun kugouReportedBitrate(root: JsonObject): Long {
        val raw = findLong(root, setOf("bitrate", "bit_rate", "Bitrate", "BitRate", "br")) ?: 0L
        return if (raw in 1L..9_999L) raw * 1_000L else raw
    }

    private fun inferKugouReportedQuality(
        root: JsonObject,
        bitrate: Long,
        candidate: KugouHashCandidate,
    ): PlaybackQuality {
        val reported = findString(
            root,
            setOf("quality", "quality_level", "qualityLevel", "level"),
        )?.trim()?.lowercase()
        return when (reported) {
            "viper_tape", "jymaster", "master" -> PlaybackQuality.JYMASTER
            "viper_clear", "viper_super", "clear" -> PlaybackQuality.VIVID
            "viper_atmos", "atmos", "panorama" -> PlaybackQuality.SKY
            "high", "hires", "hi_res", "hi-res", "res" -> PlaybackQuality.HI_RES
            "flac", "lossless", "sq" -> PlaybackQuality.LOSSLESS
            "320", "exhigh", "hq" -> PlaybackQuality.HIGH
            "128", "standard", "normal", "std" -> PlaybackQuality.STANDARD
            // The exact resource hash is authoritative when the tracker omits a quality field.
            // Do not infer Hi-Res solely from a compressed file's average bitrate.
            else -> candidate.quality
        }
    }

    private fun logKugouQuality(
        root: JsonObject,
        requestedQuality: PlaybackQuality,
        candidate: KugouHashCandidate,
        fallbackIndex: Int,
        endpoint: String,
        url: String?,
    ) {
        val reported = findString(root, setOf("quality", "quality_level", "qualityLevel", "level"))
        val codec = findString(root, setOf("format", "file_type", "ext", "codec"))
        val bitrate = kugouReportedBitrate(root)
        val host = url?.toHttpUrlOrNull()?.host.orEmpty().ifBlank { "none" }
        Log.i(
            "SongguoMusicQuality",
            "event=resolve source=KUGOU requested=${requestedQuality.name} " +
                "candidate=${candidate.quality.name} apiQuality=${candidate.apiQuality} " +
                "fallbackIndex=$fallbackIndex endpoint=$endpoint reportedLevel=${reported ?: "none"} " +
                "reportedBr=$bitrate codec=${codec ?: "none"} " +
                "status=${root.string("status") ?: "none"} " +
                "errorCode=${root.string("error_code") ?: root.string("errcode") ?: "none"} " +
                "urlPresent=${url != null} urlHost=$host authPresent=true " +
                "result=${if (url == null) "unavailable" else "available"}",
        )
    }

    private fun qqUin(cookie: String?): String {
        val values = cookieMap(cookie.orEmpty())
        return listOf("wxuin", "uin", "qqmusic_uin", "musicid", "userid")
            .firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }.orEmpty()
            .removePrefix("o").trimStart('0').filter(Char::isDigit).ifBlank { "0" }
    }

    private val htmlTagRegex = Regex("<[^>]*>")

    private fun cleanKugouText(value: String) = value.replace(htmlTagRegex, "")
        .replace("&amp;", "&").replace("&quot;", "\"").trim()

    private fun stableLong(value: String): Long {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        var result = 0L
        for (index in 0 until 8) result = (result shl 8) or (bytes[index].toLong() and 0xff)
        return result and Long.MAX_VALUE
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    private fun md5(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private fun https(value: String): String =
        if (value.startsWith("http://")) "https://${value.removePrefix("http://")}" else value

    private companion object {
        const val QQ_API = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val KUGOU_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
        const val KUGOU_WEB_APPID = "1014"
        const val KUGOU_H5_SRC_APPID = "2919"
        const val KUGOU_H5_CLIENTVER = "20000"
        const val KUGOU_SIGN_KEY_SALT = "57ae12eb6890223e355ccfcb74edf70d"
        const val KUGOU_H5_SIGN = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        const val KUGOU_H5_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
