package com.songguomusic.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.data.model.withoutResolvedPlaybackQuality
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** UI animation playback speed. This does not change audio playback or direct gesture tracking. */
enum class AnimationSpeed(val storedValue: String, val multiplier: Float, val label: String) {
    OFF("off", 0f, "关闭"),
    HALF("0.5", .5f, "0.5倍"),
    THREE_QUARTERS("0.75", .75f, "0.75倍"),
    NORMAL("1.0", 1f, "1.0倍"),
    ONE_AND_QUARTER("1.25", 1.25f, "1.25倍"),
    FAST("1.5", 1.5f, "1.5倍"),
    DOUBLE("2.0", 2f, "2.0倍");

    companion object {
        /** Missing or unrecognized values use the default without changing the saved preferences. */
        fun fromStored(value: String?): AnimationSpeed = entries.firstOrNull { it.storedValue == value } ?: NORMAL
    }
}

/** Auto preserves each surface's existing ink; a custom choice supplies only opaque RGB. */
data class FontColorPreference(val argb: Long? = null) {
    init {
        require(argb == null || argb in 0xFF000000L..0xFFFFFFFFL) {
            "字体颜色必须是不透明 RGB"
        }
    }

    val hexRgb: String?
        get() = argb?.and(0xFFFFFFL)?.toString(16)?.uppercase(Locale.ROOT)?.padStart(6, '0')

    companion object {
        val Auto = FontColorPreference()

        /** Missing, future or incorrectly typed values do not rewrite the stored preference. */
        fun fromStored(value: Any?): FontColorPreference =
            (value as? Long)?.takeIf { it in 0xFF000000L..0xFFFFFFFFL }
                ?.let(::FontColorPreference) ?: Auto

        fun fromHexRgb(input: String): FontColorPreference? {
            val clean = input.trim().removePrefix("#")
            val rgb = clean.takeIf { it.length == 6 && it.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' } }
                ?.toLongOrNull(16) ?: return null
            return FontColorPreference(0xFF000000L or rgb)
        }
    }
}

/** A derived single-song hint. The complete saved queue remains the authority for playback. */
@Serializable
internal data class PlaybackStartupSnapshot(
    val version: Int = 1,
    val index: Int,
    val song: Song,
)

internal fun stableKeyAtIndex(stableKeys: String, index: Int): String? {
    if (index < 0) return null
    var start = 0
    repeat(index) {
        val end = stableKeys.indexOf('\n', start)
        if (end < 0) return null
        start = end + 1
    }
    val end = stableKeys.indexOf('\n', start).takeIf { it >= 0 } ?: stableKeys.length
    return stableKeys.substring(start, end).takeIf { it.isNotEmpty() }
}

internal fun decodePlaybackStartupSong(json: Json, raw: String?, index: Int, stableKeys: String): Song? {
    if (raw.isNullOrEmpty()) return null
    val snapshot = runCatching { json.decodeFromString(PlaybackStartupSnapshot.serializer(), raw) }.getOrNull()
        ?: return null
    if (snapshot.version != 1 || snapshot.index != index || index < 0 ||
        snapshot.song.stableKey != stableKeyAtIndex(stableKeys, index)) return null
    return snapshot.song.withoutResolvedPlaybackQuality()
}

internal fun encodePlaybackStartupSong(json: Json, song: Song, index: Int): String =
    json.encodeToString(PlaybackStartupSnapshot.serializer(), PlaybackStartupSnapshot(
        index = index, song = song.withoutResolvedPlaybackQuality(),
    ))

/** The selected source-image pixels, normalized independently along each bitmap axis. */
data class BackgroundCropRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun valid(): Boolean = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
        left >= 0f && top >= 0f && right <= 1f && bottom <= 1f && left < right && top < bottom

    companion object {
        val FULL = BackgroundCropRect(0f, 0f, 1f, 1f)
    }
}

/** Zoom is relative to the smallest cover scale; the center is in normalized source pixels. */
data class BackgroundCropPose(val zoom: Float = 1f, val centerX: Float = .5f, val centerY: Float = .5f)

