package com.songguomusic.app.data.remote

import com.songguomusic.app.data.model.CatalogAlbum
import com.songguomusic.app.data.remote.catalog.parseQqCatalogSong
import com.songguomusic.app.data.remote.catalog.parseKugouCatalogReferences
import com.songguomusic.app.data.remote.catalog.validCatalogId
import com.songguomusic.app.data.remote.catalog.CatalogLoadException

import android.content.Context
import android.net.Uri
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.songguomusic.app.data.cache.PlaylistCatalogDiskCache
import com.songguomusic.app.data.cache.MetadataReadCoordinator
import com.songguomusic.app.data.cache.MetadataRefreshState
import com.songguomusic.app.data.cache.MetadataResponseException
import com.songguomusic.app.data.cache.MetadataSnapshot
import com.songguomusic.app.data.cache.isTransientMetadataFailure
import com.songguomusic.app.data.cache.PlaylistSongMemoryCache
import com.songguomusic.app.data.cache.PlaylistSongDiskCache
import com.songguomusic.app.data.cache.FavoriteSnapshot
import com.songguomusic.app.data.cache.FavoriteSnapshotStore
import com.songguomusic.app.data.cache.FavoriteStateLedger
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.plugins.MusicPluginRepository
import com.songguomusic.app.data.plugins.PluginAppRepository
import com.songguomusic.app.data.plugins.PluginAppSource
import com.songguomusic.app.data.model.PlaybackQuality
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.util.KeyedRequestLanes
import com.songguomusic.app.util.RecentAccessIndex
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal val Context.platformAccountStore: DataStore<Preferences> by preferencesDataStore("platform_accounts")

@Serializable
private data class CachedPlatformDailyPayload(
    val windowDate: String,
    val loadedAt: Long,
    val songs: List<Song>,
    val accountId: String = "",
)

data class PlatformSession(
    val source: MusicSource,
    val loggedIn: Boolean,
    val writeReady: Boolean,
    val userId: String = "",
    val message: String = "",
    val nickname: String = "",
    val avatarUrl: String = "",
    val vipType: Int = 0,
    val vipKnown: Boolean = false,
    val kugouEdition: KugouClientEdition? = null,
)

@Serializable
data class PlatformPlaylist(
    val source: MusicSource,
    val id: String,
    val name: String,
    val trackCount: Int = 0,
    val artworkUrl: String = "",
    val writable: Boolean = true,
    val platformData: Map<String, String> = emptyMap(),
    val owned: Boolean = writable,
    val creatorName: String = "",
    val favorite: Boolean = false,
)

data class PlatformPlaylistMutation(
    val source: MusicSource,
    val playlistId: String,
)

private fun sanitizeDailySong(song: Song): Song = song.copy(remoteStreamUrl = null)

private fun parseWindowDate(value: String): LocalDate? = runCatching { LocalDate.parse(value) }.getOrNull()

internal enum class KugouPlaylistCategory { CREATED, COLLECTED, UNKNOWN }

internal data class KugouPlaylistRow(
    val item: JsonObject,
    val category: KugouPlaylistCategory,
)

/** Mirrors Kugou's v7 catalog shape while retaining the order returned by the service. */
internal fun extractKugouPlaylistRows(root: JsonObject): List<KugouPlaylistRow> {
    val data = root["data"] as? JsonObject ?: root
    val directInfo = data["info"]
    if (directInfo is JsonArray) {
        return directInfo.mapNotNull { item ->
            (item as? JsonObject)?.let { KugouPlaylistRow(it, KugouPlaylistCategory.CREATED) }
        }
    }

    val info = directInfo as? JsonObject ?: data
    return buildList {
        fun append(container: JsonObject, key: String, category: KugouPlaylistCategory) {
            (container[key] as? JsonArray).orEmpty().forEach { raw ->
                (raw as? JsonObject)?.let { add(KugouPlaylistRow(it, category)) }
            }
        }
        append(info, "collect", KugouPlaylistCategory.COLLECTED)
        append(info, "love", KugouPlaylistCategory.CREATED)
        append(info, "self", KugouPlaylistCategory.CREATED)
        append(info, "list", KugouPlaylistCategory.UNKNOWN)
        if (info !== data) append(data, "list", KugouPlaylistCategory.UNKNOWN)
        val legacy = (root["plist"] as? JsonObject)?.get("list") as? JsonObject
        legacy?.let { append(it, "info", KugouPlaylistCategory.COLLECTED) }
    }
}

/** Kugou cloud lists are returned oldest-first; the reference client presents newest-first. */
internal fun <T> kugouDisplayOrder(rows: List<T>): List<T> = rows.asReversed()

/** User-facing order: 我喜欢, 默认收藏, then every other catalog row in reverse service order. */
internal fun orderKugouPlaylists(rows: List<PlatformPlaylist>): List<PlatformPlaylist> {
    fun PlatformPlaylist.defaultType() = platformData["is_def"]?.toIntOrNull()
    val liked = rows.filter { it.defaultType() == 2 }
    val defaultCollection = rows.filter { it.defaultType() == 1 }
    val others = rows.filter { it.defaultType() !in setOf(1, 2) }.asReversed()
    return liked + defaultCollection + others
}

internal fun parseKugouCloudListId(value: String): String {
    val id = value.trim()
    if (id.isEmpty()) return ""
    if (id.all(Char::isDigit)) return id
    return Regex("collection_\\d+_\\d+_(\\d+)_\\d+")
        .find(id)?.groupValues?.getOrNull(1).orEmpty()
}

/**
 * Returns the per-user cloud-list id accepted by Kugou's mutation endpoints.
 * `list_create_listid` is the creator-side id for a collected playlist and must
 * never override the current account's `listid`.
 */
