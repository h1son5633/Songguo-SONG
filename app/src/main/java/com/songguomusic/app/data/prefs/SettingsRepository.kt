package com.songguomusic.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.songguomusic.app.data.listening.isOnlineListeningSource
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.model.PlaybackQuality
import com.songguomusic.app.data.model.defaultPlaybackQuality
import com.songguomusic.app.data.model.normalizePlaybackQuality
import com.songguomusic.app.data.remote.PrivatePlaybackAccounts
import com.songguomusic.app.ui.components.PlayerMenuMaterialMode
import com.songguomusic.app.ui.glass.GlassConfigJson
import com.songguomusic.app.ui.glass.GlassTuningDocument
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

internal val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

internal const val LYRICS_OFFSET_LIMIT_MS = 5_000L
internal const val MIN_LYRICS_FONT_SIZE_SP = 18f
internal const val MAX_LYRICS_FONT_SIZE_SP = 30f
internal const val DEFAULT_NEIGHBOR_PREFETCH_COUNT = 3
internal const val MAX_NEIGHBOR_PREFETCH_COUNT = 5
internal const val ONBOARDING_SKIP_ALL_TOKEN = "*"

internal fun decodeSeenOnboardingScenes(stored: String?): Set<String> =
    stored.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()

internal fun encodeSeenOnboardingScenes(scenes: Set<String>): String =
    scenes.filter(String::isNotBlank).sorted().joinToString(",")

data class PlaybackInterruptionSettings(
    val resumeAfterInterruption: Boolean = true,
    val allowConcurrentPlayback: Boolean = false,
)

data class BackgroundImageSelection(
    val imageName: String?,
    val sourceName: String?,
    val crop: BackgroundCropRect?,
)