/** A cover crop never exposes an area outside the source, even after an interrupted gesture. */
fun backgroundCoverCrop(sourceAspect: Float, frameAspect: Float,
    pose: BackgroundCropPose = BackgroundCropPose()): BackgroundCropRect {
    val (width, height) = cropSize(sourceAspect, frameAspect, boundedZoom(pose.zoom))
    val centerX = finiteOrCenter(pose.centerX).coerceIn(width / 2f, 1f - width / 2f)
    val centerY = finiteOrCenter(pose.centerY).coerceIn(height / 2f, 1f - height / 2f)
    return BackgroundCropRect((centerX - width / 2f).coerceAtLeast(0f),
        (centerY - height / 2f).coerceAtLeast(0f), (centerX + width / 2f).coerceAtMost(1f),
        (centerY + height / 2f).coerceAtMost(1f))
}

/** Initializes this frame from an existing crop, adapting it if the phone aspect has changed. */
fun backgroundCropPoseFromRect(rect: BackgroundCropRect?, sourceAspect: Float,
    frameAspect: Float): BackgroundCropPose {
    val (baseWidth, baseHeight) = cropSize(sourceAspect, frameAspect, 1f)
    if (rect?.valid() != true) return BackgroundCropPose()
    val zoom = boundedZoom(max(baseWidth / (rect.right - rect.left), baseHeight / (rect.bottom - rect.top)))
    return boundedPose(sourceAspect, frameAspect,
        BackgroundCropPose(zoom, (rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
}

/**
 * Pan and centroid are fractions of the actual crop frame, not of the bitmap or screen.
 * The source point under the previous centroid moves to centroid + pan after zooming.
 */
fun transformBackgroundCrop(pose: BackgroundCropPose, sourceAspect: Float, frameAspect: Float,
    zoomChange: Float = 1f, panX: Float = 0f, panY: Float = 0f,
    centroidX: Float = .5f, centroidY: Float = .5f): BackgroundCropPose {
    val before = backgroundCoverCrop(sourceAspect, frameAspect, pose)
    val previousZoom = boundedZoom(pose.zoom)
    val nextZoom = boundedZoom(previousZoom * zoomChange.takeIf { it.isFinite() && it > 0f }.orOne())
    val (nextWidth, nextHeight) = cropSize(sourceAspect, frameAspect, nextZoom)
    val anchorX = finiteOrCenter(centroidX).coerceIn(0f, 1f)
    val anchorY = finiteOrCenter(centroidY).coerceIn(0f, 1f)
    val sourceX = before.left + anchorX * (before.right - before.left)
    val sourceY = before.top + anchorY * (before.bottom - before.top)
    return boundedPose(sourceAspect, frameAspect, BackgroundCropPose(nextZoom,
        sourceX - (anchorX + panX.takeIf(Float::isFinite).orZero() - .5f) * nextWidth,
        sourceY - (anchorY + panY.takeIf(Float::isFinite).orZero() - .5f) * nextHeight))
}

/** Single-finger controls zoom around the frame center and obey the same bounds as gestures. */
fun setBackgroundCropZoom(pose: BackgroundCropPose, sourceAspect: Float, frameAspect: Float,
    zoom: Float): BackgroundCropPose = transformBackgroundCrop(pose, sourceAspect, frameAspect,
        zoomChange = boundedZoom(zoom) / boundedZoom(pose.zoom))

private fun boundedPose(sourceAspect: Float, frameAspect: Float, pose: BackgroundCropPose): BackgroundCropPose {
    val crop = backgroundCoverCrop(sourceAspect, frameAspect, pose)
    return BackgroundCropPose(boundedZoom(pose.zoom), (crop.left + crop.right) / 2f, (crop.top + crop.bottom) / 2f)
}

private fun cropSize(sourceAspect: Float, frameAspect: Float, zoom: Float): Pair<Float, Float> {
    require(sourceAspect.isFinite() && sourceAspect > 0f && frameAspect.isFinite() && frameAspect > 0f)
    return min(1f, frameAspect / sourceAspect) / zoom to min(1f, sourceAspect / frameAspect) / zoom
}

private fun boundedZoom(value: Float): Float = (value.takeIf(Float::isFinite) ?: 1f).coerceIn(1f, 5f)
private fun finiteOrCenter(value: Float): Float = value.takeIf(Float::isFinite) ?: .5f
private fun Float?.orOne(): Float = this ?: 1f
private fun Float?.orZero(): Float = this ?: 0f

internal val Context.playbackProgressDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "playback_progress")

internal object PlaybackSessionKeys {
    val IDS = stringPreferencesKey("session_ids")
    val INDEX = intPreferencesKey("session_index")
    val SOURCE = stringPreferencesKey("session_source")
    val POSITION = longPreferencesKey("session_position")
    val RECENT = stringPreferencesKey("recent_sessions")
    val SONGS = stringPreferencesKey("session_songs")
    val PLAYLIST = stringPreferencesKey("session_playlist")
    val STABLE_KEYS = stringPreferencesKey("session_stable_keys")
    val ORDERED_HISTORY_DAY = booleanPreferencesKey("session_ordered_history_day")
    val REPLAY_DAY = longPreferencesKey("session_history_replay_epoch_day")
    val ACCOUNT_OWNER = stringPreferencesKey("session_recent_account_owner_v1")
    val STARTUP_SONG = stringPreferencesKey("session_startup_song_v1")
    val REVISION = stringPreferencesKey("session_queue_revision_v1")
}

internal object PlaybackProgressKeys {
    val REVISION = stringPreferencesKey("queue_revision_v1")
    val INDEX = intPreferencesKey("index")
    val POSITION = longPreferencesKey("position_ms")
    val STABLE_KEY = stringPreferencesKey("stable_key")
    val STARTUP_SONG = stringPreferencesKey("startup_song_v1")
}

/**
 * One process-wide ordering boundary for both repository instances and backup export.
 * A cold commit always contains a complete fallback header and a fresh revision.
 * Progress is accepted only for that durable revision and its exact queue entry.
 */
internal object PlaybackSessionStorage {
    val mutex = Mutex()

    fun overlay(cold: Preferences, progress: Preferences): Preferences {
        val revision = cold[PlaybackSessionKeys.REVISION]
        if (revision.isNullOrBlank() || progress[PlaybackProgressKeys.REVISION] != revision) return cold
        val index = progress[PlaybackProgressKeys.INDEX] ?: return cold
        val position = progress[PlaybackProgressKeys.POSITION] ?: return cold
        val key = progress[PlaybackProgressKeys.STABLE_KEY]?.takeIf(String::isNotBlank) ?: return cold
        if (stableKeyAtIndex(cold[PlaybackSessionKeys.STABLE_KEYS].orEmpty(), index) != key) return cold
        return cold.toMutablePreferences().apply {
            this[PlaybackSessionKeys.INDEX] = index
            this[PlaybackSessionKeys.POSITION] = position
            val startup = progress[PlaybackProgressKeys.STARTUP_SONG]
            if (startup == null) remove(PlaybackSessionKeys.STARTUP_SONG)
            else this[PlaybackSessionKeys.STARTUP_SONG] = startup
        }.toPreferences()
    }

    suspend fun readUnlocked(cold: DataStore<Preferences>, progress: DataStore<Preferences>): Preferences =
        overlay(cold.data.first(), progress.data.first())

    fun observe(cold: DataStore<Preferences>, progress: DataStore<Preferences>): Flow<Preferences> =
        combine(cold.data, progress.data) { _, _ ->
            // Trigger values can be from different emissions. Re-read the latest
            // pair under the writer's lock instead of exposing a mixed revision.
            mutex.withLock { readUnlocked(cold, progress) }
        }.distinctUntilChanged()

    suspend fun snapshotForBackup(cold: DataStore<Preferences>, progress: DataStore<Preferences>): Preferences =
        mutex.withLock {
            readUnlocked(cold, progress).toMutablePreferences().apply {
                // Backups keep the existing portable single-store format. On restore
                // no revision means a leftover device-local sidecar cannot apply.
                remove(PlaybackSessionKeys.REVISION)
            }.toPreferences()
        }
}

/** Emily 0.3.2 renderer preferences. Playback, lyric offset and translation visibility stay shared. */
data class EmilyVisualSettings(
    val stageJumpStrength: Float = DEFAULT_STAGE_JUMP,
    val intensity: Float = .85f,
    val cameraStrength: Float = DEFAULT_CAMERA,
    val depth: Float = .28f,
    val pointScale: Float = 1.0f,
    val colorBoost: Float = 1.1f,
    val flowSpeed: Float = 1.0f,
    val lyricScale: Float = 1.0f,
    val particleLyrics: Boolean = true,
    val lyricDisplayMode: String = "cinema",
    val lyricMotionStyle: String = "float",
    val lyricTranslationMode: String = "multi",
    val lyricGlow: Boolean = true,
) {
    fun normalized(): EmilyVisualSettings = copy(
        stageJumpStrength = stageJumpStrength.finiteIn(0f, 2f, DEFAULT_STAGE_JUMP),
        intensity = intensity.finiteIn(0f, 1.6f, .85f),
        cameraStrength = cameraStrength.finiteIn(0f, 1.8f, DEFAULT_CAMERA),
        depth = depth.finiteIn(0f, 1f, .28f),
        pointScale = pointScale.finiteIn(.55f, 1.75f, 1.0f),
        colorBoost = colorBoost.finiteIn(.6f, 1.8f, 1.1f),
        flowSpeed = flowSpeed.finiteIn(.3f, 2.0f, 1.0f),
        lyricScale = lyricScale.finiteIn(.65f, 1.4f, 1.0f),
        lyricDisplayMode = when (lyricDisplayMode) {
            "single" -> "dual" // Retired one-line mode keeps a valid, nearby presentation.
            in DISPLAY_MODES -> lyricDisplayMode
            else -> "cinema"
        },
        lyricMotionStyle = lyricMotionStyle.takeIf { it in MOTION_STYLES } ?: "float",
        lyricTranslationMode = lyricTranslationMode.takeIf { it in TRANSLATION_MODES } ?: "multi",
    )

    internal fun toStored(): String = normalized().let { value ->
        JSONObject()
            .put("schemaVersion", STORED_SCHEMA_VERSION)
            .put("stageJumpStrength", value.stageJumpStrength.toDouble())
            .put("intensity", value.intensity.toDouble())
            .put("cameraStrength", value.cameraStrength.toDouble())
            .put("depth", value.depth.toDouble())
            .put("pointScale", value.pointScale.toDouble())
            .put("colorBoost", value.colorBoost.toDouble())
            .put("flowSpeed", value.flowSpeed.toDouble())
            .put("lyricScale", value.lyricScale.toDouble())
            .put("particleLyrics", value.particleLyrics)
            .put("lyricDisplayMode", value.lyricDisplayMode)
            .put("lyricMotionStyle", value.lyricMotionStyle)
            .put("lyricTranslationMode", value.lyricTranslationMode)
            .put("lyricGlow", value.lyricGlow)
            .toString()
    }

    companion object {
        const val DEFAULT_STAGE_JUMP = .2f
        const val DEFAULT_CAMERA = .2f
        internal const val STORED_SCHEMA_VERSION = 6
        val DISPLAY_MODES = setOf("dual", "triple", "cinema")
        val MOTION_STYLES = setOf("float", "glass", "smooth", "quick", "shine", "glitch")
        val TRANSLATION_MODES = setOf("off", "current", "dual", "multi")

        /** Only valid legacy documents need a write; corrupt/missing data retains its fallback. */
        internal fun requiresStorageMigration(stored: String?): Boolean =
            !stored.isNullOrBlank() && runCatching {
                JSONObject(stored).optInt("schemaVersion", 1) < STORED_SCHEMA_VERSION
            }.getOrDefault(false)

        internal fun fromStored(stored: String?): EmilyVisualSettings {
            if (stored.isNullOrBlank()) return EmilyVisualSettings()
            return runCatching {
                val json = JSONObject(stored)
                val schema = json.optInt("schemaVersion", 1)
                val rawJump = json.optDouble("stageJumpStrength", DEFAULT_STAGE_JUMP.toDouble()).toFloat().finiteIn(0f, 2f, DEFAULT_STAGE_JUMP)
                val rawIntensity = json.optDouble("intensity", .85).toFloat().finiteIn(0f, 1.6f, .85f)
                val rawCamera = json.optDouble("cameraStrength", DEFAULT_CAMERA.toDouble()).toFloat().finiteIn(0f, 1.8f, DEFAULT_CAMERA)
                val rawDepth = json.optDouble("depth", .28).toFloat().finiteIn(0f, 1f, .28f)
                val rawColor = json.optDouble("colorBoost", 1.1).toFloat().finiteIn(.6f, 1.8f, 1.1f)
                val rawFlow = json.optDouble("flowSpeed", 1.0).toFloat().finiteIn(.3f, 2.0f, 1.0f)
                // v4 persisted each Float as a Double. Converting back to Float gives an
                // exact preset comparison without treating nearby slider choices as defaults.
                val wasV4Default = schema == 4 &&
                    rawJump == .65f && rawIntensity == .75f && rawCamera == .35f &&
                    rawDepth == .30f && rawColor == 1.08f && rawFlow == .90f
                val legacyJumpDefault = when (schema) {
                    1 -> rawJump <= .001f
                    2 -> kotlin.math.abs(rawJump - .4f) < 1e-4f
                    else -> false
                }
                val wasBaselineDefault = schema in 1..5 && schema != 4 &&
                    (rawJump == .55f || legacyJumpDefault) && rawCamera == .5f &&
                    rawIntensity == .85f && rawDepth == .28f && rawColor == 1.1f && rawFlow == 1f
                val migrateMotion = wasV4Default || wasBaselineDefault
                EmilyVisualSettings(
                    stageJumpStrength = if (migrateMotion || legacyJumpDefault) DEFAULT_STAGE_JUMP else rawJump,
                    intensity = if (wasV4Default) .85f else rawIntensity,
                    cameraStrength = if (migrateMotion) DEFAULT_CAMERA else rawCamera,
                    depth = if (wasV4Default) .28f else rawDepth,
                    pointScale = json.optDouble("pointScale", 1.0).toFloat(),
                    colorBoost = if (wasV4Default) 1.1f else rawColor,
                    flowSpeed = if (wasV4Default) 1.0f else rawFlow,
                    lyricScale = json.optDouble("lyricScale", 1.0).toFloat(),
                    particleLyrics = json.optBoolean("particleLyrics", true),
                    lyricDisplayMode = json.optString("lyricDisplayMode", "cinema"),
                    lyricMotionStyle = json.optString("lyricMotionStyle", "float"),
                    lyricTranslationMode = json.optString("lyricTranslationMode", "multi"),
                    lyricGlow = json.optBoolean("lyricGlow", true),
                ).normalized()
            }.getOrDefault(EmilyVisualSettings())
        }
    }
}

private fun Float.finiteIn(minimum: Float, maximum: Float, fallback: Float): Float =
    if (isFinite()) coerceIn(minimum, maximum) else fallback

/** Style, source availability, and titles can change without changing a stored module ID. */
enum class HomeModule(
    val id: String,
    val recommendationProvider: RecommendationProvider? = null,
) {
    NETEASE_DAILY("recommendation:NETEASE", RecommendationProvider.NETEASE),
    NETEASE_RADAR("recommendation:NETEASE_RADAR", RecommendationProvider.NETEASE_RADAR),
    QQ_DAILY("recommendation:QQ", RecommendationProvider.QQ),
    KUGOU_DAILY("recommendation:KUGOU", RecommendationProvider.KUGOU),
    PLUGIN_RECOMMENDATIONS("plugin_recommendations"),
    WEEKLY_LISTENING("weekly_listening"),
    IMMERSIVE("immersive"),
    RECENT_PLAYBACK("recent_playback"),
    LISTENING_CURVE("listening_curve"),
    NETEASE_LISTEN_STATS("netease_listen_stats"),
}

private val legacyHomeModuleOrder = HomeModule.entries.filterNot { it == HomeModule.LISTENING_CURVE }

val DEFAULT_HOME_MODULE_ORDER: List<HomeModule> = listOf(
    HomeModule.NETEASE_DAILY,
    HomeModule.NETEASE_RADAR,
    HomeModule.QQ_DAILY,
    HomeModule.KUGOU_DAILY,
    HomeModule.PLUGIN_RECOMMENDATIONS,
    HomeModule.WEEKLY_LISTENING,
    HomeModule.IMMERSIVE,
    HomeModule.RECENT_PLAYBACK,
    HomeModule.LISTENING_CURVE,
    HomeModule.NETEASE_LISTEN_STATS,
)

private val defaultHiddenHomeModules: Set<String> = setOf(
    HomeModule.LISTENING_CURVE.id,
    HomeModule.NETEASE_LISTEN_STATS.id,
)

private val homeModulesById = DEFAULT_HOME_MODULE_ORDER.associateBy(HomeModule::id)
private val homeModulesByProvider = DEFAULT_HOME_MODULE_ORDER
    .mapNotNull { module -> module.recommendationProvider?.let { it to module } }
    .toMap()

internal fun restoredHomeModuleLayout(
    savedOrder: List<String>?,
    hidden: Set<String>,
    legacyProviders: List<RecommendationProvider>,
): HomeModuleLayout {
    // Fresh install default: 每日推荐、私人雷达、聆听墙、沉浸、最近播放 visible; extra cards in tray.
    if (savedOrder == null && hidden.isEmpty() && legacyProviders.isEmpty()) {
        return HomeModuleLayout(
            order = DEFAULT_HOME_MODULE_ORDER.map(HomeModule::id),
            hidden = defaultHiddenHomeModules,
        )
    }
    val defaults = if (legacyProviders.isEmpty()) DEFAULT_HOME_MODULE_ORDER
        else legacyProviders.mapNotNull(homeModulesByProvider::get) + legacyHomeModuleOrder
    val order = (savedOrder.orEmpty() + defaults.map(HomeModule::id)).filter(String::isNotBlank).distinct()
    // Keep unknown IDs so a temporary downgrade preserves unavailable module settings.
    val hiddenIds = hidden.filterTo(linkedSetOf(), String::isNotBlank)
    // 听歌足迹是后加入的卡片：旧存档里还没有这个 id 时默认收进托盘（与新装一致）；
    // 存档里已有（用户自己添加或收起过）则完全尊重存档，不再改动。
    val statsId = HomeModule.NETEASE_LISTEN_STATS.id
    val effectiveHidden = if (savedOrder?.contains(statsId) == true) hiddenIds else hiddenIds + statsId
    val curveId = HomeModule.LISTENING_CURVE.id
    if (savedOrder?.contains(curveId) == true) return HomeModuleLayout(order, effectiveHidden)

    val wallId = HomeModule.WEEKLY_LISTENING.id
    val orderWithCurve = (order - curveId).toMutableList().apply {
        add(indexOf(wallId) + 1, curveId)
    }
    return HomeModuleLayout(orderWithCurve, if (wallId in effectiveHidden) effectiveHidden + curveId else effectiveHidden)
}

internal data class HomeModuleLayout(
    val order: List<String>,
    val hidden: Set<String>,
) {
    val visible: List<HomeModule>
        get() = order.filterNot(hidden::contains).mapNotNull(homeModulesById::get)

    val providerOrder: List<RecommendationProvider>
        get() = order.mapNotNull { homeModulesById[it]?.recommendationProvider }

    fun hide(module: HomeModule): HomeModuleLayout = copy(hidden = hidden + module.id)

    /** A tray drop can insert before a visible module. A tap appends. */
    fun add(module: HomeModule, before: HomeModule? = null): HomeModuleLayout {
        if (module.id !in hidden) return this
        val remaining = (order - module.id).toMutableList()
        val index = before?.id?.takeUnless(hidden::contains)?.let(remaining::indexOf) ?: -1
        remaining.add(if (index >= 0) index else remaining.size, module.id)
        return copy(order = remaining, hidden = hidden - module.id)
    }

    /** Target is an identity from the visible list. Other cards keep their relative order. */
    fun move(module: HomeModule, target: HomeModule): HomeModuleLayout {
        if (module == target || module.id in hidden || target.id in hidden) return this
        val from = order.indexOf(module.id)
        val to = order.indexOf(target.id)
        if (from < 0 || to < 0) return this
        return copy(order = order.toMutableList().apply { add(to, removeAt(from)) })
    }
}