internal fun kugouAccountListId(item: JsonObject, category: KugouPlaylistCategory): String {
    fun primitive(key: String) = (item[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    fun nonZero(key: String) = primitive(key).takeIf { it.isNotBlank() && it != "0" }

    nonZero("listid")?.let { return it }
    nonZero("list_id")?.let { return it }

    val wireType = primitive("type").toIntOrNull() ?: primitive("list_type").toIntOrNull()
    val created = wireType == 0 || (wireType == null && category == KugouPlaylistCategory.CREATED)
    return if (created) nonZero("list_create_listid").orEmpty() else ""
}

/** Only `is_def=2` identifies Kugou's account-level "我喜欢" cloudlist. */
internal fun isKugouMyFavoritePlaylist(item: JsonObject): Boolean {
    val isDef = (item["is_def"] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
    return isDef == 2
}

internal fun qqGtkHash(skey: String): Long {
    var hash = 5381L
    skey.forEach { char -> hash += (hash shl 5) + char.code }
    return hash and 0x7fffffffL
}

/** Kugou Android requests sign sorted query pairs followed by the exact JSON body. */
internal fun kugouAndroidSignature(params: Map<String, String>, body: String, salt: String): String {
    val signText = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
    return MessageDigest.getInstance("MD5")
        .digest("$salt$signText$body$salt".toByteArray())
        .joinToString("") { "%02x".format(it) }
}

/** Replaces one platform's authoritative liked-song snapshot without touching other sources. */
internal fun replaceSourceLikedKeys(
    current: Set<String>,
    source: MusicSource,
    replacement: Set<String>,
): Set<String> {
    val prefix = "${source.name}:"
    return current.filterNotTo(mutableSetOf()) { it.startsWith(prefix) } + replacement
}

internal fun kugouApiResponseSucceeded(root: JsonObject): Boolean {
    val data = root["data"] as? JsonObject
    val status = root["status"]?.jsonPrimitive?.longOrNull
        ?: root["status"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    val dataStatus = data?.get("status")?.jsonPrimitive?.longOrNull
        ?: data?.get("status")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    val errorCode = listOf("error_code", "errcode", "errorCode").firstNotNullOfOrNull { key ->
        root[key]?.jsonPrimitive?.longOrNull ?: root[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: data?.get(key)?.jsonPrimitive?.longOrNull
            ?: data?.get(key)?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    }
    val explicitSuccess = status == 1L || status == 200L ||
        dataStatus == 1L || dataStatus == 200L
    return explicitSuccess && (errorCode == null || errorCode == 0L)
}

/**
 * Normalizes Kugou's inconsistent `relate_goods` quality metadata.
 *
 * Different endpoints return bitrate in either kbps (320/835/1920) or bps
 * (320000/835000/1920000). When a discrete level is present it is more reliable than bitrate.
 */
internal fun classifyKugouRelatedQuality(
    bitrate: Long?,
    level: String?,
): PlaybackQuality? {
    val normalizedLevel = level?.trim()?.lowercase().orEmpty()
    when {
        normalizedLevel.contains("hires") || normalizedLevel.contains("hi-res") ||
            normalizedLevel.contains("res") || normalizedLevel.contains("master") ->
            return PlaybackQuality.HI_RES
        normalizedLevel.contains("flac") || normalizedLevel.contains("lossless") ||
            normalizedLevel == "sq" -> return PlaybackQuality.LOSSLESS
        normalizedLevel.contains("320") || normalizedLevel == "hq" -> return PlaybackQuality.HIGH
        normalizedLevel.contains("128") || normalizedLevel.contains("standard") ||
            normalizedLevel == "std" -> return PlaybackQuality.STANDARD
    }
    normalizedLevel.toLongOrNull()?.takeIf { it > 0L }?.let { numericLevel ->
        return when (numericLevel) {
            1L, 2L -> PlaybackQuality.STANDARD
            3L, 4L -> PlaybackQuality.HIGH
            5L -> PlaybackQuality.LOSSLESS
            else -> PlaybackQuality.HI_RES
        }
    }
    val raw = bitrate?.takeIf { it > 0L } ?: return null
    val kbps = if (raw >= 10_000L) raw / 1_000L else raw
    return when {
        kbps <= 160L -> PlaybackQuality.STANDARD
        kbps <= 400L -> PlaybackQuality.HIGH
        kbps < 900L -> PlaybackQuality.LOSSLESS
        else -> PlaybackQuality.HI_RES
    }
}

/** QQ's vip_login_base is authoritative only through data.identity. */
internal fun qqMusicVipState(root: JsonObject): Pair<Boolean, Boolean> {
    val request = root["req"] as? JsonObject ?: return false to false
    val code = request["code"]?.jsonPrimitive?.longOrNull
        ?: request["code"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        ?: return false to false
    if (code != 0L) return false to false
    val data = request["data"] as? JsonObject
    val identity = data?.get("identity") as? JsonObject ?: return true to false
    fun enabled(key: String): Boolean {
        val value = identity[key]?.jsonPrimitive ?: return false
        val numeric = value.longOrNull ?: value.contentOrNull?.trim()?.toLongOrNull()
        if (numeric != null) return numeric > 0L
        return value.contentOrNull?.trim()?.lowercase() in setOf("true", "yes")
    }
    return true to (enabled("HugeVip") || enabled("LMFlag"))
}

/**
 * QQ、酷狗与汽水的账号边界。三个平台都通过各自的官方二维码协议登录；
 * 落盘 Cookie 使用 Android Keystore AES/GCM 加密。接口形状来自固定版本的参照实现。
 */
@Singleton
class PlatformAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient,
    private val json: Json,
    private val spotify: SpotifyRepository,
    private val qishuiPassport: QishuiPassportWebRuntime,
    private val playlistDiskCache: PlaylistSongDiskCache,
    private val playlistCatalogDiskCache: PlaylistCatalogDiskCache,
    private val favoriteSnapshotStore: FavoriteSnapshotStore,
    private val dailyHearts: com.songguomusic.app.data.prefs.DailyHeartRepository,
    private val musicPlugins: MusicPluginRepository,
    private val pluginApp: PluginAppRepository,
) {
    private val albumCollectionWriteClient = client.newBuilder()
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE).build()
    private object Keys {
        val QQ = stringPreferencesKey("qq_cookie_encrypted")
        val KUGOU = stringPreferencesKey("kugou_cookie_encrypted")
        val KUGOU_STANDARD = stringPreferencesKey("kugou_standard_cookie_encrypted")
        val KUGOU_CONCEPT = stringPreferencesKey("kugou_concept_cookie_encrypted")
        val KUGOU_BENEFIT_ATTEMPTS = stringSetPreferencesKey("kugou_concept_benefit_attempts")
        val QISHUI = stringPreferencesKey("qishui_cookie_encrypted")
        val QQ_DAILY_SONGS = stringPreferencesKey("qq_daily_songs_json")
        val KUGOU_DAILY_SONGS = stringPreferencesKey("kugou_daily_songs_json")
    }

    private val crypto = PlatformSecretCrypto()
    private val verificationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val kugouBenefitLock = Mutex()
    private val refreshedSessions = MutableStateFlow<Map<MusicSource, PlatformSession>>(emptyMap())
    private val playlistCache = MutableStateFlow<Map<MusicSource, List<PlatformPlaylist>>>(emptyMap())
    val playlistCatalog = playlistCache.asStateFlow()
    private val playlistCacheLoadedAt = MutableStateFlow<Map<MusicSource, Long>>(emptyMap())
    private val playlistLoadLocks = ConcurrentHashMap<MusicSource, Mutex>()
    private val playlistLoadRevisions = ConcurrentHashMap<MusicSource, AtomicLong>()
    private data class MetadataOwner(val source: MusicSource, val accountId: String, val epoch: Long, val credentialHash: String)
    private data class PlaylistReadKey(val owner: MetadataOwner, val playlistId: String)
    private data class ScopedRefresh(val owner: MetadataOwner, val state: MetadataRefreshState)
    private val metadataGuard = Any()
    private val metadataOwners = mutableMapOf<MusicSource, MetadataOwner>()
    private val metadataCredentialChanges = mutableMapOf<MusicSource, Int>()
    private val metadataEpochs = MutableStateFlow<Map<MusicSource, Long>>(emptyMap())
    private val catalogRefresh = MutableStateFlow<Map<MusicSource, ScopedRefresh>>(emptyMap())
    private val songRefresh = MutableStateFlow<Map<String, ScopedRefresh>>(emptyMap())
    private val pluginSnapshotRevision = MutableStateFlow(0L)
    private val catalogReads = MetadataReadCoordinator<MetadataOwner, List<PlatformPlaylist>>(verificationScope)
    private val songReads = MetadataReadCoordinator<PlaylistReadKey, Pair<PlatformPlaylist, List<Song>>>(verificationScope)
    private val songNetworkRevision = AtomicLong()
    private data class CachedPlatformSongs(
        val loadedAt: Long,
        val value: Pair<PlatformPlaylist, List<Song>>,
        val accountId: String,
        val networkReadRevision: Long = 0L,
    )
    private val playlistSongsCache = PlaylistSongMemoryCache<String, CachedPlatformSongs> { it.value.second.size }
    private val pluginAccountEpochs = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val pluginPlaylistOwners = ConcurrentHashMap<String, String>()
    private val pluginCatalogStamps = LinkedHashMap<String, Pair<String, Long>>()
    private val pluginContentRevisions = ConcurrentHashMap<String, AtomicLong>()
    private val pluginPlaylistObservers = ConcurrentHashMap<String, AtomicLong>()

    /** Cache observation is read-only and scoped to source, playlist and the current account. */
    fun observePlaylistSongs(source: MusicSource, playlistId: String): Flow<PlaylistSongsSnapshot<PlatformPlaylist>> {
        val snapshots = combine(playlistAccountOwner(source, playlistId), playlistSongsCache) { accountId, cached ->
            PlaylistSongsSnapshot(accountId, cached["${source.name}:$playlistId"]?.takeIf { it.accountId == accountId }?.value)
        }.distinctUntilChanged()
        if (source != MusicSource.PLUGIN) return snapshots
        return snapshots.onStart {
            pluginPlaylistObservers.compute(playlistId) { _, count ->
                (count ?: AtomicLong()).apply { incrementAndGet() }
            }
        }.onCompletion {
            pluginPlaylistObservers.computeIfPresent(playlistId) { _, count ->
                count.takeIf { it.decrementAndGet() > 0L }
            }
        }
    }
    fun catalogRefreshState(source: MusicSource): Flow<MetadataRefreshState> {
        if (source == MusicSource.PLUGIN) return combine(pluginApp.activeSource, pluginSnapshotRevision) { active, _ ->
            active?.let { pluginApp.snapshotRefreshState(it, "playlists") } ?: MetadataRefreshState()
        }.distinctUntilChanged()
        return combine(session(source), catalogRefresh, metadataEpochs) { active, states, epochs ->
            states[source]?.takeIf { it.owner.accountId == active?.userId.orEmpty() &&
                it.owner.epoch == epochs[source] }?.state ?: MetadataRefreshState()
        }.distinctUntilChanged()
    }

    fun playlistRefreshState(source: MusicSource, playlistId: String): Flow<MetadataRefreshState> {
        if (source == MusicSource.PLUGIN) return combine(playlistAccountOwner(source, playlistId), pluginSnapshotRevision) { owner, _ ->
            if (owner == null) MetadataRefreshState() else pluginApp.playlistSnapshotRefreshState(playlistId)
        }.distinctUntilChanged()
        return combine(session(source), songRefresh, metadataEpochs) { active, states, epochs ->
            states["${source.name}:$playlistId"]?.takeIf { it.owner.accountId == active?.userId.orEmpty() &&
                it.owner.epoch == epochs[source] }?.state ?: MetadataRefreshState()
        }.distinctUntilChanged()
    }
    private val playlistSongLanes = KeyedRequestLanes<String>()
    private data class CachedDailySongs(
        val date: LocalDate,
        val loadedAt: Long,
        val songs: List<Song>,
        val accountId: String,
    )
    private val dailySongsCache = MutableStateFlow<Map<MusicSource, CachedDailySongs>>(emptyMap())
    private val dailySongLoadLocks = ConcurrentHashMap<MusicSource, Mutex>()
    private val dailyPreviewStates = ConcurrentHashMap<MusicSource, AccountScopedRecommendationPreview<Song>>()
    private fun dailyPreviewState(source: MusicSource) =
        dailyPreviewStates.computeIfAbsent(source) { AccountScopedRecommendationPreview() }
    fun dailySongsPreview(source: MusicSource) = dailyPreviewState(source).snapshots
    val likedKeys = MutableStateFlow<Set<String>>(emptySet())
    private val favoriteStateLock = Mutex()
    private val pluginFavoriteOwners = ConcurrentHashMap<String, String>()
    private data class PluginFavoriteChange(
        val owner: String,
        val song: Song,
        val liked: Boolean,
        val updatedAt: Long = System.nanoTime(),
    )
    private val pluginFavoriteChanges = ConcurrentHashMap<String, PluginFavoriteChange>()
    private val favoriteStates = mutableMapOf<MusicSource, FavoriteStateLedger>()
    private val favoriteRestored = mutableSetOf<MusicSource>()
    private val favoriteReadLanes = KeyedRequestLanes<String>()
    private val favoriteWriteLanes = KeyedRequestLanes<String>()
    private val favoriteCheckedAt = RecentAccessIndex<String>(maxEntries = 512, maxAgeMs = 30_000L)
    private val favoriteKnowledge = MutableStateFlow<Map<MusicSource, FavoriteSnapshot>>(emptyMap())
    private val restoredCatalogAccounts = ConcurrentHashMap<MusicSource, String>()
    private data class ParsedAccount(val encrypted: String?, val session: PlatformSession?)
    private val parsedAccounts = ConcurrentHashMap<MusicSource, ParsedAccount>()
    private val _playlistMutations = MutableSharedFlow<PlatformPlaylistMutation>(extraBufferCapacity = 16)
    val playlistMutations = _playlistMutations.asSharedFlow()

    init {
        verificationScope.launch {
            musicPlugins.accountChanges.collect { pluginId ->
                pluginAccountEpochs.update { it + (pluginId to ((it[pluginId] ?: 0L) + 1L)) }
                favoriteStateLock.withLock {
                    pluginFavoriteOwners.remove(pluginId)
                    pluginFavoriteChanges.entries.removeAll { it.value.song.pluginId == pluginId }
                    likedKeys.update { keys -> keys.filterNot { it.startsWith("PLUGIN:$pluginId:") }.toSet() }
                }
                invalidatePluginPlaylists(pluginId, notify = true)
            }
        }
        verificationScope.launch {
            musicPlugins.contentChanges.collect { pluginId -> invalidatePluginPlaylists(pluginId, notify = true) }
        }
        verificationScope.launch {
            pluginApp.snapshotChanges.collect { change ->
                if (!pluginApp.isCurrent(change)) return@collect
                pluginSnapshotRevision.update { it + 1L }
                if (!change.contentUpdated) return@collect
                if (change.method == "playlists") {
                    try {
                        loadPlaylists(MusicSource.PLUGIN, forceRefresh = false, pluginId = change.pluginId)
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw cancelled
                    } catch (_: Exception) {
                        // The plugin's refresh state carries the current error.
                    }
                }
                if (!pluginApp.isCurrent(change)) return@collect
                val visible = pluginPlaylistObservers.keys.filter { pluginApp.snapshotMatchesPlaylist(change, it) }
                val cached = playlistSongsCache.value.values.map { it.value.first }
                    .filter { it.source == MusicSource.PLUGIN && pluginApp.snapshotMatchesPlaylist(change, it.id) }
                cached.forEach { playlist ->
                    if (!pluginApp.isCurrent(change)) return@collect
                    val key = "PLUGIN:${playlist.id}"
                    playlistSongsCache.update { values -> values[key]?.let { values + (key to it.copy(loadedAt = 0L)) } ?: values }
                }
                visible.forEach { id ->
                    if (pluginApp.isCurrent(change)) {
                        try {
                            val playlist = cached.firstOrNull { it.id == id } ?: cachedPlaylist(MusicSource.PLUGIN, id)
                                ?: pluginApp.playlistMetadata(id)
                            loadPlaylistSongs(playlist, forceRefresh = false)
                        } catch (cancelled: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw cancelled
                        } catch (_: Exception) {
                            // Preserve the existing detail and its plugin refresh status.
                        }
                    }
                }
            }
        }
    }

    private suspend fun metadataCredentialHash(source: MusicSource): String {
        val credential = when (source) {
            MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI ->
                context.platformAccountStore.data.first()[keyFor(source)].orEmpty()
            MusicSource.SPOTIFY -> {
                val preferences = context.spotifyDataStore.data.first()
                preferences[stringPreferencesKey("refresh_token")]?.takeIf(String::isNotBlank)
                    ?: preferences[stringPreferencesKey("access_token")].orEmpty()
            }
            else -> session(source).first()?.loggedIn.toString()
        }
        return MessageDigest.getInstance("SHA-256").digest(credential.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun retireMetadataSource(source: MusicSource) = synchronized(metadataGuard) {
        metadataEpochs.update { it + (source to ((it[source] ?: 0L) + 1L)) }
        metadataOwners.remove(source)
        playlistCache.update { it - source }
        playlistCacheLoadedAt.update { it - source }
        restoredCatalogAccounts.remove(source)
        playlistSongsCache.update { cached -> cached.filterKeys { !it.startsWith("${source.name}:") } }
        catalogRefresh.update { it - source }
        songRefresh.update { states -> states.filterKeys { !it.startsWith("${source.name}:") } }
        catalogReads.invalidate { it.source == source }
        songReads.invalidate { it.owner.source == source }
    }

    private suspend fun metadataOwner(source: MusicSource): MetadataOwner {
        val accountId = session(source).first()?.userId.orEmpty()
        val hash = metadataCredentialHash(source)
        val owner = synchronized(metadataGuard) {
            if ((metadataCredentialChanges[source] ?: 0) > 0) throw CancellationException("Account changing")
            val previous = metadataOwners[source]
            if (previous == null || previous.accountId != accountId || previous.credentialHash != hash) {
                retireMetadataSource(source)
                MetadataOwner(source, accountId, metadataEpochs.value[source] ?: 0L, hash)
                    .also { metadataOwners[source] = it }
            } else previous
        }
        requireMetadataOwner(owner)
        return owner
    }

    private suspend fun metadataOwnerIsCurrent(owner: MetadataOwner): Boolean =
        synchronized(metadataGuard) { (metadataCredentialChanges[owner.source] ?: 0) == 0 } &&
            metadataEpochs.value[owner.source] == owner.epoch &&
            session(owner.source).first()?.userId.orEmpty() == owner.accountId &&
            metadataCredentialHash(owner.source) == owner.credentialHash

    private suspend fun requireMetadataOwner(owner: MetadataOwner) {
        currentCoroutineContext().ensureActive()
        if (!metadataOwnerIsCurrent(owner)) throw CancellationException("Account changed")
    }

    private fun publishCatalogRefresh(owner: MetadataOwner, state: MetadataRefreshState) = synchronized(metadataGuard) {
        if (metadataOwners[owner.source] == owner) catalogRefresh.update { it + (owner.source to ScopedRefresh(owner, state)) }
    }

    private fun commitMetadata(owner: MetadataOwner, replace: () -> Unit, currentRevision: () -> Boolean = { true }): Boolean =
        synchronized(metadataGuard) {
            if ((metadataCredentialChanges[owner.source] ?: 0) > 0 ||
                metadataOwners[owner.source] != owner || !currentRevision()) false
            else {
                replace()
                true
            }
        }

    private suspend fun <T> withMetadataCredentialChange(source: MusicSource, change: suspend () -> T): T {
        synchronized(metadataGuard) {
            metadataCredentialChanges[source] = (metadataCredentialChanges[source] ?: 0) + 1
            retireMetadataSource(source)
        }
        try {
            return change()
        } finally {
            synchronized(metadataGuard) {
                retireMetadataSource(source)
                val remaining = (metadataCredentialChanges[source] ?: 1) - 1
                if (remaining == 0) metadataCredentialChanges.remove(source) else metadataCredentialChanges[source] = remaining
            }
        }
    }

    private fun publishSongRefresh(owner: MetadataOwner, playlistId: String, state: MetadataRefreshState) {
        val key = "${owner.source.name}:$playlistId"
        songRefresh.update { current ->
            if (metadataEpochs.value[owner.source] != owner.epoch) return@update current
            val next = LinkedHashMap(current)
            next.remove(key)
            next[key] = ScopedRefresh(owner, state)
            while (next.size > 24) next.remove(next.keys.first())
            next
        }
    }

    private fun retainedCatalog(owner: MetadataOwner): MetadataSnapshot<List<PlatformPlaylist>>? = synchronized(metadataGuard) {
        MetadataSnapshot(playlistCache.value[owner.source].orEmpty(), playlistCacheLoadedAt.value[owner.source] ?: 0L)
            .takeIf { metadataEpochs.value[owner.source] == owner.epoch && it.isRetained() }
    }

    private fun retainedSongs(owner: MetadataOwner, playlistId: String): CachedPlatformSongs? =
        playlistSongsCache.get("${owner.source.name}:$playlistId")?.takeIf {
            it.accountId == owner.accountId && metadataEpochs.value[owner.source] == owner.epoch &&
                MetadataSnapshot(it.value, it.loadedAt).isRetained()
        }

    private fun currentDailyWindowDate(now: LocalDateTime = LocalDateTime.now()): LocalDate =
        DailyRecommendationRefresh.currentWindowDate(now)

    private fun dailyCacheKey(source: MusicSource): Preferences.Key<String>? = when (source) {
        MusicSource.QQ -> Keys.QQ_DAILY_SONGS
        MusicSource.KUGOU -> Keys.KUGOU_DAILY_SONGS
        else -> null
    }

    private suspend fun readDailySongsFromDisk(source: MusicSource, accountId: String): CachedPlatformDailyPayload? = withContext(Dispatchers.IO) { runCatching {
        val key = dailyCacheKey(source) ?: return@runCatching null
        context.platformAccountStore.data
            .first()[key]
            ?.let { json.decodeFromString<CachedPlatformDailyPayload>(it) }
            ?.takeIf { isRecommendationCacheForAccount(it.accountId, accountId) }
    }.getOrElse { if (it is CancellationException) throw it else null } }

    private suspend fun writeDailySongsToDisk(source: MusicSource, payload: CachedPlatformDailyPayload) {
        val key = dailyCacheKey(source) ?: return
        if (session(source).first()?.userId != payload.accountId) return
        context.platformAccountStore.edit { prefs ->
            val latest = dailySongsCache.value[source]
            if (latest?.accountId == payload.accountId && latest.loadedAt == payload.loadedAt && latest.songs == payload.songs) {
                prefs[key] = json.encodeToString(payload)
            }
        }
    }

    fun session(source: MusicSource): Flow<PlatformSession?> = when (source) {
        MusicSource.PLUGIN -> pluginApp.activeSource.map { it?.toPlatformSession() }
        MusicSource.SPOTIFY -> spotify.status.map {
            PlatformSession(source, it.loggedIn, it.loggedIn, message = if (it.configured) "" else "缺少 Spotify Client ID")
        }
        MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI ->
            kotlinx.coroutines.flow.combine(context.platformAccountStore.data, refreshedSessions) { prefs, refreshed ->
                // Daily-cache edits in this DataStore must not decrypt/reparse each account again.
                val encrypted = prefs[keyFor(source)]
                val base = parsedAccounts.compute(source) { _, previous ->
                    if (previous != null && previous.encrypted == encrypted) previous
                    else ParsedAccount(encrypted, decryptCookie(prefs, source)
                        .takeIf(String::isNotBlank)?.let { inspectSession(source, it) })
                }?.session
                refreshed[source]?.takeIf { cached ->
                    base != null && cached.userId == base.userId && cached.loggedIn == base.loggedIn &&
                        cached.kugouEdition == base.kugouEdition
                } ?: base
            }
        else -> kotlinx.coroutines.flow.flowOf(null)
    }

    /** A playlist keeps its own plugin account even when another source is selected globally. */
    fun playlistAccountOwner(source: MusicSource, playlistId: String): Flow<String?> {
        if (source != MusicSource.PLUGIN) return session(source).map { it?.userId }.distinctUntilChanged()
        val pluginId = pluginApp.pluginIdForPlaylist(playlistId)
            ?: return kotlinx.coroutines.flow.flowOf(null)
        return combine(musicPlugins.store.plugins, pluginAccountEpochs) { _, _ -> pluginAccountOwner(pluginId) }
            .onStart { musicPlugins.initialize() }
            .distinctUntilChanged()
    }

    fun playlistSession(source: MusicSource, playlistId: String): Flow<PlatformSession?> {
        if (source != MusicSource.PLUGIN) return session(source)
        val pluginId = pluginApp.pluginIdForPlaylist(playlistId)
            ?: return kotlinx.coroutines.flow.flowOf(null)
        return playlistAccountOwner(source, playlistId).map { owner ->
            if (owner == null) null else try {
                pluginApp.source(pluginId).toPlatformSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }.distinctUntilChanged()
    }

    private fun PluginAppSource.toPlatformSession(): PlatformSession = PlatformSession(
        source = MusicSource.PLUGIN,
        loggedIn = !accountId.isNullOrBlank(),
        writeReady = !accountId.isNullOrBlank() && capabilities.any {
            it in setOf("like", "addToPlaylist", "removeFromPlaylist", "createPlaylist", "deletePlaylist", "renamePlaylist")
        },
        userId = accountId.orEmpty(),
        nickname = nickname,
        avatarUrl = avatarUrl,
    )

    private fun pluginAccountOwner(pluginId: String): String? {
        val plugin = musicPlugins.store.plugins.value.firstOrNull { it.manifest.id == pluginId && it.enabled }
            ?: return null
        return "plugin:$pluginId:${plugin.contentHash}:${musicPlugins.accountScope(pluginId)}:${pluginAccountEpochs.value[pluginId] ?: 0L}"
    }

    fun pluginSongAccountOwner(song: Song): String? = song.pluginId
        ?.takeIf { song.source == MusicSource.PLUGIN }?.let(::pluginAccountOwner)

    suspend fun pluginPlaylistHistoryScope(playlistId: String): String? {
        musicPlugins.initialize()
        val pluginId = pluginApp.pluginIdForPlaylist(playlistId) ?: return null
        if (pluginAccountOwner(pluginId) == null) return null
        val recipeScope = pluginApp.scopeForPlaylist(playlistId) ?: return null
        if (musicPlugins.accountScope(pluginId) != recipeScope) return null
        return "plugin:$pluginId:$recipeScope"
    }

    private suspend fun invalidatePluginPlaylists(pluginId: String, notify: Boolean) {
        synchronized(metadataGuard) {
            pluginCatalogStamps.remove(pluginId)
            pluginContentRevisions.computeIfAbsent(pluginId) { AtomicLong() }.incrementAndGet()
        }
        val known = (playlistCache.value[MusicSource.PLUGIN].orEmpty() +
            playlistSongsCache.value.values.map { it.value.first })
            .filter { it.source == MusicSource.PLUGIN && it.platformData["pluginId"] == pluginId }
            .distinctBy(PlatformPlaylist::id)
        known.forEach { invalidatePlaylistSongs(MusicSource.PLUGIN, it.id) }
        pluginPlaylistOwners.entries.removeAll { (id, _) -> pluginApp.pluginIdForPlaylist(id) == pluginId }
        playlistCache.update { all -> all + (MusicSource.PLUGIN to all[MusicSource.PLUGIN].orEmpty()
            .filterNot { it.platformData["pluginId"] == pluginId }) }
        if (notify) pluginPlaylistObservers.keys.filter { pluginApp.pluginIdForPlaylist(it) == pluginId }.forEach {
            _playlistMutations.emit(PlatformPlaylistMutation(MusicSource.PLUGIN, it))
        }
    }

    suspend fun playlistMetadata(
        source: MusicSource,
        playlistId: String,
        forceRefresh: Boolean = false,
    ): PlatformPlaylist {
        if (source != MusicSource.PLUGIN) {
            val owner = metadataOwner(source)
            val metadata = (if (forceRefresh) null else cachedPlaylist(source, playlistId))
                ?: loadPlaylists(source, forceRefresh).firstOrNull { it.id == playlistId }
                ?: error("未找到该${source.displayName}歌单")
            requireMetadataOwner(owner)
            return metadata
        }
        musicPlugins.initialize()
        if (!forceRefresh) cachedPlaylist(source, playlistId)?.let { return it }
        val pluginId = pluginApp.pluginIdForPlaylist(playlistId) ?: error("插件歌单来源无效")
        val owner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
        val metadata = pluginApp.playlistMetadata(playlistId, force = forceRefresh)
        check(pluginAccountOwner(pluginId) == owner) { "插件账号已切换，请刷新后重试" }
        pluginPlaylistOwners[playlistId] = owner
        playlistCache.update { all -> all + (source to (all[source].orEmpty().filterNot { it.id == playlistId } + metadata)) }
        return metadata
    }

    /** Confirmed complexsearch album metadata only; no playlist/account mutation or cache write. */
    internal suspend fun searchKugouCatalogAlbums(query: String, offset: Int, limit: Int): JsonObject {
        val owner = session(MusicSource.KUGOU).first()?.takeIf { it.loggedIn && it.userId.isNotBlank() }
            ?: throw CatalogLoadException("请先登录酷狗音乐后搜索专辑")
        val cookie = try {
            requireCookie(MusicSource.KUGOU, expectedOwner = owner.userId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw CatalogLoadException("酷狗音乐登录状态已变化，请重新搜索")
        }
        val auth = kugouAuth(cookie)
        if (auth.userId != owner.userId) throw CatalogLoadException("酷狗音乐账号已变化，请重新搜索")
        val now = System.currentTimeMillis().div(1000).toString()
        val size = limit.coerceIn(1, 100)
        val params = linkedMapOf(
            "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to auth.edition.appId,
            "clientver" to auth.edition.clientVersion, "clienttime" to now, "token" to auth.token, "userid" to auth.userId,
            "keyword" to query.trim(), "page" to (offset.coerceAtLeast(0).toLong() / size + 1L).toString(),
            "pagesize" to size.toString(), "platform" to "AndroidFilter", "iscorrection" to "1",
            "category" to "1", "sorttype" to "0", "searchsong" to "0",
        )
        params["signature"] = kugouAndroidSignature(params, "", auth.edition.androidSalt)
        val url = Uri.parse("https://gateway.kugou.com/v1/search/album").buildUpon().apply {
            params.forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build().toString()
        val message = "酷狗专辑搜索暂不可用，请确认登录状态后重试"
        val root = executeKugouJson(Request.Builder().url(url).get()
            .header("Cookie", kugouRequestCookie(cookie)).header("User-Agent", KUGOU_ANDROID_UA)
            .header("x-router", "complexsearch.kugou.com").header("dfid", auth.dfid)
            .header("mid", auth.mid).header("clienttime", now).header("kg-rc", "1")
            .build(), message).also { checkKugouApiSuccess(it, message) }
        if (session(MusicSource.KUGOU).first()?.takeIf { it.loggedIn }?.userId != owner.userId) {
            throw CatalogLoadException("酷狗音乐账号已变化，请重新搜索")
        }
        return root
    }

    /** 重新读取账号公开资料与会员状态；失败时保留可用的本地登录资料。 */
    suspend fun refreshSession(source: MusicSource): PlatformSession? = withContext(Dispatchers.IO) {
        if (source !in setOf(MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI)) return@withContext null
        val cookie = decryptCookie(context.platformAccountStore.data.first(), source)
        if (cookie.isBlank()) {
            refreshedSessions.value = refreshedSessions.value - source
            return@withContext null
        }
        val base = inspectSession(source, cookie)
        val refreshed = runCatching {
            when (source) {
                MusicSource.QQ -> refreshQqSession(base, cookie)
                MusicSource.KUGOU -> refreshKugouSession(base, cookie)
                MusicSource.QISHUI -> refreshQishuiSession(base, cookie)
                else -> base
            }
        }.getOrDefault(base)
        refreshedSessions.value = refreshedSessions.value + (source to refreshed)
        refreshed
    }

    suspend fun saveWebCookies(source: MusicSource, cookieFragments: List<String>): PlatformSession {
        require(source in setOf(MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI)) { "该音源不使用网页 Cookie 登录" }
        val cookie = normalizeCookies(cookieFragments)
        return persistPlatformCookie(source, cookie)
    }

    internal suspend fun saveKugouQrCookies(edition: KugouClientEdition, credentials: String): PlatformSession {
        val cookie = normalizeCookies(listOf(credentials, "${KugouClientEdition.CookieKey}=${edition.storedValue}"))
        return persistPlatformCookie(MusicSource.KUGOU, cookie).also {
            if (edition == KugouClientEdition.CONCEPT) verificationScope.launch {
                maintainKugouConceptBenefit()
            }
        }
    }

    fun savedKugouEditions(): Flow<Set<KugouClientEdition>> = context.platformAccountStore.data.map { prefs ->
        KugouClientEdition.entries.filterTo(linkedSetOf()) { !prefs[kugouEditionKey(it)].isNullOrBlank() }.toSet()
    }.distinctUntilChanged()

    internal suspend fun useSavedKugouEdition(edition: KugouClientEdition): PlatformSession {
        val encrypted = context.platformAccountStore.data.first()[kugouEditionKey(edition)]
        check(!encrypted.isNullOrBlank()) { "请先扫码登录${edition.displayName}" }
        return saveKugouQrCookies(edition, crypto.decrypt(encrypted))
    }

    private suspend fun persistPlatformCookie(source: MusicSource, cookie: String): PlatformSession {
        val session = inspectSession(source, cookie)
        check(session.loggedIn) { session.message.ifBlank { "${source.displayName}登录票据不完整" } }
        return withMetadataCredentialChange(source) {
            if (source == MusicSource.KUGOU) refreshedSessions.update { it - source }
            val encrypted = crypto.encrypt(cookie)
            context.platformAccountStore.edit { prefs ->
                if (source == MusicSource.KUGOU) {
                    val previous = decryptCookie(prefs, source)
                    val previousEdition = KugouClientEdition.fromCookie(previous)
                    if (previous.isNotBlank() && prefs[kugouEditionKey(previousEdition)] == null) {
                        prefs[Keys.KUGOU]?.let { prefs[kugouEditionKey(previousEdition)] = it }
                    }
                    session.kugouEdition?.let { prefs[kugouEditionKey(it)] = encrypted }
                }
                prefs[keyFor(source)] = encrypted
            }
            dailyPreviewState(source).bind(session.userId)
            dailySongsCache.update { caches -> caches.filter { (provider, value) -> provider != source || value.accountId == session.userId } }
            if (source in setOf(MusicSource.QQ, MusicSource.KUGOU)) restoreLiked(source)
            session
        }
    }

    internal suspend fun maintainKugouConceptBenefit() {
        try {
            claimKugouConceptBenefitIfDue()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("KugouAccount", "Daily benefit check failed (${failure.javaClass.simpleName})")
        }
    }

    private suspend fun claimKugouConceptBenefitIfDue() = kugouBenefitLock.withLock {
        val prefs = context.platformAccountStore.data.first()
        val cookie = decryptCookie(prefs, MusicSource.KUGOU)
        val values = cookieMap(cookie)
        val edition = KugouClientEdition.CONCEPT
        if (values[KugouClientEdition.CookieKey] != edition.storedValue) return@withLock
        val auth = runCatching { kugouAuth(cookie) }.getOrNull() ?: return@withLock
        val day = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString()
        val attempt = "${md5(auth.userId)}:$day"
        if (attempt in prefs[Keys.KUGOU_BENEFIT_ATTEMPTS].orEmpty()) return@withLock
        val network = context.getSystemService(ConnectivityManager::class.java)
        if (network?.getNetworkCapabilities(network.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) return@withLock
        var allowed = false
        context.platformAccountStore.edit { current ->
            val attempts = current[Keys.KUGOU_BENEFIT_ATTEMPTS].orEmpty().filterTo(mutableSetOf()) { it.endsWith(":$day") }
            if (current[Keys.KUGOU] == prefs[Keys.KUGOU] && attempts.add(attempt)) {
                current[Keys.KUGOU_BENEFIT_ATTEMPTS] = attempts
                allowed = true
            }
        }
        if (!allowed) return@withLock
        val now = (System.currentTimeMillis() / 1000).toString()
        val params = linkedMapOf(
            "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to edition.appId,
            "clientver" to edition.clientVersion, "clienttime" to now, "token" to auth.token,
            "userid" to auth.userId, "source_id" to "90139", "receive_day" to day,
        )
        params["signature"] = kugouAndroidSignature(params, "", edition.androidSalt)
        val url = "https://gateway.kugou.com/youth/v1/recharge/receive_vip_listen_song".toHttpUrl().newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        val request = Request.Builder().url(url).post("".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .header("User-Agent", KUGOU_ANDROID_UA).header("dfid", auth.dfid).header("mid", auth.mid)
            .header("clienttime", now).header("kg-rc", "1").header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").build()
        val acknowledged = try {
            withContext(Dispatchers.IO) {
                albumCollectionWriteClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val root = json.parseToJsonElement(body) as? JsonObject
                    val code = root?.firstLong("error_code", "errcode", "err_code") ?: 0L
                    response.isSuccessful && (code == 131001L ||
                        root?.firstLong("status") in setOf(1L, 200L) && code in setOf(0L, 200L))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The receipt is unknown. The daily marker prevents a second write for this account.
            false
        }
        if (acknowledged && context.platformAccountStore.data.first()[Keys.KUGOU] == prefs[Keys.KUGOU]) {
            refreshSession(MusicSource.KUGOU)
        }
    }

    /** 仅供同进程的平台搜索/播放适配器使用；返回值不得写入日志。 */
    suspend fun cookieOrNull(source: MusicSource): String? {
        if (source !in setOf(MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI)) return null
        val cookie = decryptCookie(context.platformAccountStore.data.first(), source).takeIf(String::isNotBlank)
            ?: return null
        return if (source == MusicSource.KUGOU) kugouSessionCookie(cookie) else cookie
    }

    suspend fun logout(source: MusicSource): Unit = withMetadataCredentialChange(source) {
        val accountId = session(source).first()?.userId.orEmpty()
        dailyPreviewState(source).clear()
        if (source == MusicSource.SPOTIFY) spotify.logout()
        else {
            context.platformAccountStore.edit {
                it.remove(keyFor(source))
                if (source == MusicSource.KUGOU) {
                    it.remove(Keys.KUGOU_STANDARD)
                    it.remove(Keys.KUGOU_CONCEPT)
                }
            }
            if (source == MusicSource.QISHUI) qishuiPassport.clearSessionCookies()
        }
        dailyCacheKey(source)?.let { key ->
            context.platformAccountStore.edit { it.remove(key) }
        }
        refreshedSessions.value = refreshedSessions.value - source
        playlistCache.update { it - source }
        playlistCacheLoadedAt.update { it - source }
        playlistSongsCache.update { cached ->
            cached.filterKeys { !it.startsWith("${source.name}:") }
        }
        dailySongsCache.update { it - source }
        dailyPreviewState(source).clear()
        favoriteStateLock.withLock {
            favoriteStates[source]?.bind("")
            favoriteRestored.remove(source)
            favoriteKnowledge.update { it - source }
            likedKeys.update { current -> replaceSourceLikedKeys(current, source, emptySet()) }
            favoriteCheckedAt.removeAll { it.startsWith("${source.name}:") }
            favoriteSnapshotStore.remove(source, accountId)
        }
        restoredCatalogAccounts.remove(source)
        playlistCatalogDiskCache.remove(source, accountId)
    }

    /** Local restore only. No per-song API or cloud catalogue request belongs on this path. */
    suspend fun restoreLiked(source: MusicSource) = withContext(Dispatchers.IO) {
        if (source !in setOf(MusicSource.QQ, MusicSource.KUGOU)) return@withContext
        favoriteStateLock.withLock {
            val accountId = session(source).first()?.takeIf { it.loggedIn }?.userId.orEmpty()
            val state = favoriteStates.getOrPut(source) { FavoriteStateLedger() }
            if (state.bind(accountId)) {
                favoriteRestored.remove(source)
                favoriteCheckedAt.removeAll { it.startsWith("${source.name}:") }
                publishFavoriteState(source, state)
            }
            if (source !in favoriteRestored && accountId.isNotBlank()) {
                state.restore(favoriteSnapshotStore.read(source, accountId))
                favoriteRestored.add(source)
            }
            val latestAccount = session(source).first()?.takeIf { it.loggedIn }?.userId.orEmpty()
            if (latestAccount != accountId) {
                state.bind(latestAccount)
                favoriteRestored.remove(source)
                favoriteCheckedAt.removeAll { it.startsWith("${source.name}:") }
            }
            publishFavoriteState(source, state)
        }
    }

    fun cachedLiked(song: Song): Boolean? {
        if (song.source != MusicSource.PLUGIN) return favoriteKnowledge.value[song.source]?.lookup(song.platformKey())
        val pluginId = song.pluginId ?: return null
        if (pluginFavoriteOwners[pluginId] != musicPlugins.accountScope(pluginId)) return null
        return song.stableKey in likedKeys.value
    }

    private fun publishFavoriteState(source: MusicSource, state: FavoriteStateLedger) {
        likedKeys.update { current -> replaceSourceLikedKeys(current, source, state.likedKeys()) }
        favoriteKnowledge.update { it + (source to state.visibleSnapshot()) }
    }

    private suspend fun persistFavoriteState(source: MusicSource, state: FavoriteStateLedger) {
        val account = state.token().accountId
        state.confirmed?.let { favoriteSnapshotStore.write(source, account, it) }
    }

    private suspend fun <T> withFavoriteRead(
        source: MusicSource,
        read: suspend (FavoriteStateLedger.ReadLease?) -> T,
    ): T {
        val lease = favoriteStateLock.withLock { favoriteStates[source]?.beginRead() }
        try {
            return read(lease)
        } finally {
            if (lease != null) withContext(NonCancellable) {
                favoriteStateLock.withLock { favoriteStates[source]?.endRead(lease) }
            }
        }
    }

    /** Restores the adjacent page's metadata without starting hidden-page network work. */
    suspend fun restoreCachedPlaylists(source: MusicSource) = withContext(Dispatchers.IO) {
        if (source !in setOf(MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI)) return@withContext
        val owner = metadataOwner(source)
        if (owner.accountId.isBlank()) return@withContext
        playlistLoadLocks.computeIfAbsent(source) { Mutex() }.withLock {
            requireMetadataOwner(owner)
            if (restoredCatalogAccounts[source] == owner.accountId) return@withLock
            restoredCatalogAccounts[source] = owner.accountId
            val disk = playlistCatalogDiskCache.readPlatformSnapshot(source, owner.accountId) ?: return@withLock
            requireMetadataOwner(owner)
            synchronized(metadataGuard) {
                if (metadataOwners[source] != owner) throw CancellationException("Account changed")
                playlistCache.update { it + (source to disk.value) }
                playlistCacheLoadedAt.update { it + (source to disk.updatedAtMs) }
                publishCatalogRefresh(owner, MetadataRefreshState(updatedAtMs = disk.updatedAtMs, isCached = true))
            }
        }
    }

    /** QQ“猜你喜欢”与酷狗“每日推荐”歌曲；只返回歌曲，不混入推荐歌单。 */
    suspend fun loadDailySongs(
        source: MusicSource,
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<Song> = withContext(Dispatchers.IO) {
        require(source in setOf(MusicSource.QQ, MusicSource.KUGOU)) { "${source.displayName}不支持账号日推" }
        val accountId = session(source).first()?.takeIf { it.loggedIn }?.userId.orEmpty()
        val preview = dailyPreviewState(source)
        if (accountId.isBlank()) {
            preview.clear()
            dailySongsCache.update { it - source }
            return@withContext emptyList()
        }
        val token = preview.bind(accountId)
        val targetWindow = currentDailyWindowDate()
        val requestedAt = System.currentTimeMillis()
        val targetWindowKey = targetWindow.toString()
        fun freshCache(): CachedDailySongs? = dailySongsCache.value[source]?.takeIf {
            it.accountId == accountId && it.date == targetWindow && !forceRefresh
        }

        fun publish(cache: CachedDailySongs) = preview.publish(token, cache.date, cache.songs, qualityReady = true)
        freshCache()?.let { publish(it); return@withContext it.songs }
        dailySongLoadLocks.getOrPut(source) { Mutex() }.withLock {
            if (!preview.isCurrent(token) || session(source).first()?.userId != accountId) return@withLock emptyList()
            dailySongsCache.update { all -> all.filter { (provider, value) -> provider != source || value.accountId == accountId } }
            freshCache()?.let { publish(it); return@withLock it.songs }
            var staleFallback: List<Song>? = null
            if (!forceRefresh) {
                if (dailySongsCache.value[source] == null) {
                    readDailySongsFromDisk(source, accountId)?.let { disk ->
                        val windowDate = parseWindowDate(disk.windowDate) ?: return@let
                        staleFallback = disk.songs
                        dailySongsCache.update {
                            it + (source to CachedDailySongs(
                                windowDate,
                                disk.loadedAt,
                                disk.songs,
                                accountId,
                            ))
                        }
                    }
                }
                dailySongsCache.value[source]?.let(::publish)
                dailySongsCache.value[source]?.takeIf { it.date == targetWindow }?.songs?.let { return@withLock it }
                staleFallback = staleFallback ?: dailySongsCache.value[source]?.songs?.takeIf { it.isNotEmpty() }
            }
            if (forceRefresh) {
                dailySongsCache.value[source]?.takeIf { it.date == targetWindow && it.loadedAt >= requestedAt }
                    ?.songs?.let { return@withLock it }
            }

            val songs = runCatching {
                when (source) {
                    MusicSource.QQ -> loadQqDailySongs()
                    MusicSource.KUGOU -> loadKugouDailySongs()
                    else -> emptyList()
                }
            }.getOrElse { throwable ->
                if (throwable is CancellationException) throw throwable
                if (!preview.isCurrent(token) || session(source).first()?.userId != accountId) return@withLock emptyList()
                if (!allowStaleOnFailure) throw throwable
                readDailySongsFromDisk(source, accountId)?.takeIf { it.windowDate == targetWindowKey }?.let { payload ->
                    dailySongsCache.update {
                        it + (source to CachedDailySongs(targetWindow, payload.loadedAt, payload.songs, accountId))
                    }
                    preview.publish(token, targetWindow, payload.songs, qualityReady = true)
                    return@withLock payload.songs
                }
                staleFallback?.takeIf { it.isNotEmpty() }?.let { return@withLock it }
                throw throwable
            }

            currentCoroutineContext().ensureActive()
            if (!preview.isCurrent(token) || session(source).first()?.userId != accountId) return@withLock emptyList()
            val cache = CachedDailySongs(
                date = targetWindow,
                loadedAt = System.currentTimeMillis(),
                songs = songs.map(::sanitizeDailySong),
                accountId = accountId,
            )
            dailySongsCache.update { it + (source to cache) }
            publish(cache)
            writeDailySongsToDisk(source, CachedPlatformDailyPayload(targetWindowKey, cache.loadedAt, cache.songs, accountId))
            songs
        }
    }

    suspend fun toggleLiked(song: Song, currentlyLiked: Boolean, expectedOwner: String? = null): Boolean = withContext(Dispatchers.IO) {
        if (song.source == MusicSource.PLUGIN) return@withContext togglePluginLiked(song, currentlyLiked, expectedOwner)
        val target = !currentlyLiked
        val key = song.platformKey()
        restoreLiked(song.source)
        val requestedMetadataOwner = metadataOwner(song.source)
        val requestedAccount = session(song.source).first()?.userId
        check(expectedOwner == null || (expectedOwner.isNotBlank() && requestedAccount == expectedOwner)) {
            "音乐账号已切换，请重试"
        }
        check(expectedOwner == null || song.source == MusicSource.QQ || song.source == MusicSource.KUGOU) {
            "该来源暂不支持账号隔离的批量写入"
        }
        val requestedState = favoriteStateLock.withLock { favoriteStates[song.source]?.token() }
        favoriteWriteLanes.withLock<Unit>(key) {
            var mutation: FavoriteStateLedger.Mutation? = null
            var legacyMutationStarted = false
            try {
                check(session(song.source).first()?.userId == requestedAccount) { "音乐账号已切换，请重试" }
                val wasKnownLiked = cachedLiked(song)
                val boundCookie = if (song.source == MusicSource.QQ || song.source == MusicSource.KUGOU) {
                    requireCookie(song.source, expectedOwner).also {
                        check(inspectSession(song.source, it).userId == requestedAccount) { "音乐账号已切换，请重试" }
                    }
                } else null
                // Start the optimistic change in the same ordered lane as its official write.
                val change = favoriteStateLock.withLock {
                    check(requestedState == null || favoriteStates[song.source]?.isCurrent(requestedState) == true) {
                        "音乐账号已切换，请重试"
                    }
                    favoriteStates[song.source]?.takeIf { it.token().accountId.isNotBlank() }?.let { state ->
                        state.beginMutation(key, target).also { publishFavoriteState(song.source, state) }
                    }
                }
                mutation = change
                if (change == null) {
                    legacyMutationStarted = true
                    likedKeys.update { if (target) it + key else it - key }
                }
                when (song.source) {
                    MusicSource.SPOTIFY -> spotify.setLiked(song, target)
                    MusicSource.QQ -> qqSetLiked(song, target, checkNotNull(boundCookie))
                    MusicSource.KUGOU -> kugouSetLiked(song, target, checkNotNull(boundCookie))
                    MusicSource.QISHUI -> qishuiSetLiked(song, target)
                    else -> error("${song.source.displayName}不属于平台账号写入")
                }
                var confirmedForAccount = change == null
                if (change != null) withContext(NonCancellable) {
                    favoriteStateLock.withLock {
                        val state = favoriteStates.getValue(song.source)
                        if (session(song.source).first()?.userId == change.read.accountId &&
                            state.finishMutation(change, true, System.currentTimeMillis())) {
                            confirmedForAccount = true
                            favoriteCheckedAt.mark(key)
                            publishFavoriteState(song.source, state)
                            persistFavoriteState(song.source, state)
                        }
                    }
                }
                if (confirmedForAccount && session(song.source).first()?.userId == requestedAccount &&
                    (!target || wasKnownLiked != true)) {
                    dailyHearts.recordConfirmed(song.source.name, requestedAccount.orEmpty(), key, target)
                }
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    val change = mutation
                    if (change != null) favoriteStateLock.withLock {
                        val state = favoriteStates.getValue(song.source)
                        if (session(song.source).first()?.userId == change.read.accountId &&
                            state.finishMutation(change, false, System.currentTimeMillis())) {
                            publishFavoriteState(song.source, state)
                        }
                    } else if (legacyMutationStarted && session(song.source).first()?.userId == requestedAccount) {
                        likedKeys.update { if (currentlyLiked) it + key else it - key }
                    }
                }
                throw error
            }
        }

        if (!metadataOwnerIsCurrent(requestedMetadataOwner) || session(song.source).first()?.userId != requestedAccount) return@withContext target

        val favorite = when (song.source) {
            MusicSource.QQ -> cachedPlaylist(MusicSource.QQ, QQ_FAVORITES_ID)
                ?: loadPlaylists(MusicSource.QQ).firstOrNull(PlatformPlaylist::favorite)
            MusicSource.KUGOU -> cachedPlaylists(MusicSource.KUGOU).firstOrNull(PlatformPlaylist::favorite)
                ?: loadPlaylists(MusicSource.KUGOU).firstOrNull(PlatformPlaylist::favorite)
            else -> null
        }
        favorite?.let { playlist ->
            updateCachedPlaylistSongs(playlist, requestedAccount.orEmpty(), requestedMetadataOwner) { current ->
                if (target) {
                    if (current.any { it.stableKey == song.stableKey }) current else listOf(song) + current
                } else current.filterNot { it.stableKey == song.stableKey }
            }
            _playlistMutations.emit(PlatformPlaylistMutation(song.source, playlist.id))
        }

        // Confirmation remains asynchronous: it can diagnose eventual-consistency failures without
        // keeping the heart button blocked for several full Kugou cloud-list scans.
        if (song.source in setOf(MusicSource.QQ, MusicSource.KUGOU)) {
            verificationScope.launch {
                delay(900)
                val confirmed = runCatching { isLikedOnCloud(song) }.getOrNull()
                if (confirmed != null && confirmed != target) {
                    Log.w("PlatformCloudWrite", "${song.source.name} liked verification pending for ${song.stableKey}")
                }
            }
        }
        target
    }

    suspend fun refreshLiked(song: Song): Boolean = withContext(Dispatchers.IO) {
        if (song.source == MusicSource.PLUGIN) return@withContext refreshPluginLiked(song)
        restoreLiked(song.source)
        val key = song.platformKey()
        favoriteReadLanes.withLock(key) {
            val cached = favoriteStateLock.withLock { cachedLiked(song)?.takeIf { favoriteCheckedAt.isRecent(key) } }
            if (cached != null) return@withLock cached
            val requestedAccount = session(song.source).first()?.userId
            val requestedEpoch = metadataEpochs.value[song.source]
            withFavoriteRead(song.source) { read ->
                val liked = isLikedOnCloud(song)
                currentCoroutineContext().ensureActive()
                favoriteStateLock.withLock {
                    if (session(song.source).first()?.userId != requestedAccount ||
                        metadataEpochs.value[song.source] != requestedEpoch) throw CancellationException("Account changed")
                    val state = favoriteStates[song.source]
                    if (state != null && read != null) {
                        if (requestedAccount.orEmpty() != read.accountId || !state.isCurrent(read)) {
                            throw CancellationException("Account changed")
                        }
                        if (requestedAccount == read.accountId &&
                            state.acceptRead(read, key, liked, System.currentTimeMillis())) {
                            favoriteCheckedAt.mark(key)
                            publishFavoriteState(song.source, state)
                            persistFavoriteState(song.source, state)
                        }
                        state.lookup(key) ?: liked
                    } else {
                        likedKeys.update { if (liked) it + key else it - key }
                        liked
                    }
                }
            }
        }
    }

    private suspend fun togglePluginLiked(song: Song, currentlyLiked: Boolean, expectedOwner: String?): Boolean {
        val pluginId = requireNotNull(song.pluginId) { "歌曲缺少插件来源" }
        val trackId = song.remoteId ?: error("歌曲缺少原始编号")
        musicPlugins.initialize()
        val requestedOwner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
        check(expectedOwner == null || expectedOwner == requestedOwner) { "插件账号已切换，请刷新后重试" }
        return favoriteWriteLanes.withLock(song.stableKey) {
            check(pluginAccountOwner(pluginId) == requestedOwner) { "插件账号已切换，请刷新后重试" }
            val owner = musicPlugins.accountScope(pluginId)
            val target = !currentlyLiked
            val change = PluginFavoriteChange(requestedOwner, song, target)
            val previousChange = favoriteStateLock.withLock {
                check(pluginAccountOwner(pluginId) == requestedOwner) { "插件账号已切换，请刷新后重试" }
                bindPluginFavoritesLocked(pluginId, owner)
                val previous = pluginFavoriteChanges.put(song.stableKey, change)
                likedKeys.update { if (target) it + song.stableKey else it - song.stableKey }
                previous
            }
            try {
                val method = if (song.platformData["pluginKind"] == "episode") "likeEpisode" else "like"
                musicPlugins.call(pluginId, method, buildJsonObject { put("id", trackId); put("on", target) }, expectedAccountScope = owner)
                check(pluginAccountOwner(pluginId) == requestedOwner) { "插件账号已切换，请刷新后重试" }
                dailyHearts.recordConfirmed(song.source.name, requestedOwner, song.stableKey, target)
                target
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    favoriteStateLock.withLock {
                        if (pluginAccountOwner(pluginId) == requestedOwner) {
                            if (previousChange == null) pluginFavoriteChanges.remove(song.stableKey, change)
                            else pluginFavoriteChanges.replace(song.stableKey, change, previousChange)
                            likedKeys.update { if (currentlyLiked) it + song.stableKey else it - song.stableKey }
                        } else {
                            bindPluginFavoritesLocked(pluginId, musicPlugins.accountScope(pluginId))
                        }
                    }
                }
                throw error
            }
        }
    }

    private suspend fun refreshPluginLiked(song: Song): Boolean {
        val pluginId = requireNotNull(song.pluginId) { "歌曲缺少插件来源" }
        val trackId = song.remoteId ?: error("歌曲缺少原始编号")
        musicPlugins.initialize()
        return favoriteWriteLanes.withLock(song.stableKey) {
            val requestedOwner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
            val owner = musicPlugins.accountScope(pluginId)
            favoriteStateLock.withLock { bindPluginFavoritesLocked(pluginId, owner) }
            val result = musicPlugins.call(pluginId, "isLiked", buildJsonObject {
                put("ids", buildJsonArray { add(JsonPrimitive(trackId)) })
            }, expectedAccountScope = owner) as? JsonObject ?: error("插件未返回收藏状态")
            val liked = (result[trackId] as? JsonPrimitive)?.booleanOrNull ?: error("插件未返回这首歌的收藏状态")
            favoriteStateLock.withLock {
                if (pluginAccountOwner(pluginId) != requestedOwner) {
                    bindPluginFavoritesLocked(pluginId, musicPlugins.accountScope(pluginId))
                    error("插件账号已切换，请刷新后重试")
                }
                pluginFavoriteChanges[song.stableKey] = PluginFavoriteChange(requestedOwner, song, liked)
                likedKeys.update { if (liked) it + song.stableKey else it - song.stableKey }
            }
            liked
        }
    }

    private fun bindPluginFavoritesLocked(pluginId: String, owner: String) {
        val previous = pluginFavoriteOwners.put(pluginId, owner)
        if (previous != owner) {
            pluginFavoriteChanges.entries.removeAll { it.value.song.pluginId == pluginId }
            likedKeys.update { keys -> keys.filterNot { it.startsWith("PLUGIN:$pluginId:") }.toSet() }
        }
    }

    private suspend fun isLikedOnCloud(song: Song): Boolean = when (song.source) {
            MusicSource.SPOTIFY -> spotify.isLiked(song)
            MusicSource.QQ -> {
                val cookie = requireCookie(MusicSource.QQ)
                val url = Uri.parse("https://c.y.qq.com/splcloud/fcgi-bin/fcg_musiclist_getmyfav.fcg").buildUpon()
                    .appendQueryParameter("dirid", "201").appendQueryParameter("dirinfo", "1")
                    .appendQueryParameter("g_tk", "5381").appendQueryParameter("format", "json").build().toString()
                val root = getJson(url, cookie, "https://y.qq.com/n/ryqq/playlist")
                checkApiSuccess(root, "QQ 喜欢列表校验失败")
                val payload = root["mapmid"] ?: root.obj("data")?.get("mapmid")
                    ?: error("QQ 喜欢列表响应不完整，保留已有收藏状态")
                check(payload is JsonArray || payload is JsonObject) { "QQ 喜欢列表响应格式异常" }
                sequenceOf(qqSongMid(song), song.remoteId)
                    .mapNotNull { it?.takeIf(String::isNotBlank) }
                    .distinct()
                    .any { jsonContainsExactText(payload, it) }
            }
            MusicSource.KUGOU -> {
                val cookie = requireCookie(MusicSource.KUGOU)
                val favorite = cachedPlaylists(MusicSource.KUGOU).firstOrNull { it.favorite }
                    ?: loadPlaylists(MusicSource.KUGOU).firstOrNull { it.favorite }
                    ?: error("酷狗喜欢歌单尚未加载，保留已有收藏状态")
                kugouFindFileId(favorite.id, song.remoteId.orEmpty(), cookie) != null
            }
            MusicSource.QISHUI -> {
                val cookie = requireCookie(MusicSource.QISHUI)
                val root = qishuiGet("/luna/pc/me/collection/mixed", mapOf("cursor" to "", "count" to "100"), cookie)
                jsonContainsExactText(root, song.remoteId.orEmpty())
            }
            else -> false
        }

    fun cachedPlaylist(source: MusicSource, playlistId: String): PlatformPlaylist? =
        cachedPlaylists(source).firstOrNull { it.id == playlistId }

    fun peekCachedPlaylistSongs(source: MusicSource, playlistId: String): Pair<PlatformPlaylist, List<Song>>? {
        val key = "${source.name}:$playlistId"
        val cached = playlistSongsCache.get(key) ?: return null
        if (source == MusicSource.PLUGIN) {
            val owner = cachedPlaylist(source, playlistId)?.platformData?.get("pluginId")?.let(::pluginAccountOwner)
                ?: pluginPlaylistOwners[playlistId]
            return cached.takeIf { owner != null && it.accountId == owner }?.value
        }
        return cached.value
    }

    fun cachedPlaylists(source: MusicSource): List<PlatformPlaylist> = playlistCache.value[source].orEmpty().filter { playlist ->
        source != MusicSource.PLUGIN || playlist.platformData["pluginId"]?.let { pluginId ->
            pluginPlaylistOwners[playlist.id] == pluginAccountOwner(pluginId)
        } == true
    }

    suspend fun loadCollectionPage(source: MusicSource, artists: Boolean, offset: Int,
        expectedOwner: String? = null): com.songguomusic.app.data.model.AccountCollectionPage {
        val before = session(source).first()?.takeIf { it.loggedIn } ?: error("请先登录${source.displayName}")
        check(expectedOwner == null || (expectedOwner.isNotBlank() && before.userId == expectedOwner)) {
            "音乐账号已变化，请重新读取"
        }
        val cookie = requireCookie(source, expectedOwner ?: before.userId)
        val result = when {
            source == MusicSource.QQ -> {
                val values = cookieMap(cookie)
                val euin = listOf("encryptUin", "euin", "wxuin").firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }
                    ?: run {
                        val url = "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?cid=205360838&userid=${qqUin(cookie)}&reqfrom=1&format=json"
                        val profile = getReadJson(url, cookie, "https://y.qq.com/")
                        findText(profile, setOf("encrypt_uin", "encryptUin", "EncryptedUin", "encryptuin"))
                    } ?: error("QQ 账号缺少收藏目录标识，请重新登录")
                val authKey = listOf("qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey")
                    .firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }.orEmpty()
                val payload = buildJsonObject {
                    put("comm", buildJsonObject { put("ct", 24); put("cv", 0); put("uin", qqUin(cookie)); put("authst", authKey) })
                    put("req", buildJsonObject {
                        put("module", if (artists) "music.concern.RelationList" else "music.musicasset.AlbumFavRead")
                        put("method", if (artists) "GetFollowSingerList" else "CgiGetAlbumFavInfo")
                        put("param", buildJsonObject {
                            put(if (artists) "HostUin" else "euin", euin)
                            put(if (artists) "From" else "offset", offset)
                            put(if (artists) "Size" else "size", 100)
                        })
                    })
                }
                val raw = executeReadJson(Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
                    .post(payload.toString().toRequestBody(JSON)).header("Cookie", cookie)
                    .header("Referer", "https://y.qq.com/").header("User-Agent", QQ_PC_UA).build())
                var page = parseQqCollection(raw, artists, offset)
                if (expectedOwner != null && !artists) {
                    check(raw.firstLong("code") == 0L) { "QQ 音乐专辑目录读取未确认" }
                    val data = raw.obj("req")?.obj("data") ?: error("QQ 音乐专辑目录响应不完整")
                    val rows = data.array("v_list") ?: error("QQ 音乐专辑目录响应不完整")
                    check(rows.all { row -> (row as? JsonObject)?.firstText("mid", "albumMid")
                        ?.let { validCatalogId(MusicSource.QQ, it) } == true }) {
                        "QQ 音乐专辑目录包含未识别的专辑，暂时无法确认收藏状态"
                    }
                    val flags = listOf("HasMore", "hasmore").filter(data::containsKey)
                    check(flags.all { (data[it] as? JsonPrimitive)?.contentOrNull in setOf("true", "false", "1", "0") }) {
                        "QQ 音乐专辑目录分页无法确认"
                    }
                    check(flags.map { (data[it] as? JsonPrimitive)?.contentOrNull in setOf("true", "1") }.distinct().size <= 1) {
                        "QQ 音乐专辑目录分页标记不一致"
                    }
                    val more = data.firstText("HasMore", "hasmore")
                    check(rows.isNotEmpty() || more !in setOf("true", "1")) { "QQ 音乐专辑目录分页不完整" }
                    if (more == null) {
                        val total = data.firstLong("total")?.takeIf { it >= 0L }
                            ?: error("QQ 音乐未返回完整专辑分页依据，暂时无法确认收藏状态")
                        val end = offset.toLong() + rows.size
                        check(rows.isNotEmpty() || end >= total) { "QQ 音乐专辑目录分页不完整" }
                        check(end <= Int.MAX_VALUE) { "QQ 音乐专辑目录分页超出支持范围" }
                        page = page.copy(nextOffset = end.toInt().takeIf { end < total })
                    }
                }
                page
            }
            source == MusicSource.KUGOU && !artists -> {
                val raw = loadKugouCatalogRoot(cookie, offset / 50 + 1, readOnly = true)
                if (expectedOwner != null) requireKugouAlbumCatalogShape(raw)
                parseKugouCollectedAlbums(raw, offset)
            }
            source == MusicSource.KUGOU && artists -> {
                val auth = kugouAuth(cookie)
                val plain = buildJsonObject { put("clienttime", System.currentTimeMillis() / 1000); put("token", auth.token) }.toString().toByteArray()
                check(plain.size <= 128) { "酷狗登录信息格式暂不支持" }
                // The account transport uses the Lite app id; its relation API must use the matching public key.
                val encrypted = Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, KUGOU_DELETE_PUBLIC_KEY) }
                    .doFinal(plain.copyOf(128)).joinToString("") { "%02X".format(it.toInt() and 255) }
                val body = buildJsonObject {
                    put("merge", 2); put("need_iden_type", 1); put("ext_params", "k_pic,jumptype,singerid,score")
                    put("userid", auth.userId); put("type", 0); put("id_type", 0); put("p", encrypted)
                }
                parseKugouFollowedArtists(kugouAndroidPost("https://gateway.kugou.com/v4/follow_list",
                    "relationuser.kugou.com", body, cookie, extraParams = mapOf("plat" to "1"), failureMessage = "酷狗关注歌手读取失败", readOnly = true))
            }
            else -> error("${source.displayName}暂未接入${if (artists) "关注歌手" else "收藏专辑"}同步")
        }
        currentCoroutineContext().ensureActive()
        check(session(source).first()?.takeIf { it.loggedIn }?.userId == before.userId) { "账号已变化，请刷新" }
        return result
    }

    /** Only a complete, structurally recognised cloud list can prove absence of an album. */
    private fun requireKugouAlbumCatalogShape(root: JsonObject) {
        val data = root.obj("data") ?: root
        val info = data.obj("info") ?: data
        val containers = listOf(info, data).distinct()
        check(containers.any { value -> listOf("info", "collect", "love", "self", "list")
            .any { value[it] is JsonArray } }) { "酷狗专辑目录响应不完整，暂时无法确认收藏状态" }
        check(containers.flatMap { value -> listOf("info", "collect", "love", "self", "list")
            .mapNotNull { value[it] as? JsonArray } }.all { array -> array.all { it is JsonObject } }) {
            "酷狗专辑目录存在无法识别的条目，暂时无法确认收藏状态"
        }
        val rows = extractKugouPlaylistRows(root)
        check(rows.all { it.item.firstLong("source") in setOf(0L, 1L, 2L) }) {
            "酷狗目录包含无法识别的来源，暂时无法确认收藏状态"
        }
        check(rows.filter { isKugouAlbumCollection(it.item) }.all { row ->
            row.item.firstText("musiclib_id")?.let { validCatalogId(MusicSource.KUGOU, it) } == true
        }) { "酷狗专辑目录包含未识别的专辑，暂时无法确认收藏状态" }
    }

    /** Desired album state only. The facade supplies a verified native identity and real owner. */
    internal suspend fun setAlbumCollected(album: CatalogAlbum, desired: Boolean, expectedOwner: String) {
        require(album.source in setOf(MusicSource.QQ, MusicSource.KUGOU) && expectedOwner.isNotBlank()) {
            "该音源暂不支持专辑收藏"
        }
        val before = session(album.source).first()?.takeIf { it.loggedIn && it.userId == expectedOwner }
            ?: error("音乐账号已变化，请重新读取收藏状态")
        val cookie = requireCookie(album.source, expectedOwner)
        if (album.source == MusicSource.QQ) {
            val numericId = (album.secondaryId ?: album.id.takeIf { it.all(Char::isDigit) })
                ?.toLongOrNull()?.takeIf { it > 0L } ?: error("这张 QQ 专辑缺少真实平台数字标识")
            check(qqUin(cookie) == expectedOwner) { "QQ 音乐账号已变化，请重新读取" }
            val values = cookieMap(cookie)
            val authKey = listOf("qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey")
                .firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }
                ?: error("QQ 音乐登录已失效，请重新登录")
            val payload = buildJsonObject {
                put("comm", buildJsonObject { put("ct", 24); put("cv", 0); put("uin", qqUin(cookie)); put("authst", authKey) })
                put("req", buildJsonObject {
                    put("module", "music.musicasset.AlbumFavWrite")
                    put("method", if (desired) "FavAlbum" else "CancelFavAlbum")
                    put("param", buildJsonObject { put("v_albumId", buildJsonArray { add(JsonPrimitive(numericId)) }) })
                })
            }
            check(session(album.source).first()?.takeIf { it.loggedIn }?.userId == before.userId) { "音乐账号已变化" }
            val raw = executeAlbumCollectionWrite(Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
                .post(payload.toString().toRequestBody(JSON)).header("Cookie", cookie)
                .header("Referer", "https://y.qq.com/").header("User-Agent", QQ_PC_UA).build())
            val response = raw.obj("req")
            val data = response?.obj("data")
            check(raw.firstLong("code") == 0L && response?.firstLong("code") == 0L && data != null &&
                data.firstLong("result") == 0L && (!data.containsKey("code") || data.firstLong("code") == 0L) &&
                (data["v_failedAlbumId"] as? JsonArray)?.isEmpty() == true) {
                "QQ 音乐未明确确认专辑收藏操作，请先重新读取状态"
            }
        } else {
            require(validCatalogId(MusicSource.KUGOU, album.id)) { "酷狗专辑标识无效" }
            val auth = kugouAuth(cookie)
            check(auth.userId == expectedOwner) { "酷狗音乐账号已变化" }
            if (desired) {
                val metadata = kugouAndroidPost("https://gateway.kugou.com/kmr/v2/albums", "openapi.kugou.com",
                    buildJsonObject {
                        put("data", buildJsonArray { add(buildJsonObject { put("album_id", album.id) }) })
                        put("is_buy", 0)
                        put("fields", "album_id,album_name,authors,author_name")
                    }, cookie, extraHeaders = mapOf("kg-tid" to "255"), failureMessage = "酷狗专辑资料读取失败")
                val rawData = metadata["data"]
                val candidates = (rawData as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: (rawData as? JsonObject)?.let { data ->
                        (data.array("albums") ?: data.array("list") ?: data.array("info"))
                            ?.mapNotNull { it as? JsonObject } ?: listOfNotNull(data.obj("album") ?: data)
                    }.orEmpty()
                val target = candidates.singleOrNull { it.firstText("album_id", "AlbumID", "albumId") == album.id }
                    ?: error("酷狗未返回匹配的专辑资料，未提交收藏")
                val firstAuthor = target.array("authors")?.firstOrNull()?.let { it as? JsonObject }
                    ?.let { it.obj("base") ?: it }
                val creator = (target.firstText("list_create_userid", "create_userid", "author_id", "authorId", "userid")
                    ?: firstAuthor?.firstText("author_id", "authorId", "id"))
                    ?.toLongOrNull()?.takeIf { it > 0L } ?: error("酷狗专辑缺少平台收藏所需的作者标识，未提交收藏")
                val name = target.firstText("name", "album_name", "AlbumName")?.takeIf(String::isNotBlank)
                    ?: error("酷狗专辑资料不完整，未提交收藏")
                requireCookie(MusicSource.KUGOU, expectedOwner)
                check(session(album.source).first()?.takeIf { it.loggedIn }?.userId == before.userId) { "音乐账号已变化" }
                val response = kugouAndroidPost("https://gateway.kugou.com/cloudlist.service/v5/add_list", null,
                    buildJsonObject {
                        put("userid", auth.userId); put("token", auth.token); put("total_ver", 0)
                        put("name", name); put("type", 1); put("source", 2); put("is_pri", 0)
                        put("list_create_userid", creator.toString()); put("list_create_listid", album.id)
                        put("list_create_gid", ""); put("from_shupinmv", 0)
                    }, cookie, failureMessage = "酷狗专辑收藏未确认", requestClient = albumCollectionWriteClient)
                requireKugouAlbumMutationAck(response)
                check(findLong(response, setOf("listid", "list_id", "listId"))
                    ?.let { it > 0L } == true) { "酷狗未返回明确的专辑收藏确认，请先重新读取状态" }
            } else {
                var page = 1
                var matched: JsonObject? = null
                while (true) {
                    check(page <= 400) { "酷狗目录较大，暂时无法确认取消收藏目标" }
                    check(session(album.source).first()?.takeIf { it.loggedIn }?.userId == before.userId) { "音乐账号已变化" }
                    val root = loadKugouCatalogRoot(cookie, page)
                    requireKugouAlbumCatalogShape(root)
                    val rows = extractKugouPlaylistRows(root)
                    val found = rows.filter { isKugouAlbumCollection(it.item) && it.item.firstText("musiclib_id") == album.id }
                    check(found.size <= 1) { "酷狗目录返回重复专辑，请先重新读取状态" }
                    if (found.isNotEmpty()) { matched = found.single().item; break }
                    if (rows.size < 50) break
                    page++
                }
                // An authoritative complete absence is already the requested false state.
                if (matched != null) {
                    val listId = matched.firstLong("listid", "list_id")?.takeIf { it > 0L }
                        ?: error("酷狗专辑收藏缺少云端目录标识，未提交取消")
                    requireCookie(MusicSource.KUGOU, expectedOwner)
                    check(session(album.source).first()?.takeIf { it.loggedIn }?.userId == before.userId) { "音乐账号已变化" }
                    deleteKugouCloudList(listId, cookie, albumCollection = true)
                }
            }
        }
        check(session(album.source).first()?.takeIf { it.loggedIn }?.userId == before.userId) {
            "音乐账号已变化，请重新读取收藏状态"
        }
    }

    private suspend fun executeAlbumCollectionWrite(request: Request): JsonObject = withContext(Dispatchers.IO) {
        val body = request.body ?: error("专辑收藏请求不完整")
        val once = request.newBuilder().post(albumCollectionOneShotBody(body)).build()
        albumCollectionWriteClient.newCall(once).execute().use { response ->
            check(response.isSuccessful) { "平台未确认专辑收藏操作，请先重新读取状态" }
            val text = response.body?.string() ?: error("平台未返回专辑收藏确认")
            (runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject)
                ?: error("平台未返回明确的专辑收藏确认")
        }
    }

    private fun albumCollectionOneShotBody(body: okhttp3.RequestBody) = object : okhttp3.RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
    }

    private fun requireKugouAlbumMutationAck(root: JsonObject) {
        val containers = listOfNotNull(root, root.obj("data"))
        val statuses = containers.filter { it.containsKey("status") }.map { value -> value.firstLong("status") ?: Long.MIN_VALUE }
        val errors = containers.flatMap { value -> listOf("error_code", "errcode", "errorCode")
            .filter { value[it] != null }.map { key -> value.firstLong(key) ?: Long.MIN_VALUE } }
        check(statuses.isNotEmpty() && statuses.all { it == 1L || it == 200L } && errors.all { it == 0L }) {
            "酷狗未明确确认专辑收藏操作，请先重新读取状态"
        }
    }

    suspend fun loadPlaylists(
        source: MusicSource,
        forceRefresh: Boolean = false,
        pluginId: String? = null,
        allowStaleOnFailure: Boolean = !forceRefresh,
    ): List<PlatformPlaylist> = withContext(Dispatchers.IO) {
        if (source == MusicSource.PLUGIN) {
            musicPlugins.initialize()
            val selectedId = pluginId ?: pluginApp.activeSource.value?.id ?: error("请先选择插件音源")
            val pluginSource = pluginApp.source(selectedId)
            val owner = pluginAccountOwner(selectedId) ?: error("请先启用该音源")
            val snapshot = pluginApp.playlistDirectorySnapshot(pluginSource, forceRefresh)
            val loaded = snapshot.value
            currentCoroutineContext().ensureActive()
            check(pluginAccountOwner(selectedId) == owner) { "插件账号已切换，请刷新后重试" }
            return@withContext synchronized(metadataGuard) {
                if (pluginAccountOwner(selectedId) != owner) throw CancellationException("Plugin account changed")
                val newer = pluginCatalogStamps[selectedId]?.takeIf { it.first == owner && it.second > snapshot.updatedAtMs }
                if (newer != null) playlistCache.value[source].orEmpty().filter { it.platformData["pluginId"] == selectedId }
                else {
                    pluginCatalogStamps.remove(selectedId)
                    pluginCatalogStamps[selectedId] = owner to snapshot.updatedAtMs
                    while (pluginCatalogStamps.size > 24) pluginCatalogStamps.remove(pluginCatalogStamps.keys.first())
                    loaded.forEach { pluginPlaylistOwners[it.id] = owner }
                    playlistCache.update { all -> all + (source to (all[source].orEmpty()
                        .filterNot { it.platformData["pluginId"] == selectedId } + loaded)) }
                    loaded
                }
            }
        }
        val loadRevision = playlistLoadRevisions.computeIfAbsent(source) { AtomicLong() }
        val requestedRevision = loadRevision.get()
        val owner = metadataOwner(source)
        restoreCachedPlaylists(source)
        requireMetadataOwner(owner)
        val retained = retainedCatalog(owner)
        if (!forceRefresh && retained != null) {
            val state = catalogRefresh.value[source]?.takeIf { it.owner == owner }?.state ?: MetadataRefreshState()
            publishCatalogRefresh(owner, state.copy(updatedAtMs = retained.updatedAtMs, isCached = true))
            if (!retained.isFresh()) refreshPlaylistsInBackground(source)
            return@withContext retained.value
        }
        try {
            catalogReads.read(owner) {
                playlistLoadLocks.computeIfAbsent(source) { Mutex() }.withLock {
                    requireMetadataOwner(owner)
                    val previous = retainedCatalog(owner)
                    if (previous != null && (!forceRefresh && previous.isFresh() ||
                            forceRefresh && loadRevision.get() != requestedRevision)) return@withLock previous.value
                    publishCatalogRefresh(owner, MetadataRefreshState(isRefreshing = true,
                        updatedAtMs = previous?.updatedAtMs, isCached = previous != null))
                    try {
                        val loaded = when (source) {
                            MusicSource.SPOTIFY -> spotify.loadPlaylists().map {
                                PlatformPlaylist(source, it.id, it.name, it.trackCount, it.artworkUrl, it.writable)
                            }
                            MusicSource.QQ -> loadQqPlaylists()
                            MusicSource.KUGOU -> loadKugouPlaylists()
                            MusicSource.QISHUI -> loadQishuiPlaylists()
                            else -> emptyList()
                        }
                        check(loaded.all { it.source == source && it.id.isNotBlank() && it.trackCount >= 0 }) {
                            "平台歌单目录响应不完整"
                        }
                        requireMetadataOwner(owner)
                        val updatedAt = System.currentTimeMillis()
                        synchronized(metadataGuard) {
                            if (metadataOwners[source] != owner) throw CancellationException("Account changed")
                            playlistCache.update { it + (source to loaded) }
                            playlistCacheLoadedAt.update { it + (source to updatedAt) }
                            loadRevision.incrementAndGet()
                            publishCatalogRefresh(owner, MetadataRefreshState(updatedAtMs = updatedAt))
                            if (owner.accountId.isNotBlank()) restoredCatalogAccounts[source] = owner.accountId
                        }
                        playlistCatalogDiskCache.writePlatform(source, owner.accountId, loaded, updatedAt,
                            commit = { replace -> commitMetadata(owner, replace) }) {
                            metadataOwnerIsCurrent(owner)
                        }
                        requireMetadataOwner(owner)
                        loaded
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        requireMetadataOwner(owner)
                        val fallback = retainedCatalog(owner)
                        publishCatalogRefresh(owner, MetadataRefreshState(updatedAtMs = fallback?.updatedAtMs,
                            isCached = fallback != null, errorMessage = error.message ?: "歌单刷新失败"))
                        throw error
                    }
                }
            }.also { requireMetadataOwner(owner) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireMetadataOwner(owner)
            if (allowStaleOnFailure && isTransientMetadataFailure(error)) {
                retainedCatalog(owner)?.let { return@withContext it.value }
            }
            throw error
        }
    }

    /** Creates a cloud playlist for providers whose account write protocol is verified. */
    suspend fun createPlaylist(source: MusicSource, name: String, onCreated: (PlatformPlaylist) -> Unit = {}): List<PlatformPlaylist> =
        withContext(Dispatchers.IO) {
            val normalizedName = name.trim()
            require(normalizedName.isNotEmpty()) { "歌单名称不能为空" }
            if (source == MusicSource.PLUGIN) {
                musicPlugins.initialize()
                val selected = pluginApp.activeSource.value ?: error("请先选择插件音源")
                val owner = pluginAccountOwner(selected.id) ?: error("请先启用该音源")
                val created = pluginApp.createPlaylist(selected.id, normalizedName, expectedScope = selected.scope)
                check(pluginAccountOwner(selected.id) == owner) { "插件账号已切换，请刷新后重试" }
                pluginPlaylistOwners[created.id] = owner
                onCreated(created)
                val loaded = loadPlaylists(source, forceRefresh = true, pluginId = selected.id)
                if (loaded.any { it.id == created.id }) return@withContext loaded
                val merged = listOf(created) + loaded
                playlistCache.update { all -> all + (source to (all[source].orEmpty()
                    .filterNot { it.platformData["pluginId"] == selected.id } + merged)) }
                return@withContext merged
            }
            require(source in setOf(MusicSource.QQ, MusicSource.KUGOU)) {
                "${source.displayName}暂不支持在应用内创建歌单"
            }
            val owner = metadataOwner(source)
            val accountId = owner.accountId
            // Kugou can acknowledge creation without a list id. Establish the server's current
            // ids before writing so a pre-existing, same-named playlist cannot be mistaken for it.
            val before = if (source == MusicSource.KUGOU) loadPlaylists(source, forceRefresh = true)
                else playlistCache.value[source].orEmpty()
            val beforeIds = before.mapTo(mutableSetOf(), PlatformPlaylist::id)
            requireMetadataOwner(owner)
            val created = when (source) {
                MusicSource.QQ -> qqCreatePlaylist(normalizedName)
                MusicSource.KUGOU -> kugouCreatePlaylist(normalizedName)
                else -> null
            }
            requireMetadataOwner(owner)
            created?.let(onCreated)

            // Re-read the official catalogue, but retain the confirmed mutation response when the
            // provider's catalogue is eventually consistent and has not exposed the new row yet.
            var refreshed = try {
                loadPlaylists(source, forceRefresh = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            requireMetadataOwner(owner)
            fun confirmedFromCatalog(): PlatformPlaylist? = refreshed?.filter { playlist ->
                playlist.owned && playlist.id !in beforeIds && playlist.name.trim() == normalizedName
            }?.singleOrNull()
            var confirmedCreated = created ?: confirmedFromCatalog()
            if (source == MusicSource.KUGOU && confirmedCreated == null) {
                // Some Kugou responses acknowledge the write without returning listid. Give its
                // eventually-consistent catalogue one brief second chance, then require proof of
                // the new row instead of showing a false success message.
                delay(650)
                refreshed = try {
                    loadPlaylists(source, forceRefresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    refreshed
                }
                requireMetadataOwner(owner)
                confirmedCreated = confirmedFromCatalog()
            }
            check(confirmedCreated != null) {
                "${source.displayName}已响应创建请求，但新歌单尚未同步，请稍后刷新确认"
            }
            val confirmed = checkNotNull(confirmedCreated)
            if (created == null) onCreated(confirmed)
            requireMetadataOwner(owner)

            playlistLoadLocks.computeIfAbsent(source) { Mutex() }.withLock {
                requireMetadataOwner(owner)
                val previous = retainedCatalog(owner)
                val base = if (refreshed != null) playlistCache.value[source].orEmpty() else previous?.value.orEmpty()
                val merged = if (base.any { it.id == confirmed.id }) {
                    base
                } else {
                    val favoriteIndex = base.indexOfFirst(PlatformPlaylist::favorite)
                    if (favoriteIndex >= 0) {
                        buildList(base.size + 1) {
                            addAll(base.subList(0, favoriteIndex + 1))
                            add(confirmed)
                            addAll(base.subList(favoriteIndex + 1, base.size))
                        }
                    } else {
                        listOf(confirmed) + base
                    }
                }
                val updatedAt = if (refreshed != null) playlistCacheLoadedAt.value[source] ?: System.currentTimeMillis()
                    else previous?.updatedAtMs ?: (System.currentTimeMillis() - PLAYLIST_CACHE_MS)
                synchronized(metadataGuard) {
                    if (metadataOwners[source] != owner) throw CancellationException("Account changed")
                    playlistCache.update { it + (source to merged) }
                    playlistCacheLoadedAt.update { it + (source to updatedAt) }
                    val state = catalogRefresh.value[source]?.takeIf { it.owner == owner }?.state ?: MetadataRefreshState()
                    publishCatalogRefresh(owner, state.copy(updatedAtMs = updatedAt, isCached = refreshed == null))
                }
                playlistCatalogDiskCache.writePlatform(source, accountId, merged, updatedAt,
                    commit = { replace -> commitMetadata(owner, replace) }) { metadataOwnerIsCurrent(owner) }
                requireMetadataOwner(owner)
                merged
            }
        }

    /** Deletes a verified cloud playlist without reusing song-level mutation notifications. */
    suspend fun deletePlaylist(
        source: MusicSource,
        playlistId: String,
        expectedOwner: String? = null,
    ): List<PlatformPlaylist> = withContext(Dispatchers.IO) {
        if (source == MusicSource.PLUGIN) {
            val target = playlistMetadata(source, playlistId, forceRefresh = true)
            val pluginId = target.platformData["pluginId"] ?: error("插件歌单来源无效")
            val owner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
            check(expectedOwner == null || expectedOwner == owner) { "插件账号已切换，请刷新后重试" }
            pluginApp.deletePlaylist(target)
            check(pluginAccountOwner(pluginId) == owner) { "插件账号已切换，请刷新后重试" }
            invalidatePlaylistSongs(source, playlistId)
            pluginPlaylistOwners.remove(playlistId)
            playlistCache.update { all -> all + (source to all[source].orEmpty().filterNot { it.id == playlistId }) }
            _playlistMutations.emit(PlatformPlaylistMutation(source, playlistId))
            return@withContext loadPlaylists(source, forceRefresh = true, pluginId = pluginId)
        }
        require(source in setOf(MusicSource.QQ, MusicSource.KUGOU)) {
            "${source.displayName}暂不支持在应用内删除歌单"
        }
        require(playlistId.isNotBlank()) { "歌单 ID 无效" }
        val requestedOwner = expectedOwner ?: session(source).first()?.userId.orEmpty()
        check(requestedOwner.isNotBlank() && session(source).first()?.userId == requestedOwner) { "音乐账号已切换，请重试" }
        val owner = metadataOwner(source)
        check(owner.accountId == requestedOwner) { "音乐账号已切换，请重试" }

        // Re-read the provider catalogue before a destructive write. This prevents a stale detail
        // model (or Qishui's permissive legacy defaults) from bypassing ownership checks.
        loadPlaylists(source, forceRefresh = true)
        requireMetadataOwner(owner)
        val lock = playlistLoadLocks.computeIfAbsent(source) { Mutex() }
        lock.withLock {
            requireMetadataOwner(owner)
            val target = playlistCache.value[source].orEmpty().firstOrNull { it.id == playlistId }
                ?: error("未找到该${source.displayName}歌单，请刷新后重试")
            check(target.owned && target.writable) { "只能删除自己创建的${source.displayName}歌单" }
            check(!target.favorite) { "系统喜欢歌单不能删除" }
            check(session(source).first()?.userId == requestedOwner) { "音乐账号已切换，请重试" }
            val boundCookie = requireCookie(source, requestedOwner)

            when (source) {
                MusicSource.QQ -> qqDeletePlaylist(target, boundCookie)
                MusicSource.KUGOU -> kugouDeletePlaylist(target, boundCookie)
                else -> error("${source.displayName}暂不支持在应用内删除歌单")
            }
            requireMetadataOwner(owner)

            // The provider has acknowledged the destructive write. Only now mutate memory/disk;
            // failures above leave every cache untouched.
            val updatedAt = System.currentTimeMillis()
            val remaining = synchronized(metadataGuard) {
                if (metadataOwners[source] != owner) throw CancellationException("Account changed")
                playlistCache.value[source].orEmpty().filterNot { it.id == playlistId }.also { value ->
                    playlistCache.update { it + (source to value) }
                    playlistCacheLoadedAt.update { it + (source to updatedAt) }
                    publishCatalogRefresh(owner, MetadataRefreshState(updatedAtMs = updatedAt))
                }
            }
            invalidatePlaylistSongs(source, playlistId)
            catalogReads.invalidate { it.source == source }
            playlistDiskCache.remove(source, requestedOwner, playlistId)
            playlistCatalogDiskCache.writePlatform(source, requestedOwner, remaining, updatedAt,
                commit = { replace -> commitMetadata(owner, replace) }) { metadataOwnerIsCurrent(owner) }
            requireMetadataOwner(owner)
            remaining
        }
    }

    private fun refreshPlaylistsInBackground(source: MusicSource) {
        verificationScope.launch {
            try {
                loadPlaylists(source, forceRefresh = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Existing metadata and the refresh error remain available independently.
            }
        }
    }

    private suspend fun <T> withPlaylistSongLock(key: String, block: suspend (AtomicLong) -> T): T =
        playlistSongLanes.withLane(key) { lane ->
            lane.mutex.withLock { block(lane.revision) }
        }

    /** 加载平台账号歌单的完整歌曲列表；歌单来源与返回歌曲来源始终一致。 */
    suspend fun loadPlaylistSongs(
        playlist: PlatformPlaylist,
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = !forceRefresh,
    ): Pair<PlatformPlaylist, List<Song>> = withContext(Dispatchers.IO) {
        if (playlist.source == MusicSource.PLUGIN) return@withContext loadPluginPlaylistSongs(playlist, forceRefresh)
        val requestedNetworkRevision = songNetworkRevision.get()
        val owner = metadataOwner(playlist.source)
        val cacheKey = "${playlist.source.name}:${playlist.id}"
        val collectionNeedsMetadata = playlist.source == MusicSource.KUGOU &&
            playlist.platformData["global_collection_id"].orEmpty().startsWith("collection_")
        var cached = retainedSongs(owner, playlist.id)
        if (cached == null) {
            cached = withPlaylistSongLock(cacheKey) { loadRevision ->
                requireMetadataOwner(owner)
                val requestedRevision = loadRevision.get()
                retainedSongs(owner, playlist.id) ?: playlistDiskCache.readSnapshot(
                    playlist.source, owner.accountId, playlist.id)?.takeIf {
                    !collectionNeedsMetadata || it.value.platformMeta != null
                }?.let { disk ->
                    requireMetadataOwner(owner)
                    val metadata = disk.value.platformMeta ?: playlist.copy(trackCount = disk.value.songs.size)
                    val restored = CachedPlatformSongs(disk.updatedAtMs, metadata to disk.value.songs, owner.accountId)
                    synchronized(metadataGuard) {
                        if (metadataOwners[owner.source] != owner) throw CancellationException("Account changed")
                        if (loadRevision.get() != requestedRevision) throw CancellationException("Playlist changed")
                        playlistSongsCache.update { it + (cacheKey to restored) }
                        publishSongRefresh(owner, playlist.id, MetadataRefreshState(updatedAtMs = disk.updatedAtMs, isCached = true))
                    }
                    restored
                }
            }
        }
        requireMetadataOwner(owner)
        if (!forceRefresh && cached != null) {
            val state = songRefresh.value[cacheKey]?.takeIf { it.owner == owner }?.state ?: MetadataRefreshState()
            publishSongRefresh(owner, playlist.id, state.copy(updatedAtMs = cached.loadedAt, isCached = true))
            if (!MetadataSnapshot(cached.value, cached.loadedAt).isFresh()) {
                verificationScope.launch {
                    try {
                        loadPlaylistSongs(playlist, forceRefresh = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The retained rows and refresh error remain observable.
                    }
                }
            }
            return@withContext cached.value
        }
        try {
            songReads.read(PlaylistReadKey(owner, playlist.id)) {
                // The producer outlives individual callers of songReads.read.
                withPlaylistSongLock(cacheKey) { loadRevision ->
                    requireMetadataOwner(owner)
                    val requestedRevision = loadRevision.get()
                    val previous = retainedSongs(owner, playlist.id)
                    if (previous != null && (!forceRefresh && MetadataSnapshot(previous.value, previous.loadedAt).isFresh() ||
                            forceRefresh && previous.networkReadRevision > requestedNetworkRevision)) return@withPlaylistSongLock previous.value
                    publishSongRefresh(owner, playlist.id, MetadataRefreshState(isRefreshing = true,
                        updatedAtMs = previous?.loadedAt, isCached = previous != null))
                    try {
                        if (playlist.favorite) restoreLiked(playlist.source)
                        val result = withFavoriteRead(playlist.source) { favoriteRead ->
                            val loaded = when (playlist.source) {
                                MusicSource.QQ -> loadQqPlaylistSongs(playlist)
                                MusicSource.KUGOU -> loadKugouPlaylistSongs(playlist)
                                else -> error("${playlist.source.displayName}暂不支持在应用内查看歌单")
                            }
                            requireMetadataOwner(owner)
                            if (loadRevision.get() != requestedRevision) throw CancellationException("Playlist changed")
                            check(loaded.second.all { it.source == playlist.source }) { "平台返回了其他来源的歌曲" }
                            // Playable rows supply positive evidence; confirmed negatives and newer
                            // mutations remain authoritative.
                            if (loaded.first.favorite && favoriteRead != null) {
                                val favoriteKeys = loaded.second.mapTo(mutableSetOf()) { it.platformKey() }
                                favoriteStateLock.withLock {
                                    val state = favoriteStates.getValue(playlist.source)
                                    if (session(playlist.source).first()?.userId == favoriteRead.accountId &&
                                        state.acceptList(favoriteRead, favoriteKeys, complete = false, System.currentTimeMillis())) {
                                        publishFavoriteState(playlist.source, state)
                                        persistFavoriteState(playlist.source, state)
                                    }
                                }
                            }
                            loaded
                        }
                        requireMetadataOwner(owner)
                        val updatedAt = System.currentTimeMillis()
                        val committedRevision = synchronized(metadataGuard) {
                            if (metadataOwners[owner.source] != owner || loadRevision.get() != requestedRevision) {
                                throw CancellationException("Playlist changed")
                            }
                            playlistSongsCache.update { it + (cacheKey to CachedPlatformSongs(updatedAt, result,
                                owner.accountId, songNetworkRevision.incrementAndGet())) }
                            publishSongRefresh(owner, playlist.id, MetadataRefreshState(updatedAtMs = updatedAt))
                            loadRevision.incrementAndGet()
                        }
                        playlistDiskCache.write(playlist.source, owner.accountId, playlist.id, result.second, updatedAt, platformMeta = result.first,
                            commit = { replace -> commitMetadata(owner, replace) { loadRevision.get() == committedRevision } }) {
                            metadataOwnerIsCurrent(owner) && loadRevision.get() == committedRevision
                        }
                        requireMetadataOwner(owner)
                        result
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        requireMetadataOwner(owner)
                        val fallback = retainedSongs(owner, playlist.id)
                        publishSongRefresh(owner, playlist.id, MetadataRefreshState(updatedAtMs = fallback?.loadedAt,
                            isCached = fallback != null, errorMessage = error.message ?: "歌单歌曲刷新失败"))
                        throw error
                    }
                }
            }.also { requireMetadataOwner(owner) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireMetadataOwner(owner)
            if (allowStaleOnFailure && isTransientMetadataFailure(error)) {
                retainedSongs(owner, playlist.id)?.let { return@withContext it.value }
            }
            throw error
        }
    }

    private suspend fun loadPluginPlaylistSongs(
        playlist: PlatformPlaylist,
        forceRefresh: Boolean,
    ): Pair<PlatformPlaylist, List<Song>> {
        musicPlugins.initialize()
        val pluginId = playlist.platformData["pluginId"] ?: error("插件歌单来源无效")
        val owner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
        val key = "${playlist.source.name}:${playlist.id}"
        val existing = playlistSongsCache.get(key)?.takeIf { it.accountId == owner }
        if (!forceRefresh && existing != null) {
            if (!MetadataSnapshot(existing.value, existing.loadedAt).isFresh()) {
                // Return cached playlist immediately for zero-flicker re-entry and refresh in background.
                verificationScope.launch {
                    runCatching { loadPluginPlaylistSongs(playlist, forceRefresh = true) }
                }
            }
            return existing.value
        }
        return playlistSongLanes.withLane(key) { lane ->
            val contentRevision = pluginContentRevisions.computeIfAbsent(pluginId) { AtomicLong() }
            val requestedRevision = lane.revision.get()
            val requestedContentRevision = contentRevision.get()
            // Keep the revision alive over the coalesced plugin read without holding the projection lock.
            val snapshot = pluginApp.playlistSongsSnapshot(playlist, forceRefresh)
            val loadedTracks = snapshot.value
            fun requireCurrentProjection() {
                check(pluginAccountOwner(pluginId) == owner) { "插件账号已切换，请刷新后重试" }
                check(lane.revision.get() == requestedRevision && contentRevision.get() == requestedContentRevision) {
                    "插件歌单已更新，请刷新后重试"
                }
            }
            lane.mutex.withLock {
                currentCoroutineContext().ensureActive()
                requireCurrentProjection()
                check(loadedTracks.all { it.source == MusicSource.PLUGIN && it.pluginId == pluginId }) { "插件返回了其他来源的歌曲" }
                val newer = playlistSongsCache.get(key)?.takeIf { it.accountId == owner && it.loadedAt > snapshot.updatedAtMs }
                if (newer != null) return@withLock newer.value
                favoriteStateLock.withLock {
                    requireCurrentProjection()
                    val tracks = if (playlist.favorite) {
                        bindPluginFavoritesLocked(pluginId, musicPlugins.accountScope(pluginId))
                        val changes = pluginFavoriteChanges.values.filter { it.owner == owner && it.song.pluginId == pluginId }
                        val removed = changes.filterNot(PluginFavoriteChange::liked).mapTo(mutableSetOf()) { it.song.stableKey }
                        val loadedKeys = loadedTracks.mapTo(mutableSetOf(), Song::stableKey)
                        val additions = changes.filter { it.liked && it.song.stableKey !in loadedKeys }
                            .sortedByDescending(PluginFavoriteChange::updatedAt).map(PluginFavoriteChange::song)
                        (additions + loadedTracks).filterNot { it.stableKey in removed }.distinctBy(Song::stableKey)
                    } else loadedTracks
                    val result = playlist.copy(trackCount = tracks.size) to tracks
                    synchronized(metadataGuard) {
                        requireCurrentProjection()
                        pluginPlaylistOwners[playlist.id] = owner
                        playlistSongsCache.update { it + (key to CachedPlatformSongs(snapshot.updatedAtMs, result, owner)) }
                        if (playlist.favorite) likedKeys.update { keys -> keys + tracks.map(Song::stableKey) }
                    }
                    result
                }
            }
        }
    }

    private fun invalidatePlaylistSongs(source: MusicSource, playlistId: String) = synchronized(metadataGuard) {
        val key = "${source.name}:$playlistId"
        playlistSongLanes.invalidate(key)
        songReads.invalidate { it.owner.source == source && it.playlistId == playlistId }
        playlistSongsCache.update { it - key }
        songRefresh.update { it - key }
    }

    private suspend fun updateCachedPlaylistSongs(
        playlist: PlatformPlaylist,
        accountId: String,
        expectedMetadataOwner: MetadataOwner? = null,
        transform: (List<Song>) -> List<Song>,
    ) {
        val owner = expectedMetadataOwner ?: metadataOwner(playlist.source)
        if (owner.accountId != accountId || !metadataOwnerIsCurrent(owner)) return
        val key = "${playlist.source.name}:${playlist.id}"
        songReads.invalidate { it.owner.source == playlist.source && it.playlistId == playlist.id }
        withPlaylistSongLock(key) { loadRevision ->
            if (!metadataOwnerIsCurrent(owner)) return@withPlaylistSongLock
            val revision = synchronized(metadataGuard) {
                loadRevision.incrementAndGet()
            }
            val cached = retainedSongs(owner, playlist.id)
            val disk = if (cached == null) playlistDiskCache.readSnapshot(playlist.source, accountId, playlist.id) else null
            val currentSongs = cached?.value?.second ?: disk?.value?.songs ?: return@withPlaylistSongLock
            val baseMeta = cached?.value?.first ?: disk?.value?.platformMeta ?: playlist
            val updatedSongs = transform(currentSongs)
            val updatedMeta = baseMeta.copy(trackCount = updatedSongs.size,
                artworkUrl = updatedSongs.firstOrNull()?.remoteArtworkUrl?.takeIf(String::isNotBlank) ?: baseMeta.artworkUrl)
            if (!metadataOwnerIsCurrent(owner)) return@withPlaylistSongLock
            val updatedAt = System.currentTimeMillis()
            synchronized(metadataGuard) {
                if (metadataOwners[owner.source] != owner || loadRevision.get() != revision) return@withPlaylistSongLock
                playlistSongsCache.update { it + (key to CachedPlatformSongs(updatedAt, updatedMeta to updatedSongs, accountId)) }
                playlistCache.update { all -> all + (playlist.source to all[playlist.source].orEmpty().map { row ->
                    if (row.id == playlist.id) updatedMeta else row
                }) }
                publishSongRefresh(owner, playlist.id, MetadataRefreshState(updatedAtMs = updatedAt))
            }
            playlistDiskCache.write(playlist.source, accountId, playlist.id, updatedSongs, updatedAt, platformMeta = updatedMeta,
                commit = { replace -> commitMetadata(owner, replace) { loadRevision.get() == revision } }) {
                metadataOwnerIsCurrent(owner) && loadRevision.get() == revision
            }
        }
    }

    suspend fun removeFromPlaylist(playlist: PlatformPlaylist, song: Song, expectedOwner: String? = null) = withContext(Dispatchers.IO) {
        if (playlist.source == MusicSource.PLUGIN) {
            mutatePluginPlaylist(playlist, song, expectedOwner, removing = true)
            return@withContext
        }
        val owner = metadataOwner(playlist.source)
        val accountId = owner.accountId
        check(expectedOwner == null || (expectedOwner.isNotBlank() && accountId == expectedOwner)) {
            "音乐账号已切换，请重试"
        }
        check(playlist.source == song.source) { "歌曲来源与目标歌单不一致" }
        check(playlist.writable) { "该歌单不可编辑" }
        if ((playlist.favorite && playlist.source in setOf(MusicSource.QQ, MusicSource.KUGOU)) ||
            (playlist.source == MusicSource.QQ && playlist.id == QQ_FAVORITES_ID)) {
            toggleLiked(song, currentlyLiked = true, expectedOwner = expectedOwner)
            return@withContext
        }
        val boundCookie = if (expectedOwner == null) null else requireCookie(playlist.source, expectedOwner)
        when (playlist.source) {
            MusicSource.QQ -> {
                if (playlist.id == QQ_FAVORITES_ID) qqSetLiked(song, false, boundCookie ?: requireCookie(MusicSource.QQ))
                else qqRemove(playlist, song, boundCookie)
            }
            MusicSource.KUGOU -> kugouRemove(playlist, song, boundCookie)
            else -> error("该来源不支持从云端歌单移除")
        }
        requireMetadataOwner(owner)
        updateCachedPlaylistSongs(playlist, accountId, owner) { current ->
            current.filterNot { it.stableKey == song.stableKey }
        }
        _playlistMutations.emit(PlatformPlaylistMutation(playlist.source, playlist.id))
    }

    suspend fun addToPlaylist(playlist: PlatformPlaylist, song: Song, expectedOwner: String? = null) = withContext(Dispatchers.IO) {
        if (playlist.source == MusicSource.PLUGIN) {
            mutatePluginPlaylist(playlist, song, expectedOwner, removing = false)
            return@withContext
        }
        val owner = metadataOwner(playlist.source)
        val accountId = owner.accountId
        check(expectedOwner == null || (expectedOwner.isNotBlank() && accountId == expectedOwner)) {
            "音乐账号已切换，请重试"
        }
        check(playlist.source == song.source) { "歌曲来源与目标歌单不一致" }
        check(playlist.writable) { "该歌单不可编辑" }
        if ((playlist.favorite && playlist.source in setOf(MusicSource.QQ, MusicSource.KUGOU)) ||
            (playlist.source == MusicSource.QQ && playlist.id == QQ_FAVORITES_ID)) {
            toggleLiked(song, currentlyLiked = false, expectedOwner = expectedOwner)
            return@withContext
        }
        check(expectedOwner == null || playlist.source == MusicSource.QQ || playlist.source == MusicSource.KUGOU) {
            "该来源暂不支持账号隔离的批量写入"
        }
        val boundCookie = if (expectedOwner == null) null else requireCookie(playlist.source, expectedOwner)
        when (song.source) {
            MusicSource.SPOTIFY -> spotify.addToPlaylist(playlist.id, song)
            MusicSource.QQ -> qqAdd(playlist, song, boundCookie)
            MusicSource.KUGOU -> kugouAdd(playlist, song, boundCookie)
            MusicSource.QISHUI -> qishuiAdd(playlist.id, song)
            else -> error("该来源不支持云端歌单写入")
        }
        requireMetadataOwner(owner)
        updateCachedPlaylistSongs(playlist, accountId, owner) { current ->
            if (current.any { it.stableKey == song.stableKey }) current else listOf(song) + current
        }
        _playlistMutations.emit(PlatformPlaylistMutation(playlist.source, playlist.id))
    }

    private suspend fun mutatePluginPlaylist(
        playlist: PlatformPlaylist,
        song: Song,
        expectedOwner: String?,
        removing: Boolean,
    ) {
        musicPlugins.initialize()
        val pluginId = playlist.platformData["pluginId"] ?: error("插件歌单来源无效")
        val owner = pluginAccountOwner(pluginId) ?: error("请先启用该音源")
        check(expectedOwner == null || expectedOwner == owner) { "插件账号已切换，请刷新后重试" }
        check(song.source == MusicSource.PLUGIN && song.pluginId == pluginId) { "歌曲来源与目标歌单不一致" }
        check(if (removing) playlist.platformData["pluginCanRemove"] == "true" else playlist.writable) { "该歌单不可编辑" }
        if (playlist.favorite) {
            togglePluginLiked(song, currentlyLiked = removing, expectedOwner = owner)
        } else if (removing) {
            pluginApp.removeFromPlaylist(playlist, song)
        } else {
            pluginApp.addToPlaylist(playlist, song)
        }
        check(pluginAccountOwner(pluginId) == owner) { "插件账号已切换，请刷新后重试" }
        invalidatePlaylistSongs(playlist.source, playlist.id)
        _playlistMutations.emit(PlatformPlaylistMutation(playlist.source, playlist.id))
    }

    private suspend fun loadQqDailySongs(): List<Song> {
        val cookie = requireCookie(MusicSource.QQ)
        val cookieValues = cookieMap(cookie)
        val uin = qqUin(cookie).ifBlank { "0" }
        val musicKey = listOf(
            "qm_keyst", "qqmusic_key", "music_key", "p_skey", "skey",
            "psrf_qqaccess_token", "psrf_qqrefresh_token", "wxrefresh_token", "wxskey",
        ).firstNotNullOfOrNull { key -> cookieValues[key]?.takeIf(String::isNotBlank) }.orEmpty()
        val seen = linkedSetOf<String>()
        val songs = mutableListOf<Song>()

        for (attempt in 0 until 4) {
            if (songs.size >= 20) break
            val payload = buildJsonObject {
                put("comm", buildJsonObject {
                    put("uin", uin); put("format", "json"); put("ct", if (musicKey.isBlank()) 24 else 19); put("cv", 0)
                    if (musicKey.isNotBlank()) put("authst", musicKey)
                })
                put("radio", buildJsonObject {
                    put("module", "music.radioProxy.MbTrackRadioSvr")
                    put("method", "get_radio_track")
                    put("param", buildJsonObject {})
                })
            }
            val request = Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
                .post(payload.toString().toRequestBody(JSON))
                .header("Cookie", cookie).header("Referer", "https://y.qq.com/")
                .header("User-Agent", QQ_PC_UA).build()
            val root = executeJson(request)
            val data = root.obj("radio")?.obj("data")
            val rows = listOf("track", "songList", "vec_song", "tracks")
                .firstNotNullOfOrNull { key -> data?.array(key)?.takeIf(JsonArray::isNotEmpty) }
                .orEmpty()
            if (rows.isEmpty()) break
            rows.mapNotNull { raw ->
                val item = raw as? JsonObject ?: return@mapNotNull null
                qqSong(item.obj("Track") ?: item.obj("track_info") ?: item)
            }.forEach { song ->
                if (seen.add(song.stableKey)) songs += song
            }
        }
        Log.i("PlatformDaily", "QQ daily songs=${songs.size}")
        return songs.take(20)
    }

    private suspend fun loadKugouDailySongs(): List<Song> {
        val cookie = requireCookie(MusicSource.KUGOU)
        val auth = kugouAuth(cookie)
        val body = buildJsonObject {
            put("platform", "android")
            put("userid", auth.userId)
        }
        val root = kugouAndroidPost(
            endpoint = "https://gateway.kugou.com/everyday_song_recommend",
            router = "everydayrec.service.kugou.com",
            body = body,
            cookie = cookie,
            failureMessage = "酷狗每日推荐加载失败",
        )
        val rows = findFirstArray(
            root,
            setOf("song_list", "songlist", "songs", "tracks", "info", "list"),
        )
        val songs = rows.mapNotNull { raw ->
            val item = raw as? JsonObject ?: return@mapNotNull null
            val embedded = item.obj("audio_info") ?: item.obj("song_info") ?: item.obj("track_info")
            // Daily rows frequently keep album_audio_id on the wrapper and quality hashes in
            // audio_info. Flatten both views so resolve-time KMR enrichment is never starved of
            // its entity id while the exact resource hashes remain available.
            val songItem = embedded?.let { JsonObject(item + it) } ?: item
            kugouSong(songItem)
        }.filter { it.title.isNotBlank() }.distinctBy(Song::stableKey)
        Log.i(
            "PlatformDaily",
            "KUGOU daily rows=${rows.size} songs=${songs.size} root=${root.keys.sorted()} data=${root.obj("data")?.keys?.sorted().orEmpty()}",
        )
        return songs
    }

    /**
     * Completes the exact 128/320/FLAC/Hi-Res media hashes for old cached and daily rows.
     * Kugou's KMR detail endpoint is keyed by album-audio ID and returns these resources together.
     */
    suspend fun enrichKugouPlaybackSong(song: Song, playbackCookie: String? = null): Song {
        if (song.source != MusicSource.KUGOU) return song
        val existing = song.platformData
        if (listOf("file_hash", "hq_hash", "sq_hash", "res_hash").all {
                existing[it]?.length == 32
            }) return song
        val albumAudioId = existing["album_audio_id"]?.toLongOrNull()?.takeIf { it > 0L }
            ?: return song
        val cookie = playbackCookie ?: cookieOrNull(MusicSource.KUGOU) ?: return song
        val body = buildJsonObject {
            put("data", buildJsonArray {
                add(buildJsonObject { put("entity_id", albumAudioId) })
            })
            put("fields", "base,audio_info,album_info")
        }
        val root = runCatching {
            kugouAndroidPost(
                endpoint = "https://gateway.kugou.com/kmr/v2/audio",
                router = "openapi.kugou.com",
                body = body,
                cookie = cookie,
                failureMessage = "酷狗音质信息加载失败",
                extraHeaders = mapOf("KG-TID" to "238"),
            )
        }.onFailure { error ->
            Log.w(
                "SongguoMusicQuality",
                "event=metadata source=KUGOU endpoint=kmr_v2 result=error " +
                    "errorClass=${error.javaClass.simpleName}",
            )
        }.getOrNull() ?: return song
        val item = findFirstArray(root, setOf("data", "info", "list"))
            .firstOrNull() as? JsonObject ?: return song
        val resources = kugouResourceData(item)
        if (resources.isEmpty()) return song
        Log.i(
            "SongguoMusicQuality",
            "event=metadata source=KUGOU endpoint=kmr_v2 result=available " +
                "std=${resources["file_hash"] != null} hq=${resources["hq_hash"] != null} " +
                "sq=${resources["sq_hash"] != null} hires=${resources["res_hash"] != null}",
        )
        return song.copy(
            remoteId = resources["hash"] ?: song.remoteId,
            platformData = song.platformData + resources,
        )
    }

    private suspend fun loadQqPlaylists(): List<PlatformPlaylist> {
        val cookie = requireCookie(MusicSource.QQ)
        val uin = qqUin(cookie).takeIf(String::isNotBlank) ?: error("QQ 登录缺少账号标识")
        val createdUrl = Uri.parse("https://c.y.qq.com/rsc/fcgi-bin/fcg_user_created_diss").buildUpon()
            .appendQueryParameter("hostuin", uin).appendQueryParameter("sin", "0").appendQueryParameter("size", "100")
            .appendQueryParameter("format", "json").appendQueryParameter("inCharset", "utf8")
            .appendQueryParameter("outCharset", "utf-8").build().toString()
        val collectedUrl = Uri.parse("https://c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg").buildUpon().apply {
            linkedMapOf(
                "format" to "json", "inCharset" to "utf8", "outCharset" to "utf-8",
                "platform" to "yqq.json", "needNewCode" to "0", "loginUin" to uin,
                "hostUin" to "0", "notice" to "0", "g_tk" to "5381", "ct" to "20",
                "cid" to "205360956", "userid" to uin, "reqtype" to "3", "sin" to "0", "ein" to "99",
            ).forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build().toString()
        val (favoriteRoot, createdRoot, collectedRoot) = coroutineScope {
            val favoriteRequest = async {
                readAttemptOrNull { getReadJson(qqProfileOrderUrl(uin, "1", 0, 0), cookie, "https://y.qq.com/") }
            }
            val createdRequest = async { getReadJson(createdUrl, cookie, "https://y.qq.com/portal/profile.html") }
            val collectedRequest = async {
                readAttemptOrNull { getReadJson(collectedUrl, cookie, "https://y.qq.com/") }
            }
            Triple(favoriteRequest.await(), createdRequest.await(), collectedRequest.await())
        }
        val favoriteData = favoriteRoot?.obj("data")
        val favoriteSong = favoriteData?.array("songlist")?.firstOrNull()
            ?.let { it as? JsonObject }?.obj("data")
        val favorite = PlatformPlaylist(
            MusicSource.QQ,
            QQ_FAVORITES_ID,
            "我喜欢的歌曲",
            favoriteData?.number("totalsong") ?: 0,
            qqSongArtwork(favoriteSong),
            writable = true,
            platformData = mapOf("virtual" to "favorite_songs"),
            owned = true,
            favorite = true,
        )
        val created = createdRoot.obj("data")?.array("disslist").orEmpty().mapNotNull { raw ->
            val item = raw as? JsonObject ?: return@mapNotNull null
            val dirId = item.text("dirid")?.takeUnless { it == "0" }.orEmpty()
            val id = item.text("dissid")?.takeUnless { it == "0" }
                ?: item.text("tid")?.takeUnless { it == "0" }
                ?: dirId.takeIf(String::isNotBlank)?.let { "$QQ_DIR_PREFIX$it" }
                ?: return@mapNotNull null
            val name = item.text("diss_name") ?: item.text("title") ?: return@mapNotNull null
            PlatformPlaylist(
                MusicSource.QQ,
                id,
                name,
                item.numberOf("song_count", "song_num", "song_cnt"),
                normalizeArtwork(item.text("diss_cover") ?: item.text("cover")),
                platformData = buildMap { if (dirId.isNotBlank()) put("dirid", dirId) },
                owned = true,
            )
        }
        val collected = collectedRoot?.obj("data")?.array("cdlist").orEmpty().mapNotNull { raw ->
                val item = raw as? JsonObject ?: return@mapNotNull null
                val id = item.text("dissid")?.takeUnless { it == "0" } ?: return@mapNotNull null
                val name = item.text("dissname") ?: return@mapNotNull null
                PlatformPlaylist(
                    MusicSource.QQ, id, name, item.numberOf("songnum", "song_count"),
                    normalizeArtwork(item.text("logo")), writable = false,
                    platformData = mapOf("collected" to "true"),
                    owned = false,
                    creatorName = item.firstText("nickname", "creator", "uin").orEmpty(),
                )
            }
        return (listOf(favorite) + created + collected)
            .distinctBy { it.id }
    }

    private fun qqProfileOrderUrl(uin: String, reqType: String, start: Int, end: Int): String =
        Uri.parse("https://c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg").buildUpon().apply {
            linkedMapOf(
                "format" to "json", "inCharset" to "utf8", "outCharset" to "utf-8",
                "platform" to "yqq.json", "needNewCode" to "0", "loginUin" to uin,
                "hostUin" to "0", "notice" to "0", "g_tk" to "5381", "ct" to "20",
                "cid" to "205360956", "userid" to uin, "reqtype" to reqType,
                "sin" to start.toString(), "ein" to end.toString(),
            ).forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build().toString()

    private suspend fun loadQqPlaylistSongs(playlist: PlatformPlaylist): Pair<PlatformPlaylist, List<Song>> {
        val cookie = requireCookie(MusicSource.QQ)
        val uin = qqUin(cookie).takeIf(String::isNotBlank) ?: error("QQ 登录缺少账号标识")
        val songs = when {
            playlist.id == QQ_FAVORITES_ID -> {
                val root = getReadJson(qqProfileOrderUrl(uin, "1", 0, 499), cookie, "https://y.qq.com/")
                root.obj("data")?.array("songlist").orEmpty().mapNotNull { raw ->
                    (raw as? JsonObject)?.let { row -> qqSong(row.obj("data") ?: row) }
                }
            }
            playlist.id.startsWith(QQ_DIR_PREFIX) -> {
                val dirId = playlist.id.removePrefix(QQ_DIR_PREFIX)
                val url = Uri.parse("https://s.plcloud.music.qq.com/fcgi-bin/fcg_musiclist_getinfo.fcg").buildUpon().apply {
                    linkedMapOf(
                        "uin" to uin, "dirid" to dirId, "new" to "0", "dirinfo" to "1",
                        "miniportal" to "1", "fromDir2Diss" to "1", "mobile" to "1",
                        "from" to "0", "to" to "500", "format" to "json", "g_tk" to "5381",
                    ).forEach { (key, value) -> appendQueryParameter(key, value) }
                }.build().toString()
                getReadJson(url, cookie, "https://y.qq.com/w/myalbum.html")
                    .array("SongList").orEmpty().mapNotNull { raw -> qqDirectorySong(raw as? JsonObject ?: return@mapNotNull null) }
            }
            else -> {
                val url = Uri.parse("https://i.y.qq.com/qzone-music/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg").buildUpon().apply {
                    linkedMapOf(
                        "type" to "1", "json" to "1", "utf8" to "1", "onlysong" to "0",
                        "disstid" to playlist.id, "format" to "json", "g_tk" to "5381",
                        "loginUin" to "0", "hostUin" to "0", "inCharset" to "utf8",
                        "outCharset" to "utf-8", "notice" to "0", "platform" to "yqq", "needNewCode" to "0",
                    ).forEach { (key, value) -> appendQueryParameter(key, value) }
                }.build().toString()
                val root = getReadJson(url, cookie, "https://y.qq.com/")
                root.array("cdlist")?.firstOrNull()?.let { it as? JsonObject }
                    ?.array("songlist").orEmpty().mapNotNull { (it as? JsonObject)?.let(::qqSong) }
            }
        }
        return playlist.copy(trackCount = songs.size) to songs
    }

    private fun qqDirectorySong(item: JsonObject): Song? {
        item.obj("data")?.let { return qqSong(it) }
        val type = item.number("type")
        val packed = (item["data"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (packed.isNotBlank() && type % 10 in 2..4) {
            val values = packed.split('|')
            fun value(index: Int) = values.getOrNull(index).orEmpty().trim()
            val mid = value(0).takeIf(String::isNotBlank) ?: return null
            val albumMid = value(4)
            return Song(
                id = stablePlatformId("QQ:$mid"), title = value(1), artist = value(3), album = value(5),
                albumId = stablePlatformId("QQ_ALBUM:$albumMid"), durationMs = value(7).toLongOrNull()?.times(1_000L) ?: 0,
                path = null, dateAddedSec = 0, track = 0, source = MusicSource.QQ, remoteId = mid,
                remoteArtworkUrl = albumMid.takeIf(String::isNotBlank)?.let { qqArtwork(it) },
                platformData = buildMap {
                    if (mid.toLongOrNull() != null) put("songid", mid) else put("songmid", mid)
                    if (validCatalogId(MusicSource.QQ, albumMid)) put("album_mid", albumMid)
                },
                catalogAlbum = albumMid.takeIf { validCatalogId(MusicSource.QQ, it) }?.let {
                    CatalogAlbum(MusicSource.QQ, it, value(5), value(3), qqArtwork(it))
                },
            )
        }
        return qqSong(item)
    }

    private fun qqSong(item: JsonObject): Song? {
        val song = parseQqCatalogSong(item) ?: return null
        // Preserve the numeric keys used in locally saved QQ playlists and sessions.
        return song.copy(
            id = song.platformData["songid"]?.toLongOrNull() ?: stablePlatformId("QQ:${song.remoteId}"),
            albumId = stablePlatformId("QQ_ALBUM:${song.platformData["album_mid"].orEmpty()}"),
        )
    }

    private fun qqSongArtwork(item: JsonObject?): String = item?.firstText("albummid", "diskid")
        ?.takeIf(String::isNotBlank)?.let(::qqArtwork).orEmpty()

    private fun qqArtwork(albumMid: String) = "https://y.gtimg.cn/music/photo_new/T002R500x500M000$albumMid.jpg"

    private suspend fun qqCreatePlaylist(name: String): PlatformPlaylist {
        val cookie = requireCookie(MusicSource.QQ)
        val values = cookieMap(cookie)
        val uin = qqUin(cookie).takeIf(String::isNotBlank) ?: error("QQ 登录缺少账号标识")
        val authKey = listOf(
            "qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey",
        ).firstNotNullOfOrNull { key -> values[key]?.takeIf(String::isNotBlank) }
            ?: error("QQ 登录缺少可写票据")
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 24)
                put("cv", 0)
                put("format", "json")
                put("uin", uin)
                put("authst", authKey)
            })
            put("req", buildJsonObject {
                put("module", "music.musicasset.PlaylistBaseWrite")
                put("method", "AddPlaylist")
                put("param", buildJsonObject { put("dirName", name) })
            })
        }
        val root = executeJson(
            Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
                .post(payload.toString().toRequestBody(JSON))
                .header("Cookie", cookie)
                .header("Referer", "https://y.qq.com/")
                .header("User-Agent", QQ_PC_UA)
                .build(),
        )
        val requestResult = root.obj("req") ?: error("QQ 歌单创建返回格式无效")
        val requestCode = requestResult.firstLong("code") ?: -1L
        check(requestCode == 0L) { "QQ 歌单创建失败（code=$requestCode）" }
        val responseData = requestResult.obj("data") ?: requestResult
        val retCode = findLong(responseData, setOf("retCode")) ?: 0L
        check(retCode == 0L) { "QQ 歌单创建失败（retCode=$retCode）" }
        val dirId = findLong(responseData, setOf("dirId"))?.takeIf { it > 0L }
        val tid = findLong(responseData, setOf("tid"))?.takeIf { it > 0L }
        check(dirId != null || tid != null) { "QQ 已响应创建请求，但未返回有效歌单 ID" }
        return PlatformPlaylist(
            source = MusicSource.QQ,
            id = tid?.toString() ?: "$QQ_DIR_PREFIX$dirId",
            name = findText(responseData, setOf("dirName"))?.ifBlank { name } ?: name,
            writable = true,
            platformData = buildMap { dirId?.let { put("dirid", it.toString()) } },
            owned = true,
        )
    }

    private suspend fun qqDeletePlaylist(playlist: PlatformPlaylist, cookie: String) {
        check(playlist.source == MusicSource.QQ && playlist.owned && playlist.writable && !playlist.favorite) {
            "该 QQ 音乐歌单不能删除"
        }
        val dirId = (playlist.platformData["dirid"]
            ?: playlist.id.removePrefix(QQ_DIR_PREFIX).takeIf { playlist.id.startsWith(QQ_DIR_PREFIX) })
            ?.toLongOrNull()?.takeIf { it > 0L }
            ?: error("QQ 音乐歌单缺少可写目录 ID，请刷新后重试")
        check(dirId != 201L) { "QQ 音乐系统喜欢歌单不能删除" }

        val values = cookieMap(cookie)
        val uin = qqUin(cookie).takeIf(String::isNotBlank) ?: error("QQ 登录缺少账号标识")
        val authKey = listOf(
            "qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey",
        ).firstNotNullOfOrNull { key -> values[key]?.takeIf(String::isNotBlank) }
            ?: error("QQ 登录缺少可写票据")
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 24)
                put("cv", 0)
                put("format", "json")
                put("uin", uin)
                put("authst", authKey)
            })
            put("req", buildJsonObject {
                put("module", "music.musicasset.PlaylistBaseWrite")
                put("method", "DelPlaylist")
                put("param", buildJsonObject { put("dirId", dirId) })
            })
        }
        val root = executeJson(
            Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
                .post(payload.toString().toRequestBody(JSON))
                .header("Cookie", cookie)
                .header("Referer", "https://y.qq.com/")
                .header("User-Agent", QQ_PC_UA)
                .build(),
        )
        val requestResult = root.obj("req") ?: error("QQ 歌单删除返回格式无效")
        val requestCode = requestResult.firstLong("code") ?: -1L
        check(requestCode == 0L) { "QQ 歌单删除失败（code=$requestCode）" }
        val responseData = requestResult.obj("data") ?: requestResult
        val retCode = findLong(responseData, setOf("retCode")) ?: -1L
        check(retCode == 0L) { "QQ 歌单删除失败（retCode=$retCode）" }
    }

    private suspend fun qqSetLiked(song: Song, liked: Boolean, cookie: String) {
        if (liked) qqAddToDir("201", song, cookie) else {
            val uin = qqUin(cookie)
            val url = Uri.parse("https://c.y.qq.com/qzone/fcg-bin/fcg_music_delbatchsong.fcg").buildUpon()
                .appendQueryParameter("g_tk", qqGtk(cookie).toString())
                .appendQueryParameter("loginUin", uin).appendQueryParameter("uin", uin)
                .appendQueryParameter("dirid", "201").appendQueryParameter("ids", qqSongId(song))
                .appendQueryParameter("types", "3").appendQueryParameter("formsender", "4")
                .appendQueryParameter("flag", "2").appendQueryParameter("utf8", "1")
                .appendQueryParameter("format", "json").build().toString()
            checkApiSuccess(getJson(url, cookie, "https://y.qq.com/n/ryqq/playlist"), "QQ 取消红心失败")
        }
    }

    private suspend fun qqAdd(playlist: PlatformPlaylist, song: Song, cookieOverride: String? = null) {
        val dirId = when {
            playlist.id == QQ_FAVORITES_ID -> "201"
            !playlist.platformData["dirid"].isNullOrBlank() -> playlist.platformData.getValue("dirid")
            playlist.id.startsWith(QQ_DIR_PREFIX) -> playlist.id.removePrefix(QQ_DIR_PREFIX)
            else -> playlist.id
        }
        qqAddToDir(dirId, song, cookieOverride)
    }

    private suspend fun qqAddToDir(dirId: String, song: Song, cookieOverride: String? = null) {
        val mid = qqSongMid(song) ?: error("缺少 QQ 歌曲 MID")
        val cookie = cookieOverride ?: requireCookie(MusicSource.QQ)
        val uin = qqUin(cookie)
        val url = Uri.parse("https://c.y.qq.com/splcloud/fcgi-bin/fcg_music_add2songdir.fcg").buildUpon()
            .appendQueryParameter("g_tk", qqGtk(cookie).toString())
            .appendQueryParameter("loginUin", uin).appendQueryParameter("uin", uin)
            .appendQueryParameter("hostUin", uin).appendQueryParameter("format", "json")
            .appendQueryParameter("midlist", mid)
            .appendQueryParameter("typelist", "13").appendQueryParameter("dirid", dirId)
            .appendQueryParameter("formsender", "4").appendQueryParameter("r2", "0")
            .appendQueryParameter("r3", "1").appendQueryParameter("utf8", "1").build().toString()
        checkApiSuccess(getJson(url, cookie, "https://y.qq.com/n/ryqq/playlist"), "QQ 歌单写入失败")
    }

    private suspend fun qqRemove(playlist: PlatformPlaylist, song: Song, cookieOverride: String? = null) {
        val dirId = playlist.platformData["dirid"]
            ?: playlist.id.removePrefix(QQ_DIR_PREFIX).takeIf { playlist.id.startsWith(QQ_DIR_PREFIX) }
            ?: error("QQ 歌单缺少可编辑目录 ID")
        val cookie = cookieOverride ?: requireCookie(MusicSource.QQ)
        val uin = qqUin(cookie)
        val url = Uri.parse("https://c.y.qq.com/qzone/fcg-bin/fcg_music_delbatchsong.fcg").buildUpon()
            .appendQueryParameter("g_tk", qqGtk(cookie).toString())
            .appendQueryParameter("loginUin", uin).appendQueryParameter("uin", uin)
            .appendQueryParameter("dirid", dirId).appendQueryParameter("ids", qqSongId(song))
            .appendQueryParameter("types", "3").appendQueryParameter("formsender", "4")
            .appendQueryParameter("flag", "2").appendQueryParameter("utf8", "1")
            .appendQueryParameter("format", "json").build().toString()
        checkApiSuccess(getJson(url, cookie, "https://y.qq.com/n/ryqq/playlist"), "QQ 歌单移除失败")
    }

    private fun qqSongId(song: Song) = song.platformData["songid"]
        ?.takeIf(String::isNotBlank) ?: song.id.toString()

    private fun qqSongMid(song: Song): String? = sequenceOf(
        song.platformData["songmid"],
        song.platformData["mid"],
        song.remoteId,
    ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull()

    private suspend fun loadKugouCatalogRoot(cookie: String, page: Int = 1, readOnly: Boolean = false): JsonObject {
        val auth = kugouAuth(cookie)
        val body = buildJsonObject {
            put("userid", auth.userId); put("token", auth.token); put("total_ver", 979)
            put("type", 2); put("page", page); put("pagesize", 50)
        }
        val now = System.currentTimeMillis().div(1000).toString()
        val params = linkedMapOf(
            "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to auth.edition.appId,
            "clientver" to auth.edition.clientVersion, "clienttime" to now, "token" to auth.token,
            "userid" to auth.userId, "plat" to "1",
        )
        params["signature"] = kugouAndroidSignature(params, body.toString(), auth.edition.androidSalt)
        val url = Uri.parse("https://gateway.kugou.com/v7/get_all_list").buildUpon().also { builder ->
            params.forEach { (key, value) -> builder.appendQueryParameter(key, value) }
        }.build().toString()
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON)).header("Cookie", kugouRequestCookie(cookie))
            .header("Content-Type", "application/json").header("x-router", "cloudlist.service.kugou.com")
            .header("User-Agent", "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi")
            .header("dfid", auth.dfid).header("clienttime", now).header("mid", auth.mid)
            .header("kg-rc", "1").header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").build()
        return (if (readOnly) executeReadJson(request) else executeJson(request)).also { checkKugouApiSuccess(it, "酷狗收藏目录加载失败") }
    }

    private suspend fun loadKugouPlaylists(): List<PlatformPlaylist> {
        val cookie = requireCookie(MusicSource.KUGOU)
        val auth = kugouAuth(cookie)
        val root = loadKugouCatalogRoot(cookie, readOnly = true)
        val playlists = extractKugouPlaylistRows(root).mapNotNull { row ->
            val item = row.item
            if (isKugouAlbumCollection(item)) return@mapNotNull null
            val globalCollectionId = item.text("global_collection_id")?.takeIf(String::isNotBlank)
            val accountListId = kugouAccountListId(item, row.category)
            val creatorListId = item.text("list_create_listid")?.takeUnless { it == "0" }
            val specialId = item.text("specialid")?.takeUnless { it == "0" }
                ?: item.text("global_specialid")?.takeIf(String::isNotBlank)
                ?: globalCollectionId
            val name = item.text("name") ?: item.text("specialname") ?: item.text("listname") ?: return@mapNotNull null
            val favorite = isKugouMyFavoritePlaylist(item)
            val wireType = item.firstLong("type", "list_type")?.toInt()
            val creatorId = item.firstText(
                "list_create_userid", "create_userid", "creator_userid", "user_id", "userid", "uid",
            )?.filter(Char::isDigit).orEmpty()
            val owned = when {
                favorite -> true
                creatorId.isNotBlank() -> creatorId == auth.userId
                wireType != null -> wireType == 0
                row.category == KugouPlaylistCategory.CREATED -> true
                row.category == KugouPlaylistCategory.COLLECTED -> false
                else -> accountListId.isNotBlank() && globalCollectionId.isNullOrBlank()
            }
            val writableListId = accountListId.takeIf { owned && it.isNotBlank() }
            val id = writableListId?.let { "$KUGOU_CLOUD_PREFIX$it" }
                ?: specialId
                ?: accountListId.takeIf(String::isNotBlank)?.let { "$KUGOU_CLOUD_PREFIX$it" }
                ?: return@mapNotNull null
            val creator = item.firstText(
                "list_create_username", "username", "nickname", "creator_name",
            ).orEmpty()
            PlatformPlaylist(
                MusicSource.KUGOU,
                id,
                name,
                item.numberOf("count", "songcount", "song_count"),
                normalizeArtwork(item.text("pic") ?: item.text("imgurl")),
                writable = writableListId != null,
                platformData = buildMap {
                    writableListId?.let { put("listid", it) }
                    if (accountListId.isNotBlank()) put("account_listid", accountListId)
                    creatorListId?.let { put("list_create_listid", it) }
                    specialId?.let { put("specialid", it) }
                    globalCollectionId?.let { put("global_collection_id", it) }
                    item.firstText("is_def")?.let { put("is_def", it) }
                    put("category", if (owned) "created" else "collected")
                },
                owned = owned,
                creatorName = creator,
                favorite = owned && favorite,
            )
        }.distinctBy { it.id }
        val accountAvatar = refreshedSessions.value[MusicSource.KUGOU]?.avatarUrl.orEmpty()
            .ifBlank { inspectSession(MusicSource.KUGOU, cookie).avatarUrl }
        val playlistsWithSystemCovers = coroutineScope {
            playlists.map { playlist ->
                async {
                    if (playlist.platformData["is_def"]?.toIntOrNull() in setOf(1, 2)) {
                        playlist.copy(
                            artworkUrl = readAttemptOrNull {
                                kugouSystemPlaylistArtwork(playlist, cookie, accountAvatar)
                            } ?: accountAvatar.ifBlank { playlist.artworkUrl },
                        )
                    } else playlist
                }
            }.awaitAll()
        }
        val orderedPlaylists = orderKugouPlaylists(playlistsWithSystemCovers)
        val creator = orderedPlaylists.firstOrNull { it.owned && it.creatorName.isNotBlank() }?.creatorName
        if (!creator.isNullOrBlank()) {
            refreshedSessions.value[MusicSource.KUGOU]?.let { cached ->
                if (cached.nickname.isBlank()) {
                    refreshedSessions.value = refreshedSessions.value +
                        (MusicSource.KUGOU to cached.copy(nickname = creator))
                }
            }
        }
        return orderedPlaylists
    }

    /** Latest cloud-list row is the final row of the final page; empty lists use the account avatar. */
    private suspend fun kugouSystemPlaylistArtwork(
        playlist: PlatformPlaylist,
        cookie: String,
        accountAvatar: String,
    ): String {
        val fallback = accountAvatar.ifBlank { playlist.artworkUrl }
        if (playlist.trackCount <= 0) return fallback
        val listId = playlist.platformData["listid"]
            ?: playlist.platformData["account_listid"]
            ?: playlist.id.removePrefix(KUGOU_CLOUD_PREFIX).takeIf { playlist.id.startsWith(KUGOU_CLOUD_PREFIX) }
            ?: return fallback
        val auth = kugouAuth(cookie)
        val pageSize = 50

        suspend fun page(pageNumber: Int): Pair<List<JsonElement>, Int> {
            val body = buildJsonObject {
                put("listid", listId); put("userid", auth.userId); put("area_code", 1)
                put("show_relate_goods", 0); put("pagesize", pageSize); put("allplatform", 1)
                put("show_cover", 1); put("type", 0); put("token", auth.token); put("page", pageNumber)
            }
            val root = kugouAndroidPost(
                "https://gateway.kugou.com/v4/get_list_all_file",
                "cloudlist.service.kugou.com",
                body,
                cookie,
                failureMessage = "酷狗系统歌单封面加载失败",
                readOnly = true,
            )
            val data = root.obj("data")
            return data?.array("info").orEmpty() to (data?.numberOf("count", "total") ?: playlist.trackCount)
        }

        val hintedLastPage = ((playlist.trackCount + pageSize - 1) / pageSize).coerceAtLeast(1)
        val (hintedRows, total) = page(hintedLastPage)
        val actualLastPage = ((total + pageSize - 1) / pageSize).coerceAtLeast(1)
        val latestRows = if (actualLastPage == hintedLastPage) hintedRows else page(actualLastPage).first
        val latest = latestRows.lastOrNull() as? JsonObject ?: return fallback
        return kugouTrackArtwork(latest).ifBlank { fallback }
    }

    private suspend fun loadKugouPlaylistSongs(playlist: PlatformPlaylist): Pair<PlatformPlaylist, List<Song>> {
        var collectionRowCount: Int? = null
        val cookie = requireCookie(MusicSource.KUGOU)
        val songs = if (playlist.id.startsWith(KUGOU_CLOUD_PREFIX)) {
            val listId = playlist.platformData["listid"] ?: playlist.id.removePrefix(KUGOU_CLOUD_PREFIX)
            val pageSize = 300
            val auth = kugouAuth(cookie)
            suspend fun page(pageNumber: Int): Pair<List<JsonElement>, Int> {
                val body = buildJsonObject {
                    put("listid", listId); put("userid", auth.userId); put("area_code", 1)
                    put("show_relate_goods", 1); put("pagesize", pageSize); put("allplatform", 1)
                    put("show_cover", 1); put("type", 0); put("token", auth.token); put("page", pageNumber)
                }
                val root = kugouAndroidPost(
                    "https://gateway.kugou.com/v4/get_list_all_file",
                    "cloudlist.service.kugou.com",
                    body,
                    cookie,
                    readOnly = true,
                )
                val data = root.obj("data")
                return data?.array("info").orEmpty() to (data?.numberOf("count", "total") ?: 0)
            }

            val (firstPage, total) = page(1)
            val allRows = mutableListOf<JsonElement>().apply { addAll(firstPage) }
            if (firstPage.size >= pageSize) {
                val knownLastPage = if (total > 0) {
                    ((total + pageSize - 1) / pageSize).coerceIn(1, 10)
                } else 0
                if (knownLastPage > 1) {
                    // Start the next page whenever a slot is free; a slow page must not hold up
                    // both slots. Keep the same two-request limit and original page order.
                    allRows.addAll(loadPlaylistPages(2..knownLastPage, parallelism = 2) { pageNumber ->
                        page(pageNumber).first
                    })
                } else if (knownLastPage == 0) {
                    // Older responses omit total. Preserve the proven short-page fallback rather
                    // than guessing pages or dropping entries.
                    var pageNumber = 2
                    while (pageNumber <= 10) {
                        val rows = page(pageNumber).first
                        allRows.addAll(rows)
                        if (rows.size < pageSize) break
                        pageNumber++
                    }
                }
            }
            kugouDisplayOrder(
                allRows.mapNotNull { (it as? JsonObject)?.let(::kugouSong) },
            )
        } else {
            val specialId = playlist.platformData["global_collection_id"]
                ?: playlist.platformData["specialid"] ?: playlist.id
            if (specialId.startsWith("collection_")) {
                // A collection identity is not a numeric legacy specialid. Keep the full ID.
                val auth = kugouAuth(cookie)
                val rows = mutableListOf<JsonElement>()
                val pageSize = 300
                var begin = 0
                do {
                    val now = (System.currentTimeMillis() / 1000).toString()
                    val params = linkedMapOf(
                        "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to auth.edition.appId,
                        "clientver" to auth.edition.clientVersion, "clienttime" to now, "token" to auth.token, "userid" to auth.userId,
                        "area_code" to "1", "begin_idx" to begin.toString(), "plat" to "1", "type" to "1",
                        "mode" to "1", "personal_switch" to "1", "extend_fields" to "abtags,hot_cmt,popularization",
                        "pagesize" to pageSize.toString(), "global_collection_id" to specialId,
                    )
                    params["signature"] = kugouAndroidSignature(params, "", auth.edition.androidSalt)
                    val url = Uri.parse("https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt")
                        .buildUpon().apply { params.forEach { (key, value) -> appendQueryParameter(key, value) } }
                        .build().toString()
                    val root = executeKugouReadJson(Request.Builder().url(url).get()
                        .header("Cookie", kugouRequestCookie(cookie)).header("User-Agent", KUGOU_ANDROID_UA)
                        .header("mid", auth.mid).header("dfid", auth.dfid).header("clienttime", now)
                        .build(), "酷狗收藏歌单加载失败")
                        .also { checkKugouApiSuccess(it, "酷狗收藏歌单加载失败") }
                    val data = root.obj("data") ?: error("酷狗收藏歌单返回格式无效")
                    val page = data.array("songs") ?: error("酷狗收藏歌单返回格式无效")
                    rows.addAll(page)
                    begin += page.size
                    val total = data.numberOf("count", "total")
                } while (page.size >= pageSize && (total == 0 || begin < total) && begin < 3000)
                collectionRowCount = rows.size
                rows.mapNotNull { (it as? JsonObject)?.let(::kugouSong) }
            } else if (specialId.startsWith("gcid_")) {
                val request = Request.Builder().url("https://www.kugou.com/songlist/$specialId/").get()
                    .header("Cookie", kugouRequestCookie(cookie)).header("Referer", "https://www.kugou.com/").build()
                val html = client.newCall(request).readCancellable { response ->
                    check(response.isSuccessful) { "酷狗收藏歌单 HTTP ${response.code}" }
                    response.body?.string().orEmpty()
                }
                val payload = Regex(
                    "window\\.\\\$output\\s*=\\s*(\\{.*?})\\s*;\\s*</script>",
                    setOf(RegexOption.DOT_MATCHES_ALL),
                ).find(html)?.groupValues?.getOrNull(1) ?: error("酷狗收藏歌单内容不可用")
                (json.parseToJsonElement(payload) as? JsonObject)?.obj("info")?.array("songs")
                    .orEmpty().mapNotNull { (it as? JsonObject)?.let(::kugouSong) }
            } else {
                val url = Uri.parse("https://gateway.kugou.com/api/v3/special/song").buildUpon()
                    .appendQueryParameter("specialid", specialId).appendQueryParameter("page", "1")
                    .appendQueryParameter("pagesize", "500").appendQueryParameter("version", "9108")
                    .appendQueryParameter("area_code", "1").build().toString()
                executeKugouReadJson(Request.Builder().url(url).get()
                    .header("Cookie", kugouRequestCookie(cookie)).header("Referer", "https://www.kugou.com/")
                    .header("x-router", "mobilecdn.kugou.com").build(), "酷狗收藏歌单加载失败")
                    .also { check(it.numberOf("status") == 1) { "酷狗收藏歌单暂时不可用，请重试" } }
                    .obj("data")?.array("info")
                    .orEmpty().mapNotNull { (it as? JsonObject)?.let(::kugouSong) }
            }
        }
        // 云端歌单允许相同歌曲出现多次。这里必须保留服务端条目与顺序，
        // 否则模块数量会与详情不一致（实测“我喜欢”曾从 662 被去重成 661）。
        val unavailable = ((collectionRowCount ?: songs.size) - songs.size).coerceAtLeast(0)
        return playlist.copy(trackCount = collectionRowCount ?: songs.size,
            platformData = playlist.platformData + ("unavailable_track_count" to unavailable.toString())) to songs
    }

    private fun kugouSong(item: JsonObject): Song? {
        val catalog = parseKugouCatalogReferences(item)
        val albumInfo = item.obj("albuminfo")
        val hashes = kugouResourceData(item)
        val hash = hashes.values.firstOrNull() ?: return null
        val filename = item.firstText("name", "filename", "file_name", "songname", "song_name").orEmpty()
        val singerNames = item.array("singerinfo")?.mapNotNull { (it as? JsonObject)?.text("name") }.orEmpty()
        var artist = singerNames.joinToString("/").ifBlank { item.firstText("singername", "author_name").orEmpty() }
        var title = item.firstText("songname", "song_name").orEmpty()
        if (title.isBlank()) {
            val split = filename.split(" - ", limit = 2)
            if (split.size == 2) {
                if (artist.isBlank()) artist = split[0].trim()
                title = split[1].trim()
            } else title = filename
        }
        title = stripAudioFileExtension(title)
        val albumId = item.firstText("album_id", "AlbumID") ?: albumInfo?.firstText("id").orEmpty()
        val albumAudioId = item.firstText(
            "mixsongid", "MixSongID", "EMixSongID", "AlbumAudioID", "album_audio_id", "audio_id", "Audioid",
        ).orEmpty()
        val rawDuration = item.firstLong("timelen", "duration", "timeLength", "time_length", "time_len") ?: 0L
        val durationMs = if (rawDuration > 10_000L) rawDuration else rawDuration * 1_000L
        val artwork = kugouTrackArtwork(item)
        // Kugou's account-playlist endpoints are inconsistent: some expose
        // media_privilege while others use privilege/fee or an explicit VIP flag.
        // Normalize them once so the UI does not depend on the endpoint shape.
        val mediaPrivilege = item.firstLong("media_privilege", "MediaPrivilege", "privilege", "Privilege")
        val fee = item.firstLong("fee", "Fee") ?: 0L
        val explicitVip = item.firstText(
            "vip_required", "vipRequired", "need_vip", "needVip", "only_vip_playable", "onlyVipPlayable",
        )?.lowercase() in setOf("1", "true", "yes", "vip", "svip")
        val requiresVip = (mediaPrivilege ?: 0L) >= 9L || fee > 0L || explicitVip
        return Song(
            id = item.firstLong("mixsongid", "MixSongID", "EMixSongID", "album_audio_id", "audio_id", "Audioid")
                ?: stablePlatformId("KUGOU:$hash"),
            title = title, artist = artist,
            album = item.firstText("album_name", "AlbumName", "remark") ?: albumInfo?.text("name").orEmpty(),
            albumId = albumId.toLongOrNull() ?: stablePlatformId("KUGOU_ALBUM:$albumId"),
            durationMs = durationMs, path = null, dateAddedSec = 0, track = 0,
            source = MusicSource.KUGOU, remoteId = hash, remoteArtworkUrl = artwork,
            catalogArtists = catalog.artists,
            catalogAlbum = catalog.album,
            platformData = buildMap {
                putAll(hashes); put("album_id", albumId); put("album_audio_id", albumAudioId)
                item.firstText("fileid", "file_id")?.let { put("fileid", it) }
                mediaPrivilege?.let {
                    put("media_privilege", it.toString())
                    put("privilege", it.toString())
                }
                if (requiresVip) put("requires_vip", "1")
            },
        )
    }

    private fun kugouTrackArtwork(item: JsonObject): String {
        val trans = item.obj("trans_param")
        val albumInfo = item.obj("albuminfo")
        return normalizeArtwork(
            item.firstText("cover", "imgurl", "image", "album_img", "album_imgurl")
                ?: trans?.text("union_cover")
                ?: albumInfo?.firstText("pic", "cover", "imgurl"),
        )
    }

    private suspend fun kugouVipInfo(cookie: String): JsonObject {
        runCatching {
            val auth = kugouAuth(cookie)
            val now = System.currentTimeMillis().div(1000).toString()
            val params = linkedMapOf(
                "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to auth.edition.appId,
                "clientver" to auth.edition.clientVersion, "clienttime" to now, "token" to auth.token,
                "userid" to auth.userId, "busi_type" to "concept",
            )
            params["signature"] = kugouAndroidSignature(params, "", auth.edition.androidSalt)
            val url = Uri.parse("https://kugouvip.kugou.com/v1/get_union_vip").buildUpon().also { builder ->
                params.forEach { (key, value) -> builder.appendQueryParameter(key, value) }
            }.build().toString()
            executeJson(
                Request.Builder().url(url).get().header("Cookie", kugouRequestCookie(cookie))
                    .header("User-Agent", KUGOU_ANDROID_UA).header("dfid", auth.dfid)
                    .header("clienttime", now).header("mid", auth.mid).header("kg-rc", "1")
                    .header("kg-thash", "5d816a0").header("kg-rec", "1")
                    .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F").build(),
            )
        }.getOrNull()?.let { root ->
            if (kugouVipState(root, KugouClientEdition.fromCookie(cookie)).first) return root
        }
        return executeJson(
            Request.Builder().url("https://vip.kugou.com/recharge/roleinfo").get()
                .header("Cookie", kugouRequestCookie(cookie)).header("Accept", "*/*")
                .header("Referer", "https://www.kugou.com/").header("User-Agent", KUGOU_PC_UA)
                .build(),
        )
    }

    /** first=状态可验证，second=当前为 VIP。 */
    private fun kugouVipState(root: JsonObject, edition: KugouClientEdition): Pair<Boolean, Boolean> {
        val errorCode = root.firstLong("error_code")
        val legacyKnown = root.firstLong("errno") == 0L && errorCode == 0L
        val mobileKnown = root.firstLong("status") in setOf(1L, 200L) && (errorCode == null || errorCode == 0L)
        val known = legacyKnown || mobileKnown
        if (!known) return false to false
        val legacyVip = legacyKnown &&
            (root.firstLong("vipRemains") ?: 0L) > 0L &&
            (root.firstLong("isExpiredMember") ?: 1L) == 0L &&
            (root.firstLong("role") ?: 0L) != 0L
        if (edition == KugouClientEdition.STANDARD && mobileKnown) {
            val data = root["data"] as? JsonObject
            val flag = data?.firstText("is_vip") ?: root.firstText("is_vip")
            return (flag != null) to (flag in setOf("1", "true"))
        }
        val mobileValue = findMaxLong(root, setOf(
            "vip_type", "vipType", "viptype", "is_vip", "svip", "vip", "vip_level",
            "music_vip_level", "union_vip_type",
        )) ?: 0L
        val mobileFlag = findText(root, setOf("isVip", "is_vip", "vipFlag", "vipflag"))?.lowercase()
        return true to (legacyVip || mobileValue > 0L || mobileFlag in setOf("true", "yes"))
    }

    private suspend fun kugouAndroidPost(
        endpoint: String,
        router: String?,
        body: JsonObject,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
        failureMessage: String = "酷狗请求失败",
        extraHeaders: Map<String, String> = emptyMap(),
        requestClient: OkHttpClient = client,
        readOnly: Boolean = false,
    ): JsonObject {
        val auth = kugouAuth(cookie)
        val now = System.currentTimeMillis().div(1000).toString()
        val params = linkedMapOf(
            "dfid" to auth.dfid, "mid" to auth.mid, "uuid" to "-", "appid" to auth.edition.appId,
            "clientver" to auth.edition.clientVersion, "clienttime" to now, "token" to auth.token, "userid" to auth.userId,
        )
        params.putAll(extraParams)
        params["signature"] = kugouAndroidSignature(params, body.toString(), auth.edition.androidSalt)
        val url = Uri.parse(endpoint).buildUpon().also { builder ->
            params.forEach { (key, value) -> builder.appendQueryParameter(key, value) }
        }.build().toString()
        val rawBody = body.toString().toRequestBody(JSON)
        val request = Request.Builder().url(url).post(if (requestClient === albumCollectionWriteClient)
            albumCollectionOneShotBody(rawBody) else rawBody)
            .header("Cookie", kugouRequestCookie(cookie)).header("Content-Type", "application/json")
            .header("User-Agent", KUGOU_ANDROID_UA).header("dfid", auth.dfid)
            .header("clienttime", now).header("mid", auth.mid).header("kg-rc", "1")
            .header("kg-thash", "5d816a0").header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
            .apply {
                router?.let { header("x-router", it) }
                extraHeaders.forEach { (key, value) -> header(key, value) }
            }.build()
        val result = if (readOnly) executeKugouReadJson(request, failureMessage, requestClient)
            else executeKugouJson(request, failureMessage, requestClient)
        return result.also { checkKugouApiSuccess(it, failureMessage) }
    }

    private suspend fun kugouCreatePlaylist(name: String): PlatformPlaylist? {
        val cookie = requireCookie(MusicSource.KUGOU)
        val auth = kugouAuth(cookie)
        val body = buildJsonObject {
            put("userid", auth.userId)
            put("token", auth.token)
            put("total_ver", 0)
            put("name", name)
            put("type", 0)
            put("source", 1)
            put("is_pri", 0)
            put("list_create_gid", "")
            put("from_shupinmv", 0)
        }
        val response = kugouAndroidPost(
            endpoint = "https://gateway.kugou.com/cloudlist.service/v5/add_list",
            router = null,
            body = body,
            cookie = cookie,
            extraParams = mapOf(
                "last_time" to System.currentTimeMillis().div(1000).toString(),
                "last_area" to "gztx",
            ),
            failureMessage = "酷狗歌单创建失败",
        )
        val listId = findLong(response, setOf("listid", "list_id", "listId"))
            ?.takeIf { it > 0L }
            ?: return null
        return PlatformPlaylist(
            source = MusicSource.KUGOU,
            id = "$KUGOU_CLOUD_PREFIX$listId",
            name = findText(response, setOf("name", "listname"))?.ifBlank { name } ?: name,
            writable = true,
            platformData = mapOf("listid" to listId.toString()),
            owned = true,
        )
    }

    private data class KugouPlaylistCiphertext(
        val seed: String,
        val encodedBody: String,
    )

    private suspend fun kugouDeletePlaylist(playlist: PlatformPlaylist, cookie: String) {
        check(
            playlist.source == MusicSource.KUGOU && playlist.owned &&
                playlist.writable && !playlist.favorite,
        ) { "该酷狗音乐歌单不能删除" }
        val listId = (playlist.platformData["listid"]
            ?: playlist.id.removePrefix(KUGOU_CLOUD_PREFIX)
                .takeIf { playlist.id.startsWith(KUGOU_CLOUD_PREFIX) })
            ?.toLongOrNull()?.takeIf { it > 0L }
            ?: error("酷狗音乐歌单缺少可写 listid，请刷新后重试")
        deleteKugouCloudList(listId, cookie)
    }

    /** The listid is from this account's actual catalogue; it is never an album id. */
    private suspend fun deleteKugouCloudList(listId: Long, cookie: String, albumCollection: Boolean = false) {
        val auth = kugouAuth(cookie)
        val plainBody = buildJsonObject {
            put("listid", listId)
            put("total_ver", 0)
            put("type", 1)
        }.toString()
        val encrypted = kugouPlaylistEncrypt(plainBody)
        val rsaPayload = buildJsonObject {
            put("aes", encrypted.seed)
            put("uid", auth.userId)
            put("token", auth.token)
        }.toString()
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.ENCRYPT_MODE, KUGOU_DELETE_PUBLIC_KEY)
        }.doFinal(rsaPayload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }

        val now = System.currentTimeMillis().div(1000).toString()
        val params = linkedMapOf(
            "dfid" to auth.dfid,
            "mid" to auth.mid,
            "uuid" to "-",
            "appid" to auth.edition.appId,
            "clientver" to auth.edition.clientVersion,
            "clienttime" to now,
            "token" to auth.token,
            "userid" to auth.userId,
            "key" to md5(auth.edition.appId + auth.edition.androidSalt + auth.edition.clientVersion + now),
            "last_area" to "gztx",
            "last_time" to now,
            "p" to rsa,
        )
        params["signature"] = kugouAndroidSignature(
            params = params,
            body = encrypted.encodedBody,
            salt = auth.edition.androidSalt,
        )
        val url = Uri.parse("https://gateway.kugou.com/v2/delete_list").buildUpon().also { builder ->
            params.forEach { (key, value) -> builder.appendQueryParameter(key, value) }
        }.build().toString()
        val request = Request.Builder().url(url)
            .post(if (albumCollection) albumCollectionOneShotBody(encrypted.encodedBody.toRequestBody(FORM_TEXT))
                else encrypted.encodedBody.toRequestBody(FORM_TEXT))
            .header("Cookie", kugouRequestCookie(cookie))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            .header("x-router", "cloudlist.service.kugou.com")
            .header("User-Agent", KUGOU_ANDROID_UA)
            .header("dfid", auth.dfid)
            .header("clienttime", now)
            .header("mid", auth.mid)
            .header("kg-rc", "1")
            .header("kg-thash", "5d816a0")
            .header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
            .build()
        val response = executeKugouPlaylistDelete(request, encrypted.seed,
            if (albumCollection) albumCollectionWriteClient else client)
        if (albumCollection) requireKugouAlbumMutationAck(response)
        else checkKugouApiSuccess(response, "酷狗歌单删除失败")
    }

    private fun kugouPlaylistEncrypt(plainText: String): KugouPlaylistCiphertext {
        val seed = buildString(6) {
            repeat(6) { append(('a'.code + KUGOU_DELETE_RANDOM.nextInt(26)).toChar()) }
        }
        val digest = md5(seed)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(digest.substring(0, 16).toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(digest.substring(16, 32).toByteArray(Charsets.UTF_8)),
            )
        }
        return KugouPlaylistCiphertext(
            seed = seed,
            encodedBody = Base64.getEncoder().encodeToString(cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))),
        )
    }

    private suspend fun executeKugouPlaylistDelete(
        request: Request,
        seed: String,
        requestClient: OkHttpClient = client,
    ): JsonObject = withContext(Dispatchers.IO) {
        requestClient.newCall(request).execute().use { response ->
            val encrypted = response.body?.bytes() ?: byteArrayOf()
            check(response.isSuccessful) { "酷狗歌单删除失败（HTTP ${response.code}）" }
            val ssaCode = response.header("ssa-code")
            check(ssaCode.isNullOrBlank()) {
                "酷狗歌单删除失败：酷狗要求安全验证，请重新登录酷狗后重试"
            }
            check(encrypted.isNotEmpty()) { "酷狗歌单删除失败：酷狗未返回结果" }
            val digest = md5(seed)
            val decoded = runCatching {
                Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                    init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(digest.substring(0, 16).toByteArray(Charsets.UTF_8), "AES"),
                        IvParameterSpec(digest.substring(16, 32).toByteArray(Charsets.UTF_8)),
                    )
                    String(doFinal(encrypted), Charsets.UTF_8)
                }
            }.getOrElse { error("酷狗歌单删除失败：酷狗返回格式无效") }
            runCatching { json.parseToJsonElement(decoded) as? JsonObject }
                .getOrNull()
                ?: error("酷狗歌单删除失败：酷狗返回格式无效")
        }
    }

    private suspend fun kugouSetLiked(song: Song, liked: Boolean, cookie: String): String {
        val favorite = cachedPlaylists(MusicSource.KUGOU).firstOrNull { it.favorite }
            ?: loadPlaylists(MusicSource.KUGOU).firstOrNull { it.favorite }
            ?: error("未找到酷狗“我喜欢”歌单（is_def=2）")
        check(session(MusicSource.KUGOU).first()?.userId == inspectSession(MusicSource.KUGOU, cookie).userId) {
            "音乐账号已切换，请重试"
        }
        return if (liked) kugouAdd(favorite, song, cookie)
        else {
            val auth = kugouAuth(cookie)
            val rawListId = favorite.platformData["listid"].orEmpty()
            check(rawListId.isNotBlank()) { "酷狗我喜欢缺少当前账号的可写 listid，未执行删除" }
            check(rawListId.all(Char::isDigit)) { "酷狗“我喜欢”歌单 ID 无效：$rawListId" }
            val fileId = song.platformData["fileid"]
                ?: kugouFindFileId(favorite.id, song.remoteId.orEmpty(), cookie)
                ?: error("酷狗收藏歌单中未找到该歌曲，未执行删除")
            val numericFileId = fileId.toLongOrNull() ?: error("酷狗歌曲文件 ID 无效：$fileId")
            val body = buildJsonObject {
                put("listid", rawListId); put("userid", auth.userId)
                put("token", auth.token); put("type", 0); put("list_ver", 0)
                put("data", buildJsonArray { add(buildJsonObject { put("fileid", numericFileId) }) })
            }
            val response = kugouAndroidPost(
                    "https://gateway.kugou.com/v4/delete_songs",
                    "cloudlist.service.kugou.com",
                    body,
                    cookie,
                    failureMessage = "酷狗取消喜欢失败",
                )
            kugouResponseSummary(response).also {
                Log.i("KugouCloudWrite", "unlike list=…${rawListId.takeLast(6)} android-lite $it")
            }
        }
    }

    private suspend fun kugouFindFileId(listId: String, targetHash: String, cookie: String): String? {
        val auth = kugouAuth(cookie)
        val rawListId = kugouListId(listId)
        check(rawListId.all(Char::isDigit)) { "酷狗歌单 ID 无效：$rawListId" }
        suspend fun page(page: Int): Pair<JsonArray, Int> {
            val body = buildJsonObject {
                put("listid", rawListId); put("userid", auth.userId)
                put("area_code", 1); put("pagesize", 50); put("page", page); put("type", 0)
                put("token", auth.token); put("allplatform", 1); put("show_cover", 1)
            }
            val root = kugouAndroidPost(
                "https://gateway.kugou.com/v4/get_list_all_file",
                "cloudlist.service.kugou.com",
                body,
                cookie,
                failureMessage = "酷狗歌单回读失败",
            )
            val rows = root.obj("data")?.let { findFirstArray(it, setOf("info", "songs", "file")) }
                ?: findFirstArray(root, setOf("info", "songs", "file"))
            val total = root.obj("data")?.numberOf("count", "total") ?: 0
            return rows to total
        }
        val (firstRows, total) = page(1)
        val lastPage = ((total.coerceAtLeast(firstRows.size) + 49) / 50).coerceAtLeast(1)
        val pageOrder = buildList {
            for (value in lastPage downTo 1) add(value)
        }
        for (pageNumber in pageOrder) {
            val rows = if (pageNumber == 1) firstRows else page(pageNumber).first
            rows.forEach { raw ->
                val item = raw as? JsonObject ?: return@forEach
                val trans = item.obj("trans_param")
                val hashes = listOfNotNull(
                    item.text("hash"), item.text("filehash"), item.text("FileHash"),
                    item.text("SQFileHash"), item.text("HQFileHash"), item.text("ResFileHash"),
                    trans?.text("ogg_320_hash"), trans?.text("ogg_128_hash"),
                )
                if (hashes.any { it.equals(targetHash, ignoreCase = true) }) {
                    return item.text("fileid") ?: item.text("file_id") ?: item.text("id")
                }
            }
        }
        return null
    }

    private suspend fun kugouAdd(playlist: PlatformPlaylist, song: Song, cookieOverride: String? = null): String {
        val cookie = cookieOverride ?: requireCookie(MusicSource.KUGOU)
        val auth = kugouAuth(cookie)
        val rawListId = playlist.platformData["listid"].orEmpty()
        check(rawListId.isNotBlank()) { "酷狗歌单缺少当前账号的可写 listid，未执行添加" }
        check(rawListId.all(Char::isDigit)) { "酷狗歌单 ID 无效：$rawListId" }
        val writeHash = song.platformData["hash"] ?: song.platformData["file_hash"] ?: song.remoteId.orEmpty()
        check(writeHash.length == 32) { "酷狗歌曲缺少有效 Hash，未执行添加" }
        val albumId = song.platformData["album_id"]?.toLongOrNull() ?: 0L
        val mixSongId = song.platformData["album_audio_id"]?.toLongOrNull() ?: 0L
        val resource = buildJsonObject {
            put("number", 1); put("name", song.title); put("hash", writeHash.lowercase())
            put("size", 0); put("sort", 0); put("timelen", song.durationMs)
            put("bitrate", 0); put("album_id", albumId); put("mixsongid", mixSongId)
        }
        val body = buildJsonObject {
            put("userid", auth.userId); put("token", auth.token); put("listid", rawListId)
            put("list_ver", 0); put("type", 0); put("slow_upload", 1); put("scene", "false;null")
            put("data", buildJsonArray { add(resource) })
        }
        val response = kugouAndroidPost(
            "https://gateway.kugou.com/cloudlist.service/v6/add_song",
            null,
            body,
            cookie,
            extraParams = mapOf(
                "last_time" to System.currentTimeMillis().div(1000).toString(),
                "last_area" to "gztx",
            ),
            failureMessage = "酷狗歌单添加失败",
        )
        return kugouResponseSummary(response).also {
            Log.i("KugouCloudWrite", "add list=…${rawListId.takeLast(6)} android-lite $it")
        }
    }

    private data class KugouRemoval(val fileId: String, val responseSummary: String)

    private suspend fun kugouRemove(playlist: PlatformPlaylist, song: Song, cookieOverride: String? = null): KugouRemoval {
        val cookie = cookieOverride ?: requireCookie(MusicSource.KUGOU)
        val auth = kugouAuth(cookie)
        val rawListId = playlist.platformData["listid"].orEmpty()
        check(rawListId.isNotBlank()) { "酷狗歌单缺少当前账号的可写 listid，未执行删除" }
        check(rawListId.all(Char::isDigit)) { "酷狗歌单 ID 无效：$rawListId" }
        val fileId = song.platformData["fileid"]
            ?: kugouFindFileId(playlist.id, song.remoteId.orEmpty(), cookie)
            ?: error("酷狗歌单中未找到该歌曲，未执行删除")
        val numericFileId = fileId.toLongOrNull() ?: error("酷狗歌曲文件 ID 无效：$fileId")
        val body = buildJsonObject {
            put("listid", rawListId); put("userid", auth.userId)
            put("token", auth.token); put("type", 0); put("list_ver", 0)
            put("data", buildJsonArray { add(buildJsonObject { put("fileid", numericFileId) }) })
        }
        val response = kugouAndroidPost(
            "https://gateway.kugou.com/v4/delete_songs",
            "cloudlist.service.kugou.com",
            body,
            cookie,
            failureMessage = "酷狗歌单删除失败",
        )
        val summary = kugouResponseSummary(response)
        Log.i("KugouCloudWrite", "remove list=…${rawListId.takeLast(6)} android-lite $summary")
        return KugouRemoval(fileId, summary)
    }

    private fun kugouListId(value: String): String {
        val raw = value.removePrefix(KUGOU_CLOUD_PREFIX)
        return parseKugouCloudListId(raw).ifBlank { raw }
    }

    private suspend fun loadQishuiPlaylists(): List<PlatformPlaylist> {
        val cookie = requireCookie(MusicSource.QISHUI)
        val me = qishuiGet("/luna/pc/me", emptyMap(), cookie)
        val userId = findText(me, setOf("user_id", "userId", "uid", "id")) ?: error("汽水账号资料缺少用户 ID")
        val root = qishuiGet("/luna/pc/user/playlist", mapOf("user_id" to userId, "cursor" to "", "count" to "50"), cookie)
        val rows = findFirstArray(root, setOf("playlists", "playlist", "items", "list"))
        return rows.mapNotNull { raw ->
            val item = raw as? JsonObject ?: return@mapNotNull null
            val id = item.text("playlist_id") ?: item.text("id") ?: return@mapNotNull null
            val name = item.text("title") ?: item.text("name") ?: return@mapNotNull null
            PlatformPlaylist(MusicSource.QISHUI, id, name, item.number("media_count"))
        }.distinctBy { it.id }
    }

    private suspend fun refreshQishuiSession(base: PlatformSession, cookie: String): PlatformSession {
        val root = qishuiGet("/luna/pc/me", emptyMap(), cookie)
        val data = root.obj("data") ?: root
        val profile = listOf("my_info", "myInfo", "user", "user_info", "userInfo", "account", "me")
            .firstNotNullOfOrNull { data.obj(it) }
            ?: data
        val userId = profile.firstText("id", "user_id", "userId", "uid", "sec_uid", "open_id")
            ?: data.firstText("user_id", "userId", "uid", "id")
            ?: base.userId
        val nickname = profile.firstText(
            "nickname", "nick_name", "nickName", "display_name", "displayName", "name", "public_name", "douyin_id",
        ) ?: base.nickname
        val avatar = profile.firstText(
            "larger_avatar_url", "medium_avatar_url", "avatar_url", "avatarUrl", "avatar", "user_avatar", "pic", "icon",
        )?.let(::normalizeArtwork).orEmpty().ifBlank { base.avatarUrl }
        val vipValue = findLong(
            profile,
            setOf("vip_type", "vipType", "vip_level", "vipLevel", "member_type", "memberType", "is_vip"),
        )
        return base.copy(
            loggedIn = true,
            writeReady = true,
            userId = userId,
            nickname = nickname,
            avatarUrl = avatar,
            vipType = vipValue?.toInt()?.coerceAtLeast(0) ?: base.vipType,
            vipKnown = vipValue != null || base.vipKnown,
            message = "",
        )
    }

    /** Normalizes both flat search fields and KMR's nested `audio_info` aliases. */
    private fun kugouResourceData(item: JsonObject): Map<String, String> {
        val containers = listOfNotNull(
            item,
            item.obj("audio_info"),
            item.obj("base"),
            item.obj("song_info"),
            item.obj("track_info"),
        )
        fun pick(vararg keys: String): String? = containers.firstNotNullOfOrNull { container ->
            container.firstText(*keys)?.takeIf { it.length == 32 }
        }
        val goods = containers.flatMap { container ->
            container.array("relate_goods")?.mapNotNull { it as? JsonObject }.orEmpty()
        }
        fun relatedHash(quality: PlaybackQuality) = goods.firstNotNullOfOrNull { good ->
            val detected = classifyKugouRelatedQuality(
                bitrate = good.firstLong("bitrate", "bit_rate", "Bitrate", "BitRate"),
                level = good.firstText("level", "quality", "quality_level", "qualityLevel", "format"),
            )
            good.firstText("hash", "Hash", "file_hash", "FileHash")
                ?.takeIf { detected == quality && it.length == 32 }
        }
        val standard = pick(
            "FileHash", "filehash", "file_hash", "hash_128", "Hash_128", "hash", "Hash",
        ) ?: relatedHash(PlaybackQuality.STANDARD)
        val hq = pick(
            "HQFileHash", "hqfilehash", "hq_hash", "hash_320", "320hash", "HQHash", "Hash_320",
        ) ?: relatedHash(PlaybackQuality.HIGH)
        val sq = pick(
            "SQFileHash", "sqfilehash", "sq_hash", "hash_flac", "sqhash", "SQHash", "Hash_flac",
        ) ?: relatedHash(PlaybackQuality.LOSSLESS)
        val res = pick(
            "ResFileHash", "resfilehash", "res_hash", "hash_high", "hash_hires", "Hash_high",
        ) ?: relatedHash(PlaybackQuality.HI_RES)
        val trans = containers.firstNotNullOfOrNull { it.obj("trans_param") }
        return buildMap {
            standard?.let {
                put("hash", it)
                put("file_hash", it)
            }
            hq?.let { put("hq_hash", it) }
            sq?.let { put("sq_hash", it) }
            res?.let { put("res_hash", it) }
            trans?.text("ogg_320_hash")?.takeIf { it.length == 32 }?.let { put("ogg_320_hash", it) }
            trans?.text("ogg_128_hash")?.takeIf { it.length == 32 }?.let { put("ogg_128_hash", it) }
        }
    }

    private suspend fun qishuiSetLiked(song: Song, liked: Boolean) {
        val id = song.remoteId ?: error("缺少汽水歌曲 ID")
        qishuiPost(if (liked) "/luna/pc/me/collection/media" else "/luna/pc/me/collection/media/delete",
            buildJsonObject { put("media", buildJsonArray { add(buildJsonObject { put("type", "track"); put("id", id) }) }); put("scene", "") })
    }

    private suspend fun qishuiAdd(playlistId: String, song: Song) {
        val id = song.remoteId ?: error("缺少汽水歌曲 ID")
        qishuiPost("/luna/pc/me/playlist/media/append", buildJsonObject {
            put("playlist_id", playlistId)
            put("media", buildJsonArray { add(buildJsonObject { put("id", id); put("type", "track") }) })
        })
    }

    private suspend fun qishuiPost(path: String, body: JsonObject) {
        val cookie = requireCookie(MusicSource.QISHUI)
        val url = qishuiUrl(path, emptyMap())
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON))
            .header("Cookie", cookie).header("Referer", "https://www.qishui.com/")
            .header("User-Agent", QISHUI_UA).header("x-luna-background-type", "foreground")
            .header("x-luna-is-background-req", "0").header("x-luna-is-local-user", "1").build()
        checkApiSuccess(executeJson(request), "汽水音乐写入失败")
    }

    private suspend fun qishuiGet(path: String, extra: Map<String, String>, cookie: String): JsonObject {
        val request = Request.Builder().url(qishuiUrl(path, extra)).get().header("Cookie", cookie)
            .header("User-Agent", QISHUI_UA).header("x-luna-background-type", "foreground")
            .header("x-luna-is-background-req", "0").header("x-luna-is-local-user", "1").build()
        return executeJson(request)
    }

    private fun qishuiUrl(path: String, extra: Map<String, String>): String {
        val now = System.currentTimeMillis().toString()
        val params = linkedMapOf(
            "aid" to "386088", "app_name" to "luna_pc", "region" to "cn", "geo_region" to "cn",
            "device_id" to now, "iid" to (System.currentTimeMillis() + 1).toString(), "version_name" to "3.3.0",
            "version_code" to "30030000", "channel" to "official", "device_platform" to "windows",
            "device_type" to "Windows", "os_version" to "Windows 11", "fp" to now,
        ) + extra
        val builder = Uri.parse("https://api.qishui.com$path").buildUpon()
        params.forEach { (k, v) -> builder.appendQueryParameter(k, v) }
        return builder.build().toString()
    }

    // These entry points are used only by explicitly classified account reads. Mutation
    // transports below deliberately retain their existing execute/acknowledgement behavior.
    private suspend fun getReadJson(url: String, cookie: String, referer: String): JsonObject =
        executeReadJson(Request.Builder().url(url).get().header("Cookie", cookie).header("Referer", referer).build())

    private suspend fun executeReadJson(request: Request): JsonObject =
        client.readPlatformAccountJson(request, json)

    private suspend fun executeKugouReadJson(request: Request, failureMessage: String,
        requestClient: OkHttpClient = client): JsonObject =
        requestClient.readKugouAccountJson(request, json, failureMessage)

    private suspend fun getJson(url: String, cookie: String, referer: String): JsonObject =
        executeJson(Request.Builder().url(url).get().header("Cookie", cookie).header("Referer", referer).build())

    private suspend fun executeJson(request: Request): JsonObject = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty().trim()
            val text = if (raw.startsWith("{") || raw.startsWith("[")) raw else {
                val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
                if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
            }
            if (!response.isSuccessful) throw MetadataResponseException(response.code, "HTTP ${response.code}: $text")
            json.parseToJsonElement(text) as? JsonObject ?: error("平台返回格式无效")
        }
    }

    /**
     * Executes a Kugou account request without ever surfacing the signed URL or response body.
     * Android account endpoints can return HTTP 200 together with an `ssa-code` header when
     * the account needs a security challenge; treating that response as success would make a
     * local refresh look like a completed cloud mutation.
     */
    private suspend fun executeKugouJson(request: Request, failureMessage: String,
        requestClient: OkHttpClient = client): JsonObject =
        withContext(Dispatchers.IO) {
            requestClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty().trim()
                val text = if (raw.startsWith("{") || raw.startsWith("[")) raw else {
                    val start = raw.indexOf('{')
                    val end = raw.lastIndexOf('}')
                    if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
                }
                if (!response.isSuccessful) throw MetadataResponseException(response.code, "$failureMessage（HTTP ${response.code}）")
                val ssaCode = response.header("ssa-code")
                check(ssaCode.isNullOrBlank()) {
                    "$failureMessage：酷狗要求安全验证（ssa-code=${ssaCode.orEmpty().take(32)}），请重新登录酷狗后重试"
                }
                runCatching { json.parseToJsonElement(text) as? JsonObject }
                    .getOrNull()
                    ?: error("$failureMessage：酷狗返回格式无效")
            }
        }

    private suspend fun refreshQqSession(base: PlatformSession, cookie: String): PlatformSession {
        if (!base.loggedIn) return base
        val url = Uri.parse("https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg").buildUpon().apply {
            linkedMapOf(
                "cid" to "205360838", "userid" to base.userId, "reqfrom" to "1",
                "g_tk" to "5381", "loginUin" to base.userId, "hostUin" to "0",
                "format" to "json", "inCharset" to "utf8", "outCharset" to "utf-8",
                "notice" to "0", "platform" to "yqq.json", "needNewCode" to "0",
            ).forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build().toString()
        val root = executeJson(
            Request.Builder().url(url).get().header("Cookie", cookie)
                .header("Referer", "https://y.qq.com/n/ryqq/profile")
                .header("User-Agent", QQ_PC_UA).build(),
        )
        val playlistProfile = runCatching { qqCreatedPlaylistProfile(cookie) }.getOrNull()
        val nickname = (findText(root, setOf("nick", "nickname", "hostname", "Name"))
            ?: playlistProfile?.let { findText(it, setOf("nick", "nickname", "Name")) })
            ?.let(Uri::decode)?.trim().orEmpty()
        val avatar = (findText(root, setOf("headpic", "avatar", "avatarUrl", "Avatar"))
            ?: playlistProfile?.let { findText(it, setOf("headpic", "avatar", "avatarUrl", "Avatar")) })
            ?.let(::normalizeArtwork).orEmpty()
        val profileVipValue = findMaxLong(root, setOf(
            "vipType", "vip_type", "viptype", "music_vip_level", "green_vip_level", "luxury_vip_level",
        ))
        val profileVipFlag = findText(root, setOf("isVip", "is_vip", "vipFlag", "vipflag"))
            ?.lowercase()
        val vipRoot = runCatching { qqVipInfo(cookie) }.getOrNull()
        val (vipKnownFromApi, isMusicVip) = vipRoot?.let(::qqMusicVipState) ?: (false to false)
        val vipKnown = vipKnownFromApi || profileVipValue != null || profileVipFlag != null || base.vipKnown
        val vipType = when {
            vipKnownFromApi -> if (isMusicVip) 1 else 0
            profileVipValue != null -> profileVipValue.toInt()
            profileVipFlag in setOf("1", "true", "yes") -> 1
            else -> base.vipType
        }
        return base.copy(
            nickname = nickname.ifBlank { base.nickname },
            avatarUrl = avatar.ifBlank { base.avatarUrl },
            vipType = vipType,
            vipKnown = vipKnown,
        )
    }

    private suspend fun qqCreatedPlaylistProfile(cookie: String): JsonObject {
        val map = cookieMap(cookie)
        val authKey = listOf("qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey")
            .firstNotNullOfOrNull { key -> map[key]?.takeIf(String::isNotBlank) }.orEmpty()
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 24); put("cv", 0); put("format", "json")
                put("uin", qqUin(cookie)); put("authst", authKey)
            })
            put("req", buildJsonObject {
                put("module", "music.musicasset.PlaylistBaseRead")
                put("method", "GetPlaylistByUin")
                put("param", buildJsonObject { put("uin", qqUin(cookie)) })
            })
        }
        val request = Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
            .post(payload.toString().toRequestBody(JSON)).header("Cookie", cookie)
            .header("Referer", "https://y.qq.com/").header("User-Agent", QQ_PC_UA).build()
        return executeJson(request)
    }

    private suspend fun qqVipInfo(cookie: String): JsonObject {
        val map = cookieMap(cookie)
        val authKey = listOf("qm_keyst", "qqmusic_key", "music_key", "musickey", "p_skey", "skey")
            .firstNotNullOfOrNull { key -> map[key]?.takeIf(String::isNotBlank) }.orEmpty()
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 24); put("cv", 0); put("format", "json")
                put("uin", qqUin(cookie)); put("authst", authKey)
            })
            put("req", buildJsonObject {
                put("module", "VipLogin.VipLoginInter")
                put("method", "vip_login_base")
                put("param", buildJsonObject {})
            })
        }
        val request = Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
            .post(payload.toString().toRequestBody(JSON)).header("Cookie", cookie)
            .header("Referer", "https://y.qq.com/").header("User-Agent", QQ_PC_UA).build()
        return executeJson(request)
    }

    private suspend fun refreshKugouSession(base: PlatformSession, cookie: String): PlatformSession {
        if (!base.loggedIn) return base
        val root = kugouVipInfo(cookie)
        val (responseKnown, isVip) = kugouVipState(root, KugouClientEdition.fromCookie(cookie))
        return base.copy(
            vipType = if (isVip) 1 else 0,
            vipKnown = responseKnown,
        )
    }

    private fun inspectSession(source: MusicSource, cookie: String): PlatformSession {
        val map = cookieMap(cookie)
        return when (source) {
            MusicSource.QQ -> {
                val uin = qqUin(cookie)
                val key = map["qm_keyst"] ?: map["qqmusic_key"] ?: map["music_key"] ?: map["musickey"]
                    ?: map["p_skey"] ?: map["skey"]
                val nickname = qqCookieNickname(map, uin)
                val avatar = listOf("qqmusic_avatar", "avatar", "avatarUrl", "headpic")
                    .firstNotNullOfOrNull { map[it]?.takeIf(String::isNotBlank) }
                    ?.let(Uri::decode)?.let(::normalizeArtwork)
                    ?: uin.takeIf(String::isNotBlank)?.let { "https://q1.qlogo.cn/g?b=qq&nk=$it&s=100" }.orEmpty()
                val vipRaw = listOf("vipType", "vip_type", "viptype")
                    .firstNotNullOfOrNull { keyName -> map[keyName]?.toIntOrNull() }
                PlatformSession(source, uin.isNotBlank() && !key.isNullOrBlank(), !map["qm_keyst"].isNullOrBlank(), uin,
                    if (uin.isBlank() || key.isNullOrBlank()) "QQ 扫码登录票据不完整" else if (map["qm_keyst"].isNullOrBlank()) "已登录，但缺少 QQ 音乐播放票据 qm_keyst" else "",
                    nickname = nickname,
                    avatarUrl = avatar,
                    vipType = vipRaw ?: 0,
                    vipKnown = vipRaw != null,
                )
            }
            MusicSource.KUGOU -> runCatching { kugouAuth(cookie) }.fold(
                {
                    val nickname = listOf("nickname", "username", "nick", "user_name")
                        .firstNotNullOfOrNull { key -> map[key]?.takeIf(String::isNotBlank) }
                        ?.let(::decodeKugouCookieValue).orEmpty()
                    val avatar = listOf("pic", "avatar", "avatarUrl", "headpic", "user_pic")
                        .firstNotNullOfOrNull { key -> map[key]?.takeIf(String::isNotBlank) }
                        ?.let(::decodeKugouCookieValue)?.let(::normalizeArtwork).orEmpty()
                    val vipRaw = listOf("vip_type", "vipType", "viptype", "role")
                        .firstNotNullOfOrNull { key -> map[key]?.toIntOrNull() }
                    PlatformSession(
                        source, true, true, it.userId,
                        nickname = nickname,
                        avatarUrl = avatar,
                        vipType = vipRaw ?: 0,
                        vipKnown = vipRaw != null,
                        kugouEdition = KugouClientEdition.fromStoredValue(map[KugouClientEdition.CookieKey]),
                    )
                },
                { PlatformSession(source, false, false, message = it.message.orEmpty()) },
            )
            MusicSource.QISHUI -> {
                val logged = listOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt", "uid_tt", "uid_tt_ss").any { !map[it].isNullOrBlank() }
                PlatformSession(source, logged, logged, message = if (logged) "" else "请使用汽水音乐扫码登录")
            }
            else -> PlatformSession(source, false, false)
        }
    }

    private suspend fun requireCookie(source: MusicSource, expectedOwner: String? = null): String {
        val cookie = decryptCookie(context.platformAccountStore.data.first(), source)
        check(cookie.isNotBlank()) { "请先登录${source.displayName}" }
        // Validate the same immutable cookie that will be sent, after the DataStore suspension.
        check(expectedOwner == null || (expectedOwner.isNotBlank() && inspectSession(source, cookie).userId == expectedOwner)) {
            "音乐账号已切换，请重试"
        }
        return cookie
    }

    private fun decryptCookie(prefs: Preferences, source: MusicSource): String =
        prefs[keyFor(source)]?.let { runCatching { crypto.decrypt(it) }.getOrDefault("") }.orEmpty()

    private fun keyFor(source: MusicSource) = when (source) {
        MusicSource.QQ -> Keys.QQ
        MusicSource.KUGOU -> Keys.KUGOU
        MusicSource.QISHUI -> Keys.QISHUI
        else -> error("Unsupported cookie source")
    }

    private fun kugouEditionKey(edition: KugouClientEdition) = when (edition) {
        KugouClientEdition.STANDARD -> Keys.KUGOU_STANDARD
        KugouClientEdition.CONCEPT -> Keys.KUGOU_CONCEPT
    }

    private fun normalizeCookies(parts: List<String>): String {
        val merged = linkedMapOf<String, String>()
        parts.flatMap { it.split(';') }.forEach { raw ->
            val i = raw.indexOf('='); if (i <= 0) return@forEach
            val name = raw.substring(0, i).trim(); val value = raw.substring(i + 1).trim()
            if (name.isNotBlank() && value.isNotBlank()) merged[name] = value
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun qqUin(cookie: String): String {
        val map = cookieMap(cookie)
        return listOf("wxuin", "uin", "qqmusic_uin", "musicid", "userid")
            .firstNotNullOfOrNull { map[it]?.takeIf(String::isNotBlank) }.orEmpty()
            .removePrefix("o").trimStart('0').filter(Char::isDigit)
    }

    private fun qqGtk(cookie: String): Long {
        val values = cookieMap(cookie)
        return qqGtkHash(values["p_skey"] ?: values["skey"].orEmpty())
    }

    private fun qqCookieNickname(values: Map<String, String>, uin: String): String {
        val padded = uin.takeIf(String::isNotBlank)?.let { "0$it" }.orEmpty()
        val keys = listOf("ptnick_$uin", "ptnick_$padded", "ptnick", "nick", "nickname", "qq_nickname")
        val value = keys.firstNotNullOfOrNull { key -> values[key]?.takeIf(String::isNotBlank) }
            ?: values.entries.firstOrNull { (key, value) -> key.startsWith("ptnick_", true) && value.isNotBlank() }?.value
        return value?.let(Uri::decode)?.trim().orEmpty()
    }
    private fun Song.platformKey() = stableKey
    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.array(key: String) = this[key] as? JsonArray
    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.number(key: String) = this[key]?.jsonPrimitive?.intOrNull ?: 0
    private fun JsonObject.numberOf(vararg keys: String) = keys.firstNotNullOfOrNull {
        this[it]?.jsonPrimitive?.intOrNull
    } ?: 0
    private fun JsonObject.firstText(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
        text(key)?.trim()?.takeIf(String::isNotBlank)
    }
    private fun JsonObject.firstLong(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
        this[key]?.jsonPrimitive?.longOrNull ?: text(key)?.toLongOrNull()
    }
    private fun normalizeArtwork(value: String?): String = value.orEmpty().trim().replace("{size}", "500").let {
        when {
            it.startsWith("//") -> "https:$it"
            it.startsWith("http://") -> "https://${it.removePrefix("http://")}"
            else -> it
        }
    }

    private fun findFirstArray(element: JsonElement, keys: Set<String>): JsonArray {
        if (element is JsonObject) {
            keys.forEach { key -> (element[key] as? JsonArray)?.let { if (it.isNotEmpty()) return it } }
            element.values.forEach { child -> findFirstArray(child, keys).let { if (it.isNotEmpty()) return it } }
        }
        if (element is JsonArray) element.forEach { child -> findFirstArray(child, keys).let { if (it.isNotEmpty()) return it } }
        return JsonArray(emptyList())
    }

    private fun findText(element: JsonElement, keys: Set<String>): String? {
        if (element is JsonObject) {
            keys.forEach { key -> (element[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let { return it } }
            element.values.forEach { child -> findText(child, keys)?.let { return it } }
        }
        return null
    }

    private fun findLong(element: JsonElement, keys: Set<String>): Long? {
        if (element is JsonObject) {
            keys.forEach { key ->
                val value = element[key] as? JsonPrimitive
                (value?.longOrNull ?: value?.contentOrNull?.toLongOrNull())?.let { return it }
            }
            element.values.forEach { child -> findLong(child, keys)?.let { return it } }
        }
        if (element is JsonArray) {
            element.forEach { child -> findLong(child, keys)?.let { return it } }
        }
        return null
    }

    private fun findMaxLong(element: JsonElement, keys: Set<String>): Long? {
        val values = mutableListOf<Long>()
        fun visit(value: JsonElement) {
            when (value) {
                is JsonObject -> {
                    keys.forEach { key ->
                        val primitive = value[key] as? JsonPrimitive
                        (primitive?.longOrNull ?: primitive?.contentOrNull?.toLongOrNull())?.let(values::add)
                    }
                    value.values.forEach(::visit)
                }
                is JsonArray -> value.forEach(::visit)
                else -> Unit
            }
        }
        visit(element)
        return values.maxOrNull()
    }

    private fun jsonContainsExactText(element: JsonElement, target: String): Boolean {
        if (target.isBlank()) return false
        return when (element) {
            is JsonPrimitive -> element.contentOrNull == target
            is JsonObject -> element.entries.any { (key, value) -> key == target || jsonContainsExactText(value, target) }
            is JsonArray -> element.any { jsonContainsExactText(it, target) }
        }
    }

    private fun checkApiSuccess(root: JsonObject, message: String) {
        val code = root["code"]?.jsonPrimitive?.longOrNull ?: root["status"]?.jsonPrimitive?.longOrNull
            ?: root["status_code"]?.jsonPrimitive?.longOrNull ?: 0L
        check(code == 0L || code == 1L || code == 200L) { "$message（code=$code）" }
    }

    private fun checkKugouApiSuccess(root: JsonObject, message: String) {
        val data = root.obj("data")
        val status = root.firstLong("status") ?: data?.firstLong("status")
        val errorCode = root.firstLong("error_code", "errcode", "errorCode")
            ?: data?.firstLong("error_code", "errcode", "errorCode")
        val detail = root.firstText("error", "msg", "message")
            ?: data?.firstText("error", "msg", "message")
            ?: ""
        check(kugouApiResponseSucceeded(root)) {
            buildString {
                append(message)
                if (detail.isNotBlank()) append("：").append(detail)
                else append("（status=").append(status).append(", code=").append(errorCode).append(')')
            }
        }
    }

    /** Safe response receipt for UI diagnostics: never includes URL, token, cookie, or response body. */
    private fun kugouResponseSummary(root: JsonObject): String {
        val data = root.obj("data")
        val status = root.firstLong("status") ?: data?.firstLong("status")
        val errorCode = root.firstLong("error_code", "errcode", "errorCode")
            ?: data?.firstLong("error_code", "errcode", "errorCode")
        val message = (root.firstText("error", "msg", "message")
            ?: data?.firstText("error", "msg", "message"))
            ?.replace(Regex("(?i)(token|signature|cookie)=[^&;\\s]+"), "$1=***")
            ?.take(120)
            .orEmpty()
        return buildList {
            status?.let { add("status=$it") }
            errorCode?.let { add("code=$it") }
            if (message.isNotBlank()) add(message)
        }.ifEmpty { listOf("酷狗未返回业务状态码") }.joinToString(", ")
    }

    private fun md5(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun stablePlatformId(value: String) = md5(value).take(15).toLong(16)

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val FORM_TEXT = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
        val KUGOU_DELETE_RANDOM = SecureRandom()
        val KUGOU_DELETE_PUBLIC_KEY by lazy {
            val encoded = Base64.getDecoder().decode(KUGOU_LITE_RSA_PUBLIC_KEY)
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded))
        }
        const val QISHUI_UA = "LunaPC/3.3.0(359450208)"
        const val QQ_FAVORITES_ID = "profile:favorites"
        const val QQ_DIR_PREFIX = "profile:dir:"
        const val KUGOU_CLOUD_PREFIX = "cloudlist:"
        const val PLAYLIST_CACHE_MS = 10 * 60_000L
        const val PLAYLIST_SONG_CACHE_MS = 10 * 60_000L
        const val DAILY_SONG_CACHE_MS = 10 * 60_000L
        const val KUGOU_LITE_RSA_PUBLIC_KEY =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"
        const val KUGOU_ANDROID_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
        const val KUGOU_PC_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        const val QQ_PC_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

internal class PlatformSecretCrypto {
    private val alias = "songguo_platform_accounts_v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(payload)
    }
    fun decrypt(value: String): String {
        val payload = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
        }
        return String(cipher.doFinal(payload.copyOfRange(12, payload.size)), Charsets.UTF_8)
    }
}