@Singleton
class SettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val defaultPrivatePlaybackEnabled: () -> Boolean = { false },
) {
    @Inject constructor(@ApplicationContext context: Context, accounts: PrivatePlaybackAccounts) :
        this(context.dataStore, { accounts.configuredSources.isNotEmpty() })

    constructor(context: Context) : this(context, PrivatePlaybackAccounts(context))

    private object Keys {
        val PRIVATE_PLAYBACK_ACCOUNT = booleanPreferencesKey("private_playback_account_enabled")
        val RESUME_AFTER_INTERRUPTION = booleanPreferencesKey("resume_after_interruption")
        val ALLOW_CONCURRENT_PLAYBACK = booleanPreferencesKey("allow_concurrent_playback")
        val AUTO_ADAPT_QUALITY_BY_NETWORK = booleanPreferencesKey("auto_adapt_quality_by_network_v1")
        val NEIGHBOR_PREFETCH_COUNT = intPreferencesKey("neighbor_prefetch_count_v1")
        val IMMERSIVE_SHELF_OPEN = booleanPreferencesKey("immersive_shelf_open")
        val SHOW_LYRICS_TRANSLATION = booleanPreferencesKey("show_lyrics_translation")
        val LYRICS_OFFSET_MS = longPreferencesKey("lyrics_offset_ms")
        val LYRICS_FONT_SIZE_SP = floatPreferencesKey("lyrics_font_size_sp")
        val PLAY_MODE = stringPreferencesKey("play_mode")
        val NETEASE_PLAYBACK_QUALITY = stringPreferencesKey("netease_playback_quality")
        val QQ_PLAYBACK_QUALITY = stringPreferencesKey("qq_playback_quality")
        val KUGOU_PLAYBACK_QUALITY = stringPreferencesKey("kugou_playback_quality")
        val ONLY_LOGGED_IN_SEARCH_SOURCES = booleanPreferencesKey("only_logged_in_search_sources")
        val ARCHIVE_INCLUDE_SHORT_PREVIEWS = booleanPreferencesKey("archive_include_short_previews")
        val NCBL_LISTEN_SYNC_ENABLED = booleanPreferencesKey("ncbl_listen_sync_enabled")
        val SKIP_LISTENING_DAY_REPLAY_PROMPT = booleanPreferencesKey("skip_listening_day_replay_prompt_v1")
        val LISTENING_CALENDAR_EXCLUDED_SOURCES = stringPreferencesKey("listening_calendar_excluded_sources_v1")
        val PLAYER_MENU_MATERIAL_MODE = stringPreferencesKey("player_menu_material_mode_v1")
        val LAST_UPDATE_CHECK_MS = longPreferencesKey("last_update_check_ms")
        val GLASS_TUNING_DOCUMENT = stringPreferencesKey("liquid_glass_configuration_v1")
        val ANIMATION_SPEED = stringPreferencesKey("animation_speed_v1")
        val EMILY_VISUAL_SETTINGS = stringPreferencesKey("emily_visual_settings_v1")
        val FONT_COLOR = longPreferencesKey("font_color_argb_v1")
        val HOME_BACKGROUND_IMAGE = stringPreferencesKey("home_background_image_v1")
        val HOME_BACKGROUND_SOURCE = stringPreferencesKey("home_background_source_v1")
        val HOME_BACKGROUND_CROP = stringPreferencesKey("home_background_crop_v1")
        val APP_STATEMENT_ACKNOWLEDGED = booleanPreferencesKey("app_statement_acknowledged_v1")
        val SEEN_ONBOARDING_SCENES = stringPreferencesKey("seen_onboarding_scenes_v1")
    }

    val playbackInterruptionSettings: Flow<PlaybackInterruptionSettings> = store.data.map {
        PlaybackInterruptionSettings(
            resumeAfterInterruption = it[Keys.RESUME_AFTER_INTERRUPTION] ?: true,
            allowConcurrentPlayback = it[Keys.ALLOW_CONCURRENT_PLAYBACK] ?: false,
        )
    }

    val neighborPrefetchCount: Flow<Int> = store.data.map { preferences ->
        ((preferences.asMap()[Keys.NEIGHBOR_PREFETCH_COUNT] as? Int) ?: DEFAULT_NEIGHBOR_PREFETCH_COUNT)
            .coerceIn(0, MAX_NEIGHBOR_PREFETCH_COUNT)
    }.distinctUntilChanged()

    val appStatementAcknowledged: Flow<Boolean> = store.data.map { preferences ->
        preferences[Keys.APP_STATEMENT_ACKNOWLEDGED] ?: false
    }.distinctUntilChanged()

    suspend fun acknowledgeAppStatement() {
        store.edit { it[Keys.APP_STATEMENT_ACKNOWLEDGED] = true }
    }

    val seenOnboardingScenes: Flow<Set<String>> = store.data.map { preferences ->
        decodeSeenOnboardingScenes(preferences[Keys.SEEN_ONBOARDING_SCENES])
    }.distinctUntilChanged()

    suspend fun markOnboardingSceneSeen(sceneId: String) {
        if (sceneId.isBlank()) return
        store.edit { preferences ->
            val current = decodeSeenOnboardingScenes(preferences[Keys.SEEN_ONBOARDING_SCENES])
            if (ONBOARDING_SKIP_ALL_TOKEN in current || sceneId in current) return@edit
            preferences[Keys.SEEN_ONBOARDING_SCENES] = encodeSeenOnboardingScenes(current + sceneId)
        }
    }

    suspend fun skipAllOnboardingScenes() {
        store.edit { it[Keys.SEEN_ONBOARDING_SCENES] = ONBOARDING_SKIP_ALL_TOKEN }
    }

    suspend fun resetOnboardingScenes() {
        store.edit { it.remove(Keys.SEEN_ONBOARDING_SCENES) }
    }

    val autoAdaptQualityByNetwork: Flow<Boolean> = store.data.map { preferences ->
        preferences[Keys.AUTO_ADAPT_QUALITY_BY_NETWORK] ?: true
    }.distinctUntilChanged()

    suspend fun setAutoAdaptQualityByNetwork(enabled: Boolean) {
        store.edit { it[Keys.AUTO_ADAPT_QUALITY_BY_NETWORK] = enabled }
    }

    suspend fun setNeighborPrefetchCount(value: Int) {
        store.edit { it[Keys.NEIGHBOR_PREFETCH_COUNT] = value.coerceIn(0, MAX_NEIGHBOR_PREFETCH_COUNT) }
    }

    /** An untouched install uses its configured feature; explicit user choices stay intact. */
    val privatePlaybackAccountEnabled: Flow<Boolean> = store.data.map {
        it[Keys.PRIVATE_PLAYBACK_ACCOUNT] ?: defaultPrivatePlaybackEnabled()
    }

    /** Speed reads never rewrite missing, unknown or incorrectly typed values. */
    val animationSpeed: Flow<AnimationSpeed> = store.data.map { preferences ->
        AnimationSpeed.fromStored(preferences.asMap()[Keys.ANIMATION_SPEED] as? String)
    }

    suspend fun setAnimationSpeed(speed: AnimationSpeed) {
        store.edit { it[Keys.ANIMATION_SPEED] = speed.storedValue }
    }

    /** Upgrade legacy ruler units atomically before the first renderer snapshot is emitted. */
    val emilyVisualSettings: Flow<EmilyVisualSettings> = flow {
        store.edit { preferences ->
            // Collectors and setters share the same DataStore transaction boundary. Never
            // rebase a schema-v2 choice (including an explicit zero), even on a fresh start.
            val stored = preferences.asMap()[Keys.EMILY_VISUAL_SETTINGS] as? String
            if (EmilyVisualSettings.requiresStorageMigration(stored)) {
                preferences[Keys.EMILY_VISUAL_SETTINGS] = EmilyVisualSettings.fromStored(stored).toStored()
            }
        }
        emitAll(store.data.map { preferences ->
            EmilyVisualSettings.fromStored(preferences.asMap()[Keys.EMILY_VISUAL_SETTINGS] as? String)
        }.distinctUntilChanged())
    }

    suspend fun setEmilyVisualSettings(value: EmilyVisualSettings) {
        store.edit { preferences -> preferences[Keys.EMILY_VISUAL_SETTINGS] = value.toStored() }
    }

    /** Reads retain the original default and never migrate missing or invalid color choices. */
    val fontColor: Flow<FontColorPreference> = store.data.map { preferences ->
        FontColorPreference.fromStored(preferences.asMap()[Keys.FONT_COLOR])
    }

    suspend fun setFontColor(preference: FontColorPreference) {
        store.edit { preferences ->
            val argb = preference.argb
            if (argb == null) preferences.remove(Keys.FONT_COLOR)
            else preferences[Keys.FONT_COLOR] = argb
        }
    }

    /** A private filename, never an external URI grant or a playback artwork identity. */
    val homeBackgroundImageName: Flow<String?> = store.data.map { preferences ->
        preferences.asMap()[Keys.HOME_BACKGROUND_IMAGE] as? String
    }

    /** Source, rendered crop and framing are read/written as one preference snapshot. */
    val homeBackgroundSelection: Flow<BackgroundImageSelection> = store.data.map { preferences ->
        val values = (preferences.asMap()[Keys.HOME_BACKGROUND_CROP] as? String)
            ?.split(',')?.mapNotNull(String::toFloatOrNull)
        BackgroundImageSelection(
            imageName = preferences.asMap()[Keys.HOME_BACKGROUND_IMAGE] as? String,
            sourceName = preferences.asMap()[Keys.HOME_BACKGROUND_SOURCE] as? String,
            crop = values?.takeIf { it.size == 4 }?.let {
                BackgroundCropRect(it[0], it[1], it[2], it[3]).takeIf(BackgroundCropRect::valid)
            },
        )
    }

    suspend fun setHomeBackgroundImageName(name: String?) {
        store.edit { preferences ->
            if (name == null) preferences.remove(Keys.HOME_BACKGROUND_IMAGE)
            else preferences[Keys.HOME_BACKGROUND_IMAGE] = name
            preferences.remove(Keys.HOME_BACKGROUND_SOURCE)
            preferences.remove(Keys.HOME_BACKGROUND_CROP)
        }
    }

    suspend fun setHomeBackgroundSelection(imageName: String?, sourceName: String?, crop: BackgroundCropRect?) {
        require(crop == null || crop.valid())
        store.edit { preferences ->
            if (imageName == null) preferences.remove(Keys.HOME_BACKGROUND_IMAGE)
            else preferences[Keys.HOME_BACKGROUND_IMAGE] = imageName
            if (sourceName == null) preferences.remove(Keys.HOME_BACKGROUND_SOURCE)
            else preferences[Keys.HOME_BACKGROUND_SOURCE] = sourceName
            if (crop == null) preferences.remove(Keys.HOME_BACKGROUND_CROP)
            else preferences[Keys.HOME_BACKGROUND_CROP] = listOf(crop.left, crop.top, crop.right, crop.bottom).joinToString(",")
        }
    }

    /** Missing/invalid data stays untouched; only the valid legacy glass document migrates once. */
    val glassTuningDocument: Flow<GlassTuningDocument> = store.data.map { preferences ->
        val stored = preferences.asMap()[Keys.GLASS_TUNING_DOCUMENT] as? String
        val read = GlassConfigJson.decodeStoredWithMigration(stored)
        if (read.requiresMigrationWrite) {
            val migrated = GlassConfigJson.encode(read.document)
            store.edit { current ->
                // Preserve any explicit user edit which arrived after this snapshot was read.
                if (current[Keys.GLASS_TUNING_DOCUMENT] == stored) current[Keys.GLASS_TUNING_DOCUMENT] = migrated
            }
        }
        read.document
    }

    suspend fun setGlassTuningDocument(document: GlassTuningDocument) {
        // Explicit imports retain their values, including original Demo presets, across restarts.
        val encoded = GlassConfigJson.encode(document.copy(schemaVersion = 2))
        store.edit { it[Keys.GLASS_TUNING_DOCUMENT] = encoded }
    }

    suspend fun setPrivatePlaybackAccountEnabled(enabled: Boolean) {
        store.edit { it[Keys.PRIVATE_PLAYBACK_ACCOUNT] = enabled }
    }

    suspend fun setResumeAfterInterruption(enabled: Boolean) {
        store.edit { it[Keys.RESUME_AFTER_INTERRUPTION] = enabled }
    }

    suspend fun setAllowConcurrentPlayback(enabled: Boolean) {
        store.edit { it[Keys.ALLOW_CONCURRENT_PLAYBACK] = enabled }
    }

    val immersiveShelfOpen: Flow<Boolean> = store.data.map { it[Keys.IMMERSIVE_SHELF_OPEN] ?: true }

    suspend fun setImmersiveShelfOpen(open: Boolean) {
        store.edit { it[Keys.IMMERSIVE_SHELF_OPEN] = open }
    }

    val lastUpdateCheckMs: Flow<Long> = store.data
        .map { it[Keys.LAST_UPDATE_CHECK_MS] ?: 0L }

    suspend fun setLastUpdateCheckMs(timeMs: Long) {
        store.edit { it[Keys.LAST_UPDATE_CHECK_MS] = timeMs }
    }

    /** 在线歌词始终启用；旧版本保存的关闭状态不再生效。 */
    val onlineLyricsEnabled: Flow<Boolean> = flowOf(true)

    /** 多平台在线搜索始终启用；旧版本保存的关闭状态不再生效。 */
    val onlineSourceEnabled: Flow<Boolean> = flowOf(true)

    /** 开启后，搜索源选择器只保留已登录的平台；本地音乐不依赖账号，始终可用。 */
    val onlyLoggedInSearchSources: Flow<Boolean> = store.data
        .map { it[Keys.ONLY_LOGGED_IN_SEARCH_SOURCES] ?: false }

    /** 只改变藏馆展示和计次；不足 45 秒的原始聆听记录始终保留。 */
    val archiveIncludeShortPreviews: Flow<Boolean> = store.data
        .map { it[Keys.ARCHIVE_INCLUDE_SHORT_PREVIEWS] ?: false }

    suspend fun setArchiveIncludeShortPreviews(enabled: Boolean) {
        store.edit { preferences ->
            if (enabled) preferences[Keys.ARCHIVE_INCLUDE_SHORT_PREVIEWS] = true
            else preferences.remove(Keys.ARCHIVE_INCLUDE_SHORT_PREVIEWS)
        }
    }

    /** 网易云聆听时长同步（NCBL）开关：默认开启；关闭时上报器不产生任何 NCBL 流量。 */
    val ncblListenSyncEnabled: Flow<Boolean> = store.data
        .map { it[Keys.NCBL_LISTEN_SYNC_ENABLED] ?: true }

    suspend fun setNcblListenSyncEnabled(enabled: Boolean) {
        store.edit { preferences ->
            if (enabled) preferences.remove(Keys.NCBL_LISTEN_SYNC_ENABLED)
            else preferences[Keys.NCBL_LISTEN_SYNC_ENABLED] = false
        }
    }

    internal val skipListeningDayReplayPrompt: Flow<Boolean> = store.data
        .map { it.asMap()[Keys.SKIP_LISTENING_DAY_REPLAY_PROMPT] as? Boolean ?: false }
        .distinctUntilChanged()

    internal suspend fun skipFutureListeningDayReplayPrompts() {
        store.edit { it[Keys.SKIP_LISTENING_DAY_REPLAY_PROMPT] = true }
    }

    val listeningCalendarExcludedSources: Flow<Set<String>> = store.data
        .map { it.readListeningCalendarExclusions() }
        .distinctUntilChanged()

    suspend fun setListeningCalendarSourceIncluded(source: String, included: Boolean) {
        require(source == "LOCAL" || isOnlineListeningSource(source))
        store.edit { preferences ->
            val excludedSources = preferences.readListeningCalendarExclusions()
            val updated = if (included) excludedSources - source else excludedSources + source
            if (updated.isEmpty()) preferences.remove(Keys.LISTENING_CALENDAR_EXCLUDED_SOURCES)
            // Local backup stores primitive settings. A valid source key never contains '|'.
            else preferences[Keys.LISTENING_CALENDAR_EXCLUDED_SOURCES] = updated.sorted().joinToString("|")
        }
    }

    private fun Preferences.readListeningCalendarExclusions(): Set<String> =
        (asMap()[Keys.LISTENING_CALENDAR_EXCLUDED_SOURCES] as? String)
            .orEmpty().split('|').filter { it == "LOCAL" || isOnlineListeningSource(it) }.toSet()

    /** Only the Full player's more menu consumes this preference. Reads never migrate old settings. */
    val playerMenuMaterialMode: Flow<PlayerMenuMaterialMode> = store.data.map { preferences ->
        when (val stored = preferences.asMap()[Keys.PLAYER_MENU_MATERIAL_MODE]) {
            null -> PlayerMenuMaterialMode.DEFAULT
            is String -> PlayerMenuMaterialMode.fromStored(stored)
            else -> PlayerMenuMaterialMode.BASIC
        }
    }

    /** 歌词繁体转简体始终启用；旧版本保存的关闭状态不再生效。 */
    val simplifyLyrics: Flow<Boolean> = flowOf(true)

    /** 歌词页是否展示 Provider 已经随歌词缓存的翻译；切换时不重新请求网络。 */
    val showLyricsTranslation: Flow<Boolean> = store.data
        .map { it[Keys.SHOW_LYRICS_TRANSLATION] ?: true }

    /** 只影响歌词时间轴，不改变音频播放位置。 */
    val lyricsOffsetMs: Flow<Long> = store.data
        .map {
            (it[Keys.LYRICS_OFFSET_MS] ?: 0L)
                .coerceIn(-LYRICS_OFFSET_LIMIT_MS, LYRICS_OFFSET_LIMIT_MS)
        }

    val lyricsFontSizeSp: Flow<Float> = store.data
        .map {
            (it[Keys.LYRICS_FONT_SIZE_SP] ?: 26f)
                .coerceIn(MIN_LYRICS_FONT_SIZE_SP, MAX_LYRICS_FONT_SIZE_SP)
        }

    /** 播放模式由播放器层解析，旧值或未知值会在播放器层安全回退。 */
    val playModeName: Flow<String> = store.data
        .map { it[Keys.PLAY_MODE] ?: "LIST_LOOP" }

    /** 三个平台各自记忆音质偏好，避免切换音源时互相覆盖。 */
    val playbackQualityPreferences: Flow<Map<MusicSource, PlaybackQuality>> = store.data
        .map { preferences ->
            mapOf(
                MusicSource.NETEASE to decodePlaybackQuality(
                    MusicSource.NETEASE,
                    preferences[Keys.NETEASE_PLAYBACK_QUALITY],
                ),
                MusicSource.QQ to decodePlaybackQuality(
                    MusicSource.QQ,
                    preferences[Keys.QQ_PLAYBACK_QUALITY],
                ),
                MusicSource.KUGOU to decodePlaybackQuality(
                    MusicSource.KUGOU,
                    preferences[Keys.KUGOU_PLAYBACK_QUALITY],
                ),
            )
        }

    fun playbackQuality(source: MusicSource): Flow<PlaybackQuality> = playbackQualityPreferences
        .map { preferences -> preferences[source] ?: defaultPlaybackQuality(source) }

    suspend fun setShowLyricsTranslation(enabled: Boolean) {
        store.edit { it[Keys.SHOW_LYRICS_TRANSLATION] = enabled }
    }

    suspend fun setOnlyLoggedInSearchSources(enabled: Boolean) {
        store.edit { it[Keys.ONLY_LOGGED_IN_SEARCH_SOURCES] = enabled }
    }

    suspend fun setLyricsOffsetMs(offsetMs: Long) {
        store.edit {
            it[Keys.LYRICS_OFFSET_MS] = offsetMs
                .coerceIn(-LYRICS_OFFSET_LIMIT_MS, LYRICS_OFFSET_LIMIT_MS)
        }
    }

    suspend fun setLyricsFontSizeSp(fontSizeSp: Float) {
        store.edit {
            it[Keys.LYRICS_FONT_SIZE_SP] = fontSizeSp
                .coerceIn(MIN_LYRICS_FONT_SIZE_SP, MAX_LYRICS_FONT_SIZE_SP)
        }
    }

    suspend fun setPlayModeName(playModeName: String) {
        store.edit { it[Keys.PLAY_MODE] = playModeName }
    }

    suspend fun setPlaybackQuality(source: MusicSource, quality: PlaybackQuality) {
        val key = when (source) {
            MusicSource.NETEASE -> Keys.NETEASE_PLAYBACK_QUALITY
            MusicSource.QQ -> Keys.QQ_PLAYBACK_QUALITY
            MusicSource.KUGOU -> Keys.KUGOU_PLAYBACK_QUALITY
            else -> return
        }
        store.edit { preferences ->
            preferences[key] = normalizePlaybackQuality(source, quality).name
        }
    }

    private fun decodePlaybackQuality(source: MusicSource, stored: String?): PlaybackQuality =
        normalizePlaybackQuality(
            source,
            PlaybackQuality.fromStored(stored) ?: defaultPlaybackQuality(source),
        )
}
