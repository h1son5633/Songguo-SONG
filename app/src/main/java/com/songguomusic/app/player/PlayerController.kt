package com.songguomusic.app.player

import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.ForegroundServiceStartNotAllowedException
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import com.songguomusic.app.network.SongHttpClients
import com.songguomusic.app.data.db.RecentDao
import com.songguomusic.app.data.db.RecentPlayEntity
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.plugins.MusicPluginRepository
import com.songguomusic.app.data.model.PlaybackQuality
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.data.model.availablePlaybackQualities
import com.songguomusic.app.data.model.defaultPlaybackQuality
import com.songguomusic.app.data.model.mergePlaybackQualityAvailability
import com.songguomusic.app.data.model.normalizePlaybackQuality
import com.songguomusic.app.data.model.playbackQualityLongLabel
import com.songguomusic.app.data.model.resolvedPlaybackQuality
import com.songguomusic.app.data.model.requestedPlaybackQuality
import com.songguomusic.app.data.model.supportsPlaybackQuality
import com.songguomusic.app.data.model.unavailablePlaybackQualities
import com.songguomusic.app.data.remote.withNeteaseAvailabilityFrom
import com.songguomusic.app.data.model.withoutResolvedPlaybackQuality
import com.songguomusic.app.data.listening.ListeningRecordRepository
import com.songguomusic.app.data.listening.ListeningTrackMetadata
import com.songguomusic.app.data.remote.NeteaseAccountRepository
import com.songguomusic.app.data.remote.NeteaseListenSyncReporter
import com.songguomusic.app.data.remote.PlatformAccountRepository
import com.songguomusic.app.player.listening.*
import com.songguomusic.app.player.history.HistoryPlaybackGuard
import com.songguomusic.app.player.history.HistoryReplayEngine
import com.songguomusic.app.player.history.historyReplayDayQueueSource
import com.songguomusic.app.player.history.historyReplayTrackMatches
import com.songguomusic.app.player.history.planHistorySingleReplay
import com.songguomusic.app.player.history.restoredHistoryReplayDay
import com.songguomusic.app.data.prefs.PlaybackSessionRepository
import com.songguomusic.app.data.prefs.RecentSession
import com.songguomusic.app.data.prefs.recentQueueSourceKey
import com.songguomusic.app.data.prefs.recentSourceKey
import com.songguomusic.app.data.prefs.SettingsRepository
import com.songguomusic.app.data.prefs.PlaybackInterruptionSettings
import com.songguomusic.app.data.prefs.MAX_NEIGHBOR_PREFETCH_COUNT
import com.songguomusic.app.data.repository.LyricsRepository
import com.songguomusic.app.data.repository.MusicRepository
import com.songguomusic.app.ui.components.warmPlayerAndSharedArtwork
import com.songguomusic.app.data.remote.RemoteMusicRepository
import com.songguomusic.app.data.remote.usesPrivatePlaybackAccount
import com.songguomusic.app.data.remote.withoutAccountPlaybackResolution
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId
import java.security.MessageDigest
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** 播放模式（网易云式三态）：列表循环 → 随机播放 → 单曲循环 */
enum class PlayMode { LIST_LOOP, SHUFFLE, REPEAT_ONE }

internal fun decodePlayMode(raw: String?): PlayMode =
    PlayMode.entries.firstOrNull { it.name == raw } ?: PlayMode.LIST_LOOP

internal fun nextPlayMode(current: PlayMode): PlayMode = when (current) {
    PlayMode.LIST_LOOP -> PlayMode.SHUFFLE
    PlayMode.SHUFFLE -> PlayMode.REPEAT_ONE
    PlayMode.REPEAT_ONE -> PlayMode.LIST_LOOP
}

data class SleepTimerState(
    val endEpochMs: Long? = null,
    val durationMinutes: Int? = null,
    val finishCurrentTrack: Boolean = false,
    val waitingForTrackEnd: Boolean = false,
) {
    val isActive: Boolean get() = endEpochMs != null || waitingForTrackEnd
}

internal data class PlaybackPrefetchNeighbors(
    val current: Song? = null,
    val previous: List<Song> = emptyList(),
    val next: List<Song> = emptyList(),
    val ready: Boolean = false,
    val audioScope: PlaybackNeighborAudioScope? = null,
)

internal data class PlaybackNeighborAudioScope(
    val currentItemUid: String,
    val revision: Long,
    val accountRevision: Long,
)

private class NeighborAudioResolution(
    val targetIdentity: String,
    val song: Song,
    val authority: String,
    val cacheKey: String,
    val completedAtMs: Long,
)

/**
 * 全局播放控制器：持有唯一的 ExoPlayer 实例，
 * 向 UI 暴露播放状态（当前歌曲 / 播放进度 / 队列 / 频谱）。
 */
@UnstableApi
@Singleton
class PlayerController @Inject constructor(
    @ApplicationContext private val context: Context,
    val spectrumProcessor: SpectrumProcessor,
    private val recentDao: RecentDao,
    private val playbackSessionRepository: PlaybackSessionRepository,
    private val settingsRepository: SettingsRepository,
    private val listeningRecords: ListeningRecordRepository,
    private val neteaseAccounts: NeteaseAccountRepository,
    private val platformAccounts: PlatformAccountRepository,
    private val musicRepository: MusicRepository,
    private val remoteMusicRepository: RemoteMusicRepository,
    private val startupFavoriteRestorer: StartupFavoriteRestorer,
    private val httpClients: SongHttpClients,
    private val musicPlugins: MusicPluginRepository,
    private val lyricsRepository: dagger.Lazy<LyricsRepository>,
) {

    companion object {
        private const val TAG = "SongguoMusic"
        private const val NEIGHBOR_AUDIO_MAX_AGE_MS = 5 * 60_000L
        private const val NEIGHBOR_AUDIO_MAX_RESOLUTIONS = 12
        private const val NEIGHBOR_AUDIO_START_BUFFER_MS = 5_000L
        private const val NEIGHBOR_AUDIO_YIELD_BUFFER_MS = 2_500L
        private const val BACKGROUND_PLAYING_INTERVAL_MS = 1_000L
        private const val PROGRESS_PERSIST_INTERVAL_MS = 15_000L
    }

    /** 服务销毁时会 release 并置空；下次访问时按需重建 */
    @Volatile
    private var playerInstance: ExoPlayer? = null
    private var playbackWakeMode = C.WAKE_MODE_NETWORK

    val player: ExoPlayer
        get() = playerInstance ?: buildPlayer().also {
            playerInstance = it
            playbackWakeMode = C.WAKE_MODE_NETWORK
            wakePositionTicker()
        }

    private fun updatePlaybackWakeMode(mode: Int) {
        val active = playerInstance ?: return
        if (playbackWakeMode == mode) return
        active.setWakeMode(mode)
        playbackWakeMode = mode
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val checkpointWriter = OrderedPlaybackCheckpointWriter(scope)
    private val positionTickerWakeups = Channel<Unit>(Channel.CONFLATED)
    private val neighborAudioTransfer = Mutex()
    private var neighborAudioBufferCheck: (() -> Unit)? = null
    @Volatile private var positionTickerIntervalMs = PlaybackClockCadence.PLAYING_INTERVAL_MS
    @Volatile private var positionTickerChecks = 0L
    @Volatile private var positionTickerIdleSamplesSkipped = 0L
    private var startupRestoreJob: Job? = null
    private var startupPreviewKey: String? = null
    private val startupActions = StartupPlaybackActions()
    private var interruptionSettings = PlaybackInterruptionSettings()
    private var interruptionHandler: PlaybackInterruptionHandler? = null
    private val _interruptionResumePending = MutableStateFlow(false)
    internal val interruptionResumePending = _interruptionResumePending.asStateFlow()
    private val queueSongs = mutableListOf<Song>()
    // The planner reads this only synchronously on the player thread. A live view avoids
    // allocating a full list of stable-key strings for every item in a batch.
    private val playNextQueueKeys = object : AbstractList<String>() {
        override val size: Int get() = queueSongs.size
        override fun get(index: Int): String = queueSongs[index].stableKey
    }
    /** Distinct playback items, including repeated copies of the same source/song. */
    private val queueItemUids = mutableListOf<String>()
    private val listeningProcessId = UUID.randomUUID().toString()
    private var queueItemUidSequence = 0L
    private val listeningClock = ListeningClock {
        ListeningTime(SystemClock.elapsedRealtime(), System.currentTimeMillis(), ZoneId.systemDefault().id)
    }
    @Volatile
    private var listeningDeviceScope: String? = null
    private var listeningInputSequence = 0L
    private var listeningGeneration = 0L
    private var lastListeningState: ListeningPlaybackState? = null
    private var lastListeningTime: ListeningTime? = null
    private var lastPluginPlayedItem: String? = null
    // Application-scoped, like this singleton. Explicit system changes must be
    // recorded while paused even when ordinary health samples are unchanged.
    private val listeningClockChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { submitListening() }
    }
    private var listeningSemanticPending = false
    private var listeningEnded = false
    private val listeningManagementMutex = Mutex()
    private val listeningAccountScopes = MusicSource.entries.filter { it != MusicSource.LOCAL }
        .associateWith<MusicSource, ListeningAccountScope> { ListeningAccountScope.Unresolved(it.name) }.toMutableMap()
    // NCBL 听歌时长同步（移植自 MusicOne）：只读监听快照，非网易云/未登录零流量，
    // 本地账本路径不变。挂载点是下方存储边界的 commit，见 PlaybackListeningStore。
    private val ncblListenSync = NeteaseListenSyncReporter(
        context, { neteaseAccounts.session.first() }, httpClients.api, scope,
    )
    private val listeningRecorder = PlaybackListeningRecorder(
        listeningProcessId, listeningClock, ListeningIdFactory { UUID.randomUUID().toString() },
        object : PlaybackListeningStore {
            override suspend fun initialize(): ListeningRecorderBootstrap {
                val state = listeningRecords.initializeAndImportLegacy()
                listeningDeviceScope = listeningRecords.deviceScopeId()
                return ListeningRecorderBootstrap(
                    listeningRecords.loadRecoverySnapshots(), state.recordingEnabled, state.mutationEpoch,
                )
            }
            override suspend fun commit(write: ListeningWrite, mutationEpoch: Long) = commit(write, mutationEpoch, null)
            override suspend fun commit(write: ListeningWrite, mutationEpoch: Long, metadata: ListeningTrackMetadata?) {
                check(listeningRecords.commit(write, metadata, mutationEpoch) != ListeningSnapshotDecision.INTEGRITY_CONFLICT) {
                    "Listening snapshot integrity conflict"
                }
                // 本地记账成功后才喂 NCBL 同步；上报器内部吞异常，不影响账本。
                ncblListenSync.onSnapshot(write)
            }
        }, scope,
    )
    val listeningRecordFailure: StateFlow<String?> = listeningRecorder.failure

    private var lastProgressSaveMonotonicMs = 0L
    private var onlineRefreshAttemptKey: String? = null
    private var emptyTimelineResumeJob: Job? = null
    private var emptyTimelineRecoveryProgress: PlaybackRecoveryProgress? = null
    private var releasedPlayerDuration: PlaybackRecoveryDuration? = null
    /** Non-null when Media3 holds only the current item while [queueSongs] holds the full online queue. */
    private var lazyOnlineQueueIndex: Int? = null
        set(value) {
            val enteringLazyQueue = field == null && value != null
            field = value
            // The single native item can still be local while the next song needs a URL.
            if (enteringLazyQueue) updatePlaybackWakeMode(C.WAKE_MODE_NETWORK)
        }
    private val onlineShuffleNavigator = ShuffleQueueNavigator()
    private var lazyOnlineQueueRequest = 0L
    // NETEASE can share a matching in-flight URL read; QQ and KUGOU reads are independent.
    // Spotify is deliberately excluded because its resolver starts external playback.
    private var pendingQueueResolution: Job? = null
    private var pendingQueueResolutionKey: String? = null
    private var pendingQueueResolutionSharesFlight = false
    private val pendingQueuePrefetch = mutableMapOf<Job, Pair<String, Boolean>>()
    private var firstOnlineQueuePrefetchUid: String? = null
    private var firstStreamReconnect: Job? = null
    private var suppressPlayNextCheckpoint = false
    private var historyPlaybackIntentEpoch = 0L
    private var sleepTimerJob: Job? = null
    private var sleepTimerGeneration = 0L
    private var suppressPendingAutoplay = false
    private var playModeRestoreJob: Job? = null
    private var explicitPlayModeVersion = 0L
    private var historyDayOriginalPlayMode: PlayMode? = null
    private val qualitySwitchMutex = Mutex()
    // Media3 can synchronously report ENDED/position=0 while replacing the current
    // resource. Those callbacks are not a track boundary. Never hold this across
    // URL resolution or DataStore suspension, where a real track end still counts.
    private var qualityMediaItemMutationDepth = 0
    internal var playbackServiceAttached = false
    private val _onlineTransitionPending = MutableStateFlow(false)
    internal val onlineTransitionPending = _onlineTransitionPending.asStateFlow()
    private var miniReplacementRequest: Long? = null

    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    private val _sessionMetadataReady = MutableStateFlow(false)
    /** Local queue and confirmed favourite snapshot restored; does not wait for streaming URLs. */
    val sessionMetadataReady: StateFlow<Boolean> = _sessionMetadataReady.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _miniPlayPauseShowsPause = MutableStateFlow(false)
    internal val miniPlayPauseShowsPause: StateFlow<Boolean> = _miniPlayPauseShowsPause.asStateFlow()

    private fun publishMiniPlayPause(active: Player? = playerInstance) {
        val pending = !suppressPendingAutoplay && (
            miniReplacementRequest == lazyOnlineQueueRequest || emptyTimelineResumeJob?.isActive == true
        )
        _miniPlayPauseShowsPause.value = shouldMiniPlayPauseShowPause(
            pendingAutoStart = pending,
            playWhenReady = active?.playWhenReady == true,
            playbackState = active?.playbackState ?: Player.STATE_IDLE,
            hasMediaItem = active?.currentMediaItem != null,
            playbackSuppressed = active != null &&
                active.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            hasPlayerError = active?.playerError != null,
        )
    }

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue: StateFlow<List<Song>> = _queue.asStateFlow()

    /** 当前队列来源（如「我喜欢的音乐」「全部歌曲」），用于播放页顶部展示 */
    private val _queueSource = MutableStateFlow("")
    val queueSource: StateFlow<String> = _queueSource.asStateFlow()
    private val _queuePlaylistKey = MutableStateFlow<String?>(null)
    val queuePlaylistKey: StateFlow<String?> = _queuePlaylistKey.asStateFlow()
    private val _historyReplayDay = MutableStateFlow<LocalDate?>(null)
    internal val historyReplayDay: StateFlow<LocalDate?> = _historyReplayDay.asStateFlow()
    private var queuePlaylistArtworkUrl: String? = null
    private var queueRecentAccountOwner: String? = null
    private val mutableRecentAccountRevision = MutableStateFlow(0L)
    internal val recentAccountRevision = mutableRecentAccountRevision.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_ALL)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _playMode = MutableStateFlow(PlayMode.LIST_LOOP)
    val playMode: StateFlow<PlayMode> = _playMode.asStateFlow()

    private val prefetchNavigationRevision = MutableStateFlow(0L)
    private val neighborAudioRevision = MutableStateFlow(0L)
    private val neighborAudioResolutions = LinkedHashMap<String, NeighborAudioResolution>()
    internal val playbackPrefetchNeighbors: StateFlow<PlaybackPrefetchNeighbors> =
        combine(_queue, _currentSong, _playMode, _onlineTransitionPending, prefetchNavigationRevision,
            mutableRecentAccountRevision, neighborAudioRevision) {
            readPlaybackPrefetchNeighbors()
        }.stateIn(scope, SharingStarted.WhileSubscribed(60_000L), PlaybackPrefetchNeighbors())

    private val _sleepTimerState = MutableStateFlow(SleepTimerState())
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    private val _playbackQualityPreferences = MutableStateFlow(
        mapOf(
            MusicSource.NETEASE to defaultPlaybackQuality(MusicSource.NETEASE),
            MusicSource.QQ to defaultPlaybackQuality(MusicSource.QQ),
            MusicSource.KUGOU to defaultPlaybackQuality(MusicSource.KUGOU),
        )
    )
    val playbackQualityPreferences: StateFlow<Map<MusicSource, PlaybackQuality>> =
        _playbackQualityPreferences.asStateFlow()

    private val _qualitySwitching = MutableStateFlow(false)
    val qualitySwitching: StateFlow<Boolean> = _qualitySwitching.asStateFlow()

    /** Only unresolved failures reach the UI; automatic recovery keeps its own failure evidence. */
    private val playbackFailureNotices = PlaybackFailureNotices()
    val playbackError: StateFlow<String?> = playbackFailureNotices.notice

    init {
        observeListeningAccounts()
        scope.launch {
            settingsRepository.privatePlaybackAccountEnabled.distinctUntilChanged().drop(1).collectLatest {
                refreshPrivatePlaybackPolicy(it)
            }
        }
        scope.launch {
            settingsRepository.playbackInterruptionSettings.collectLatest {
                interruptionSettings = it
                interruptionHandler?.updateSettings(it)
            }
        }
        scope.launch {
            settingsRepository.playbackQualityPreferences.collectLatest {
                _playbackQualityPreferences.value = it
            }
        }
        scope.launch {
            settingsRepository.ncblListenSyncEnabled.collectLatest {
                ncblListenSync.syncEnabled = it
            }
        }
        val modeRestoreVersion = explicitPlayModeVersion
        playModeRestoreJob = scope.launch {
            val restoredMode = decodePlayMode(settingsRepository.playModeName.first())
            if (explicitPlayModeVersion != modeRestoreVersion) return@launch
            if (historyDayOriginalPlayMode != null) {
                historyDayOriginalPlayMode = restoredMode
                return@launch
            }
            // Restore the observable state without eagerly constructing ExoPlayer. The real player
            // inherits this mode in buildPlayer(), and session restore re-applies it after the
            // local/online queue type is known.
            _playMode.value = restoredMode
            _shuffleEnabled.value = restoredMode == PlayMode.SHUFFLE
            _repeatMode.value = if (restoredMode == PlayMode.REPEAT_ONE) {
                Player.REPEAT_MODE_ONE
            } else {
                Player.REPEAT_MODE_ALL
            }
        }
        ContextCompat.registerReceiver(context, listeningClockChanges, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        startPositionTicker()
    }

    private fun observeListeningAccounts() {
        scope.launch {
            musicPlugins.accountChanges.collect { pluginId ->
                mutableRecentAccountRevision.value++
                if (_currentSong.value?.pluginId == pluginId) {
                    historyPlaybackIntentEpoch++
                    submitListening(captureListeningState(), listeningClock.now(), ListeningBoundary(
                        UUID.randomUUID().toString(), ListeningBoundaryKind.ACCOUNT_SCOPE_CHANGED, lastListeningState,
                    ))
                }
            }
        }
        scope.launch {
            neteaseAccounts.session.flowOn(Dispatchers.IO).collect { session ->
                val source = MusicSource.NETEASE
                val account = when {
                    // This API also emits null after an unreadable session; it cannot prove logout.
                    session == null -> ListeningAccountScope.Unresolved(source.name)
                    session.profile.userId > 0 -> ListeningAccountScope.Online(source.name, session.profile.userId.toString())
                    else -> ListeningAccountScope.Unresolved(source.name)
                }
                updateListeningAccount(source, account)
            }
        }
        MusicSource.entries.filter { it != MusicSource.LOCAL && it != MusicSource.NETEASE && it != MusicSource.PLUGIN }.forEach { source ->
            scope.launch {
                platformAccounts.session(source).flowOn(Dispatchers.IO).collect { session ->
                    val account = when {
                        session == null -> ListeningAccountScope.Unresolved(source.name)
                        !session.loggedIn -> ListeningAccountScope.Guest(source.name)
                        session.userId.isNotBlank() -> ListeningAccountScope.Online(source.name, session.userId)
                        else -> ListeningAccountScope.Unresolved(source.name)
                    }
                    updateListeningAccount(source, account)
                }
            }
        }
    }

    private fun updateListeningAccount(source: MusicSource, account: ListeningAccountScope) {
        if (listeningAccountScopes[source] == account) return
        historyPlaybackIntentEpoch++
        val before = captureListeningState()
        val sampledAt = listeningClock.now()
        listeningAccountScopes[source] = account
        mutableRecentAccountRevision.value++
        if (_currentSong.value?.source == source) {
            submitListening(
                captureListeningState(), sampledAt,
                ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.ACCOUNT_SCOPE_CHANGED, before),
            )
        }
    }

    internal fun recentAccountOwner(song: Song): String? {
        val sourceKey = song.recentSourceKey() ?: return null
        val account = when (song.source) {
            MusicSource.LOCAL -> return null
            MusicSource.PLUGIN -> musicPlugins.accountScope(song.pluginId.orEmpty())
            else -> when (val scope = listeningAccountScopes[song.source]) {
                is ListeningAccountScope.Online -> "account:${scope.userId}"
                is ListeningAccountScope.Guest -> "guest"
                else -> return null
            }
        }
        return "$sourceKey|$account"
    }

    private fun verifiedQueueRecentOwner(songs: List<Song>, ids: List<Long>): String? {
        val source = recentQueueSourceKey(ids, songs) ?: return null
        return queueRecentAccountOwner?.takeIf { it.startsWith("$source|") }
    }

    private fun listeningTrackIdentity(song: Song): TrackIdentity? = if (song.isLocal) {
        listeningDeviceScope?.let { device -> TrackIdentity.Local(device, song.id) }
    } else {
        TrackIdentity.Online(song.sourceIdentity, song.remoteId?.takeIf(String::isNotBlank) ?: song.id.toString(),
            song.remoteId.isNullOrBlank())
    }

    internal fun matchesHistoryReplayTrack(recorded: TrackIdentity, song: Song?): Boolean =
        historyReplayTrackMatches(recorded, song?.let(::listeningTrackIdentity))

    private fun captureListeningState(): ListeningPlaybackState {
        val song = _currentSong.value
        val active = playerInstance
        val uid = queueItemUids.getOrNull(currentQueueIndex())
        val scope = listeningDeviceScope
        val identity = song?.let(::listeningTrackIdentity)
        val account = song?.let {
            if (it.isLocal) scope?.let { device -> ListeningAccountScope.Local(device) }
            else if (it.source == MusicSource.PLUGIN) {
                val owner = musicPlugins.accountScope(it.pluginId.orEmpty())
                if (owner == "guest") ListeningAccountScope.Guest(it.sourceIdentity)
                else ListeningAccountScope.Online(it.sourceIdentity, owner)
            }
            else listeningAccountScopes[it.source] ?: ListeningAccountScope.Unresolved(it.source.name)
        }
        val context = if (identity != null && account != null && uid != null) {
            ListeningContext(identity, account, uid, listeningGeneration)
        } else null
        return ListeningPlaybackState(
            context = context,
            isActuallyPlaying = active?.isPlaying == true,
            positionMs = active?.takeIf { it.mediaItemCount > 0 }?.currentPosition?.coerceAtLeast(0L) ?: _positionMs.value.coerceAtLeast(0L),
            completeDurationMs = song?.durationMs?.takeIf { it > 0L },
            mediaDurationMs = active?.duration?.takeIf { it > 0L },
            isTrial = song?.isTrial == true,
        )
    }

    private fun listeningMetadata(): ListeningTrackMetadata? = _currentSong.value?.let { song ->
        ListeningTrackMetadata(song.title, song.artist, song.album, song.albumArtUri.toString())
    }

    private fun listeningInput(
        state: ListeningPlaybackState,
        sampledAt: ListeningTime = listeningClock.now(),
        boundary: ListeningBoundary? = null,
    ): ListeningInput {
        lastListeningState = state
        lastListeningTime = sampledAt
        return ListeningInput(listeningProcessId, ++listeningInputSequence, state, boundary, sampledAt)
    }

    private fun submitListening(
        state: ListeningPlaybackState = captureListeningState(),
        sampledAt: ListeningTime = listeningClock.now(),
        boundary: ListeningBoundary? = null,
        fromPositionTicker: Boolean = false,
    ) {
        listeningRecorder.submit(listeningInput(state, sampledAt, boundary), listeningMetadata())
        if (!fromPositionTicker) wakePositionTicker()
    }

    private fun wakePositionTicker() {
        // Player and intent events already record their actual event-time evidence.
        // Wake only a slow wait (background playback or idle health), without creating a second 250ms sampler.
        if (positionTickerIntervalMs > PlaybackClockCadence.PLAYING_INTERVAL_MS) {
            positionTickerWakeups.trySend(Unit)
        }
    }

    /** End the old intent before queue/index mutation; new audio starts only on native evidence. */
    private fun listeningIntent(reason: ListeningEndReason, before: ListeningPlaybackState = captureListeningState()) {
        val time = listeningClock.now()
        listeningGeneration++
        listeningSemanticPending = true
        listeningEnded = false
        val after = before.copy(isActuallyPlaying = false, context = before.context?.copy(playbackGeneration = listeningGeneration))
        submitListening(after, time, ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.INTENT_CHANGED, before, reason))
    }

    private fun endListening(reason: ListeningEndReason) {
        val before = captureListeningState()
        listeningSemanticPending = true
        listeningEnded = true
        submitListening(
            before.copy(isActuallyPlaying = false), listeningClock.now(),
            ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.END, before, reason),
        )
    }

    private fun resourceListeningBoundary(before: ListeningPlaybackState, time: ListeningTime) {
        listeningSemanticPending = true
        submitListening(captureListeningState(), time, ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.RESOURCE_REPLACED, before))
    }

    suspend fun retryListeningRecords() = listeningManagementMutex.withLock {
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            listeningRecorder.retry(listeningInput(captureListeningState()), listeningMetadata())
        }
    }

    suspend fun setListeningRecordingEnabled(enabled: Boolean) = withListeningRecordManagement {
        listeningRecords.setRecordingEnabled(enabled)
    }

    /** Audio keeps its state; management gaps never become historical listening. */
    suspend fun <T> withListeningRecordManagement(block: suspend () -> T): T = listeningManagementMutex.withLock {
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            historyPlaybackIntentEpoch++
            val before = captureListeningState()
            val time = listeningClock.now()
            val pause = listeningInput(
                before.copy(isActuallyPlaying = false), time,
                ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.RECORDING_DISABLED, before),
            )
            var originalFailure: Throwable? = null
            try {
                listeningRecorder.pauseForManagement(pause)
                block()
            } catch (failure: Throwable) {
                originalFailure = failure
                throw failure
            } finally {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        listeningRecorder.resumeAfterManagement(listeningInput(captureListeningState()), listeningMetadata())
                    }
                } catch (resumeFailure: Throwable) {
                    val original = originalFailure
                    if (original == null) throw resumeFailure
                    if (resumeFailure !== original) original.addSuppressed(resumeFailure)
                }
            }
        }
    }

    // The process prefix keeps persisted listening items distinct across sessions.
    private fun nextQueueItemUid(): String = "$listeningProcessId:${++queueItemUidSequence}"

    private fun resetListeningQueue() {
        historyPlaybackIntentEpoch++
        firstOnlineQueuePrefetchUid = null
        queueItemUids.clear()
        repeat(queueSongs.size) { queueItemUids += nextQueueItemUid() }
    }

    private fun refreshPrivatePlaybackPolicy(enabled: Boolean) {
        val index = currentQueueIndex()
        val current = queueSongs.getOrNull(index)
        val active = playerInstance
        val position = if (active != null && active.mediaItemCount > 0) active.currentPosition else _positionMs.value
        val autoplay = active?.playWhenReady == true || _onlineTransitionPending.value
        val pending = _onlineTransitionPending.value || emptyTimelineResumeJob?.isActive == true || _qualitySwitching.value
        advanceLazyOnlineQueueRequest() // Also invalidates adjacent-track and quality requests.
        emptyTimelineResumeJob?.cancel()
        emptyTimelineResumeJob = null
        _onlineTransitionPending.value = false
        onlineRefreshAttemptKey = null
        queueSongs.indices.forEach { i ->
            if (queueSongs[i].source in setOf(MusicSource.NETEASE, MusicSource.KUGOU)) {
                queueSongs[i] = queueSongs[i].withoutAccountPlaybackResolution()
            }
        }
        val mustResolve = current != null && current.source in setOf(MusicSource.NETEASE, MusicSource.KUGOU) &&
            ((!enabled && current.usesPrivatePlaybackAccount) || pending ||
                 (enabled && (current.isTrial || playbackFailureNotices.failure != null)))
        // Keep the current item's ownership marker while its stream continues unchanged.
        if (!mustResolve && current != null && index in queueSongs.indices) queueSongs[index] = current
        _queue.value = queueSongs.toList()
        if (mustResolve) {
            val listeningBefore = captureListeningState()
            val listeningTime = listeningClock.now()
            listeningSemanticPending = true
            active?.pause()
            active?.clearMediaItems() // Revoked URLs must not remain resumable after a failed lookup.
            lazyOnlineQueueIndex = index
            _currentSong.value = queueSongs[index]
            _positionMs.value = position
            resourceListeningBoundary(listeningBefore, listeningTime)
            playLazyOnlineQueueAt(index, position, autoplay)
        } else {
            persistCurrentQueue(position)
            if (index >= 0) prefetchOnlineQueueAround(index)
        }
        publishMiniPlayPause()
    }

    fun releasePlayer() {
        endListening(ListeningEndReason.PLAYER_RELEASED)
        interruptionHandler?.release()
        interruptionHandler = null
        _onlineTransitionPending.value = false
        advanceLazyOnlineQueueRequest()
        emptyTimelineResumeJob?.cancel()
        emptyTimelineResumeJob = null
        suppressPendingAutoplay = true
        sleepTimerGeneration++
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        playerInstance?.setPauseAtEndOfMediaItems(false)
        _sleepTimerState.value = _sleepTimerState.value.asInactive()
        playerInstance?.let { player ->
            if (player.mediaItemCount > 0) {
                _positionMs.value = player.currentPosition.coerceAtLeast(0L)
                val mediaKey = player.currentMediaItem?.mediaId.orEmpty()
                val mediaDurationMs = player.duration
                if (mediaKey.isNotBlank() && mediaDurationMs > 0L) {
                    releasedPlayerDuration = PlaybackRecoveryDuration(mediaKey, mediaDurationMs)
                } else if (releasedPlayerDuration?.songKey != mediaKey) {
                    releasedPlayerDuration = null
                }
                if (mediaDurationMs > 0L) _durationMs.value = mediaDurationMs
            }
            // The recorder has already ended this event; persist the actual session position.
            flushPendingStats(_currentSong.value?.stableKey, player)
            player.release()
        }
        playerInstance = null
        _isPlaying.value = false
        prefetchNavigationRevision.value++
        publishMiniPlayPause()
    }

    /**
     * App 启动时恢复上次播放会话：
     * 还原队列、当前歌曲与播放进度，保持暂停状态，用户点播放即从原位置继续。
     */
    fun restoreSession() {
        if (startupRestoreJob?.isActive == true) return
        if (queueSongs.isNotEmpty()) {
            _sessionMetadataReady.value = true
            return // 本次进程已播放过，不覆盖
        }
        startupActions.begin()
        startupRestoreJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val startup = playbackSessionRepository.startupSession.first()
                if (queueSongs.isNotEmpty() || _currentSong.value != null) {
                    _sessionMetadataReady.value = true
                    return@launch
                }
                if (startup != null) {
                    startupPreviewKey = startup.song.stableKey
                    _currentSong.value = startup.song
                    _queueSource.value = startup.source
                    _queuePlaylistKey.value = startup.playlistKey
                    queuePlaylistArtworkUrl = null
                    _positionMs.value = startup.positionMs
                    _durationMs.value = startup.song.durationMs.coerceAtLeast(0L)
                }
                val session = playbackSessionRepository.session.first()
                if (session == null) {
                    if (queueSongs.isEmpty() && _currentSong.value?.stableKey == startupPreviewKey) {
                        _currentSong.value = null
                    }
                    _sessionMetadataReady.value = true
                    return@launch
                }
                val embedded = session.songs
                val songs = if (embedded.isNotEmpty()) {
                    embedded
                } else {
                    val allSongs = runCatching { musicRepository.loadSongs() }.getOrNull().orEmpty()
                    val byId = allSongs.associateBy { it.id }
                    session.songIds.mapNotNull { byId[it] }
                }
                if (songs.isEmpty()) {
                    if (queueSongs.isEmpty() && _currentSong.value?.stableKey == startupPreviewKey) {
                        _currentSong.value = null
                    }
                    _sessionMetadataReady.value = true
                    return@launch
                }

                val index = session.index.coerceIn(0, songs.size - 1)
                // Publishing our own preview is not a user-selected queue. A replacement queue is.
                if (queueSongs.isNotEmpty() ||
                    (_currentSong.value != null && _currentSong.value?.stableKey != startupPreviewKey)) {
                    _sessionMetadataReady.value = true
                    return@launch
                }
                val position = session.positionMs
                val expectedKeys = songs.map(Song::stableKey)
                queueSongs.clear()
                queueSongs.addAll(songs)
                resetListeningQueue()
                _queueSource.value = session.source
                _queuePlaylistKey.value = session.playlistKey
                _historyReplayDay.value = restoredHistoryReplayDay(
                    session.source, session.playlistKey, session.orderedHistoryDay, session.replayEpochDay,
                )
                queuePlaylistArtworkUrl = null
                queueRecentAccountOwner = session.accountOwner
                _queue.value = songs
                _currentSong.value = songs[index]
                _positionMs.value = position
                _durationMs.value = songs[index].durationMs.coerceAtLeast(0L)
                // Visible metadata never waits for favourite restoration, play mode, or a URL.
                startupFavoriteRestorer.restore(songs[index])
                if (queueSongs.map(Song::stableKey) != expectedKeys ||
                    _currentSong.value?.stableKey != songs[index].stableKey) {
                    _sessionMetadataReady.value = true
                    return@launch
                }
                playModeRestoreJob?.join()
                _sessionMetadataReady.value = true
                lazyOnlineQueueIndex = if (songs.all(Song::isLocal)) null else index
                configureHistoryDayOrder(session.orderedHistoryDay)
                // Re-apply after the queue type is known: online lazy queues intentionally use
                // Media3 repeat-off while their logical loop/shuffle is handled by this controller.
                applyPlayMode(_playMode.value, persist = false)
                Log.d(TAG, "restoreSession metadata: ${songs.size} songs, index=$index, pos=$position")
                checkpointWriter.enqueue { playbackSessionRepository.ensureStartupSong(session) }

                if (songs.all(Song::isLocal)) {
                    player.setMediaItems(songs.map { it.toMediaItem() }, index, position)
                    player.prepare() // 只准备不播放，保持暂停
                    updateCurrentSong()
                    _positionMs.value = position
                    dispatchStartupActions()
                    return@launch
                }

                // An early tap is an explicit intent against the full queue, never the preview.
                // Its existing recovery path resolves/prepares the requested item only once.
                if (dispatchStartupActions()) return@launch

                // 在线队列先只解析当前歌曲。播放条、播放页和队列元数据已经显示，
                // 无需等待整份歌单逐首换取短期播放地址。
                val request = advanceLazyOnlineQueueRequest()
                val currentResolution = remoteMusicRepository.resolvePlayback(songs[index])
                val playable = currentResolution.song ?: return@launch
                if (request != lazyOnlineQueueRequest) return@launch
                if (queueSongs.map(Song::stableKey) != expectedKeys) return@launch
                queueSongs[index] = playable
                _queue.value = queueSongs.toList()
                _currentSong.value = playable
                player.setMediaItems(listOf(playable.toMediaItem()), 0, position)
                player.repeatMode = if (_playMode.value == PlayMode.REPEAT_ONE) {
                    Player.REPEAT_MODE_ONE
                } else {
                    Player.REPEAT_MODE_OFF
                }
                player.prepare()
                _positionMs.value = position
                prefetchOnlineQueueAround(index)
            } finally {
                startupPreviewKey = null
                startupActions.abandon()
            }
        }
        startupRestoreJob?.start()
    }

    private fun deferStartupAction(startsPlayback: Boolean = true, action: () -> Unit): Boolean {
        return startupActions.defer(startsPlayback, action)
    }

    private fun dispatchStartupActions(): Boolean = startupActions.finish()

    private fun replaceStartupRestoration() {
        startupActions.abandon()
        startupRestoreJob?.cancel()
        startupPreviewKey = null
        _sessionMetadataReady.value = true
    }

    private fun supportsCancelableQueueResolution(source: MusicSource): Boolean =
        source == MusicSource.NETEASE || source == MusicSource.QQ || source == MusicSource.KUGOU || source == MusicSource.PLUGIN

    /** Invalidate the old generation before cancelling its obsolete URL reads. */
    private fun advanceLazyOnlineQueueRequest(
        preserveNeteaseKey: String? = null,
        invalidateNeighborAudio: Boolean = true,
    ): Long {
        firstStreamReconnect?.cancel()
        firstStreamReconnect = null
        emptyTimelineRecoveryProgress = null
        playbackFailureNotices.dismiss()
        val request = ++lazyOnlineQueueRequest
        if (invalidateNeighborAudio) neighborAudioRevision.value++
        val keepQueueResolution = pendingQueueResolutionSharesFlight &&
            preserveNeteaseKey != null && pendingQueueResolutionKey == preserveNeteaseKey
        if (!keepQueueResolution) {
            val previous = pendingQueueResolution
            pendingQueueResolution = null
            pendingQueueResolutionKey = null
            pendingQueueResolutionSharesFlight = false
            previous?.cancel()
        }
        // Keep a matching in-flight prefetch alive long enough for the new current-song
        // resolution to share it. A coordinator flight survives while any waiter needs it.
        val stalePrefetch = pendingQueuePrefetch
            .filterValues { (key, sharesFlight) ->
                !sharesFlight || preserveNeteaseKey == null || key != preserveNeteaseKey
            }
            .keys.toList()
        stalePrefetch.forEach { job -> pendingQueuePrefetch.remove(job); job.cancel() }
        return request
    }

    /** 在线队列只解析目标歌曲；单首播放结束后也由这里按队列顺序解析下一首。 */
    private fun playLazyOnlineQueueAt(index: Int, positionMs: Long = 0L, autoplay: Boolean = true) {
        if (lazyOnlineQueueIndex == null || index !in queueSongs.indices) return
        val target = queueSongs[index]
        if (queueItemUids.getOrNull(index) != firstOnlineQueuePrefetchUid) firstOnlineQueuePrefetchUid = null
        // A matching prefetch may already own the same shared flight: let the new caller join it.
        val request = advanceLazyOnlineQueueRequest(preserveNeteaseKey = target.stableKey)
        // A replacement pause is not a user pause: retain the existing foreground service
        // while resolving the next URL, including the brief BUFFERING/play() hand-off.
        _onlineTransitionPending.value = autoplay && !suppressPendingAutoplay
        miniReplacementRequest = request.takeIf { _onlineTransitionPending.value }
        player.pause()
        publishMiniPlayPause()
        playbackFailureNotices.clear()
        lazyOnlineQueueIndex = index
        _currentSong.value = target
        prefetchNavigationRevision.value++
        _positionMs.value = positionMs
        _durationMs.value = target.durationMs.coerceAtLeast(0L)
        // Save the requested index immediately, but streaming must not wait for whole-queue I/O.
        // Only the corresponding writer jobs read and publish this selection's proof.
        var selectionCommit: PlaybackSessionRepository.OnlineQueueCommit? = null
        persistCurrentQueue(positionMs) { snapshot, recent ->
            selectionCommit = playbackSessionRepository.saveSelectedOnlineQueue(snapshot, recent)
        }
        val resolutionJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
            if (request != lazyOnlineQueueRequest) return@launch
            val cached = liveNeighborAudioResolution(index, target)
            if (request != lazyOnlineQueueRequest || lazyOnlineQueueIndex != index) return@launch
            val playable = if (cached != null && target.source != MusicSource.PLUGIN) {
                cached.song
            } else if (target.isLocal || (target.remoteStreamUrl != null && target.source != MusicSource.PLUGIN)) {
                target
            } else {
                val resolution = try { remoteMusicRepository.resolvePlayback(target) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { RemoteMusicRepository.PlaybackResolution(null, "播放地址暂时无法读取，请重试") }
                if (request != lazyOnlineQueueRequest) return@launch
                resolution.song ?: run {
                    playbackResolutionFailureNotice(
                        resolution.message, resolution.externalStarted,
                        "这首歌暂时无法播放，请选择其他歌曲或重试",
                    )?.let(playbackFailureNotices::report)
                    return@launch
                }
            }
            val cacheKey = cached?.takeIf { candidate ->
                neighborAudioKey(playable, candidate.authority) == candidate.cacheKey &&
                    (target.source != MusicSource.PLUGIN || readNeighborAudioAuthority(playable) == candidate.authority)
            }?.cacheKey
            if (request != lazyOnlineQueueRequest || lazyOnlineQueueIndex != index) return@launch
            if (queueSongs.getOrNull(index)?.stableKey != target.stableKey) return@launch
            queueSongs[index] = playable
            _queue.value = queueSongs.toList()
            _currentSong.value = playable
            player.setMediaItem(playable.toMediaItem(cacheKey), positionMs)
            player.repeatMode = if (_playMode.value == PlayMode.REPEAT_ONE) {
                Player.REPEAT_MODE_ONE
            } else {
                Player.REPEAT_MODE_OFF
            }
            player.prepare()
            if (autoplay && !suppressPendingAutoplay) {
                player.play()
                startPlaybackService()
            }
            persistCurrentQueue(positionMs) { snapshot, recent ->
                playbackSessionRepository.saveResolvedOnlineQueue(snapshot, recent, selectionCommit)
            }
            prefetchOnlineQueueAround(index)
            } finally {
                if (request == lazyOnlineQueueRequest) {
                    _onlineTransitionPending.value = false
                    miniReplacementRequest = null
                    // The same sample sees Media3's accepted play intent when the URL request hands off.
                    publishMiniPlayPause()
                }
            }
        }
        if (supportsCancelableQueueResolution(target.source) && (target.remoteStreamUrl == null || target.source == MusicSource.PLUGIN)) {
            pendingQueueResolution = resolutionJob
            pendingQueueResolutionKey = target.stableKey
            pendingQueueResolutionSharesFlight = target.source != MusicSource.SPOTIFY && target.source != MusicSource.PLUGIN
        }
        resolutionJob.start()
    }

    /**
     * Starts an online playlist with its complete metadata queue visible immediately. Media3 only
     * receives the resolved current item; nearby items are warmed in the background and every
     * other item is resolved when the user reaches it. This avoids hundreds of up-front URL calls.
     */
    fun playOnlineQueue(
        songs: List<Song>,
        startIndex: Int,
        playableCurrent: Song,
        source: String,
        startPositionMs: Long = 0L,
        playlistKey: String? = null,
        orderedHistoryDay: Boolean = false,
        playlistArtworkUrl: String? = null,
        shuffle: Boolean? = null,
        replayDay: LocalDate? = null,
    ) {
        if (songs.isEmpty() || startIndex !in songs.indices) return
        if (songs[startIndex].stableKey != playableCurrent.stableKey) return
        replaceStartupRestoration()
        val requestedMode = if (orderedHistoryDay) null else shuffle?.let {
            if (it) PlayMode.SHUFFLE else PlayMode.LIST_LOOP
        }
        if (requestedMode != null) {
            explicitPlayModeVersion++
            historyDayOriginalPlayMode = null
        } else {
            configureHistoryDayOrder(orderedHistoryDay)
        }

        listeningIntent(ListeningEndReason.REPLACED_INTENT)
        prepareForExplicitPlayback()
        playbackFailureNotices.clear()
        advanceLazyOnlineQueueRequest()
        lazyOnlineQueueIndex = startIndex

        queueSongs.clear()
        queueSongs.addAll(songs)
        resetListeningQueue()
        queueSongs[startIndex] = playableCurrent
        _queueSource.value = source
        _queuePlaylistKey.value = playlistKey
        _historyReplayDay.value = replayDay
        queuePlaylistArtworkUrl = playlistArtworkUrl?.takeIf { playlistKey != null && it.isNotBlank() }
        queueRecentAccountOwner = recentAccountOwner(playableCurrent)
        _queue.value = queueSongs.toList()
        _currentSong.value = playableCurrent
        _positionMs.value = startPositionMs
        _durationMs.value = playableCurrent.durationMs.coerceAtLeast(0L)
        applyPlayMode(requestedMode ?: _playMode.value, persist = requestedMode != null)

        // Let the first stream start before resolving neighbouring items. The UID follows the
        // current entry through queue edits and remains pending if playback is paused first.
        firstOnlineQueuePrefetchUid = queueItemUids.getOrNull(startIndex)
        val activePlayer = player
        val firstItem = playableCurrent.toMediaItem()
        activePlayer.setMediaItem(firstItem, startPositionMs)
        activePlayer.prepare()
        activePlayer.play()
        if (firstItem.localConfiguration?.uri?.scheme in setOf("http", "https")) {
            reconnectEmptyFirstStream(activePlayer, firstItem, startPositionMs)
        }
        persistCurrentQueue()
        startPlaybackService()
    }

    private fun reconnectEmptyFirstStream(activePlayer: ExoPlayer, firstItem: MediaItem, startPositionMs: Long) {
        val firstUid = firstOnlineQueuePrefetchUid ?: return
        firstStreamReconnect = scope.launch {
            delay(3_000L)
            firstStreamReconnect = null
            val index = lazyOnlineQueueIndex ?: return@launch
            if (playerInstance !== activePlayer || queueItemUids.getOrNull(index) != firstUid ||
                activePlayer.currentMediaItem != firstItem || !activePlayer.playWhenReady ||
                activePlayer.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                activePlayer.playbackState != Player.STATE_BUFFERING ||
                activePlayer.currentPosition != startPositionMs ||
                activePlayer.bufferedPosition > startPositionMs
            ) return@launch
            // This first connection delivered no media. Reopen it once with the same URL and headers.
            Log.d(TAG, "initialStreamReconnect")
            activePlayer.stop()
            activePlayer.setMediaItem(firstItem, startPositionMs)
            activePlayer.prepare()
            activePlayer.play()
        }
    }

    private fun startDeferredOnlineQueuePrefetch(activePlayer: Player) {
        val firstUid = firstOnlineQueuePrefetchUid ?: return
        val index = lazyOnlineQueueIndex ?: return
        if (playerInstance !== activePlayer || !activePlayer.isPlaying) return
        if (queueItemUids.getOrNull(index) != firstUid) return
        val current = queueSongs.getOrNull(index) ?: return
        if (activePlayer.currentMediaItem?.mediaId != current.stableKey) return
        firstOnlineQueuePrefetchUid = null
        firstStreamReconnect?.cancel()
        firstStreamReconnect = null
        prefetchOnlineQueueAround(index)
    }

    /**
     * Immediately warms cover pixels, mirrored extended reflection, Home ambient diffusion,
     * dynamic stage tint, and parsed lyrics in parallel while a tapped song resolves its URL.
     */
    internal fun warmTrackForPlayback(song: Song) {
        scope.launch {
            val decodeSidePx = context.resources.displayMetrics.widthPixels.coerceIn(300, 1440)
            launch {
                if (song.isLocal || !song.remoteArtworkUrl.isNullOrBlank()) {
                    runCatching { warmPlayerAndSharedArtwork(context, song.albumArtUri, decodeSidePx) }
                }
            }
            launch {
                runCatching {
                    lyricsRepository.get().loadLyrics(
                        song,
                        includeWordTimings = true,
                        preferNativeWordLines = true,
                        recordReadFailure = false,
                    )
                }
            }
        }
    }

    private fun prefetchOnlineQueueAround(centerIndex: Int) {
        if (lazyOnlineQueueIndex == null || queueSongs.size <= 1) return
        if (firstOnlineQueuePrefetchUid != null && queueItemUids.getOrNull(centerIndex) == firstOnlineQueuePrefetchUid) return
        val request = lazyOnlineQueueRequest
        val indexes = if (_playMode.value == PlayMode.SHUFFLE) {
            val neighbors = onlineShuffleNavigator.knownNeighbors(queueSongs.size, centerIndex, 4)
            (neighbors.next + neighbors.previous).distinct()
        } else {
            onlineQueuePrefetchIndexes(queueSongs.size, centerIndex)
        }

        scope.launch {
            val prefetchJob = coroutineContext[Job] ?: return@launch
            coroutineScope {
                indexes.forEach { originalIndex ->
                    launch {
                        if (request != lazyOnlineQueueRequest || lazyOnlineQueueIndex == null) return@launch
                        val target = queueSongs.getOrNull(originalIndex) ?: return@launch
                        if (target.isLocal || target.source == MusicSource.PLUGIN || target.remoteStreamUrl != null) return@launch

                        val playable = if (supportsCancelableQueueResolution(target.source)) {
                            val myJob = coroutineContext[Job] ?: prefetchJob
                            pendingQueuePrefetch[myJob] = target.stableKey to (target.source != MusicSource.SPOTIFY)
                            try { remoteMusicRepository.resolvePlayback(target).song }
                            finally { pendingQueuePrefetch.remove(myJob) }
                        } else {
                            remoteMusicRepository.resolvePlayback(target).song
                        } ?: return@launch
                        if (request != lazyOnlineQueueRequest || lazyOnlineQueueIndex == null) return@launch
                        val liveIndex = queueSongs.indexOfFirst { it.stableKey == target.stableKey }
                        if (liveIndex >= 0 && queueSongs[liveIndex].remoteStreamUrl == null) {
                            queueSongs[liveIndex] = playable
                        }
                    }
                }
            }
            if (request == lazyOnlineQueueRequest) _queue.value = queueSongs.toList()
        }
    }

    private fun buildPlayer(): ExoPlayer {
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink {
                // Keep SONG's existing 1.4 PCM buffering policy during the engine migration.
                // 1.11 otherwise changes this to a fixed 500 ms output buffer.
                val audioOutput = AudioTrackAudioOutputProvider.Builder(context)
                    .setAudioTrackBufferSizeProvider(DefaultAudioTrackBufferSizeProvider.Builder()
                        .setPcmBufferMultiplicationFactor(4)
                        .setMinPcmBufferDurationUs(250_000)
                        .setMaxPcmBufferDurationUs(750_000)
                        .build())
                    .build()
                return VisualClockAudioSink(DefaultAudioSink.Builder(context)
                    .setAudioOutputProvider(audioOutput)
                    .setAudioProcessorChain(
                        DefaultAudioSink.DefaultAudioProcessorChain(spectrumProcessor)
                    )
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .build(), spectrumProcessor)
            }
        }

        // Start audible playback after ~550 ms of buffered audio for fast track start while keeping
        // 2 s rebuffer cushion for weak-network stability.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 550,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(playbackMediaSourceFactory(context, httpClients))
            .setLoadControl(loadControl)
            // Preserve the existing position-update cadence for the native/Emily clock.
            // Dynamic scheduling is a separate behavior change from this library upgrade.
            .experimentalSetDynamicSchedulingEnabled(false)
            // Until the actual timeline is known, retain the Wi-Fi policy for online playback.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ !interruptionSettings.allowConcurrentPlayback,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .also { p ->
                // Controller may outlive a released service/player instance. Rebuilt Media3 state
                // must therefore inherit the remembered logical mode instead of reverting to loop.
                p.shuffleModeEnabled = _playMode.value == PlayMode.SHUFFLE
                p.repeatMode = when {
                    _playMode.value == PlayMode.REPEAT_ONE -> Player.REPEAT_MODE_ONE
                    lazyOnlineQueueIndex != null -> Player.REPEAT_MODE_OFF
                    else -> Player.REPEAT_MODE_ALL
                }
                p.addListener(object : Player.Listener {
                    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                        if (playerInstance !== p) return
                        val localOnly = usesOnlyLocalPlaybackWakeSources(
                            p.mediaItemCount, lazyOnlineQueue = lazyOnlineQueueIndex != null,
                        ) { index ->
                            val item = p.getMediaItemAt(index)
                            val uri = item.localConfiguration?.uri
                            isLocalMediaStoreWakeItem(item.mediaId, uri?.scheme, uri?.authority, uri?.path)
                        }
                        // Both modes keep Media3's CPU wake lock. Only proven local queues can release Wi-Fi.
                        updatePlaybackWakeMode(if (localOnly) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (qualityMediaItemMutationDepth > 0) return
                        if (playerInstance === p) {
                            publishMiniPlayPause(p)
                            if (events.containsAny(
                                    Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                                    Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                                    Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_PLAYER_ERROR,
                                )) prefetchNavigationRevision.value++
                        }
                        publishRecoveryReadyProgress(p)
                        // UI may retain a playing intent through buffering. Only native evidence
                        // from this completed callback batch can extend the listening ledger.
                        submitListening()
                        listeningSemanticPending = false
                        startDeferredOnlineQueuePrefetch(p)
                    }

                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                        // System MediaController seek commands can bypass the app seek button.
                        if (listeningSemanticPending || reason !in setOf(Player.DISCONTINUITY_REASON_SEEK, Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) return
                        if (playerInstance === p) emptyTimelineRecoveryProgress = null
                        historyPlaybackIntentEpoch++
                        val before = (lastListeningState ?: captureListeningState()).copy(positionMs = oldPosition.positionMs.coerceAtLeast(0L))
                        if (oldPosition.mediaItemIndex != newPosition.mediaItemIndex) {
                            listeningIntent(ListeningEndReason.REPLACED_INTENT, before)
                        } else {
                            listeningSemanticPending = true
                            submitListening(captureListeningState(), listeningClock.now(), ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.SEEK, before))
                        }
                    }

                    override fun onIsPlayingChanged(playing: Boolean) {
                        if (playerInstance !== p) return
                        if (qualityMediaItemMutationDepth > 0) return
                        if (playing) {
                            if (p.currentMediaItem?.mediaId == _currentSong.value?.stableKey) {
                                playbackFailureNotices.clear()
                            }
                            // 也覆盖锁屏/蓝牙等直接经 MediaSession 发起的显式恢复播放。
                            suppressPendingAutoplay = false
                            _currentSong.value?.takeIf { it.source == MusicSource.PLUGIN }?.let { song ->
                                val item = "${queueItemUids.getOrNull(currentQueueIndex())}:${musicPlugins.accountScope(song.pluginId.orEmpty())}"
                                if (lastPluginPlayedItem != item) {
                                    lastPluginPlayedItem = item
                                    scope.launch {
                                        try { musicPlugins.played(song) }
                                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                        catch (_: Exception) { /* Playback remains owned by Media3. */ }
                                    }
                                }
                            }
                            _isPlaying.value = true
                            return
                        }
                        // 切歌/缓冲瞬间 isPlaying 会短暂跳为 false（状态离开 READY），
                        // 若播放器仍处于"想播放"状态且未结束，忽略这次闪烁，
                        // 避免播放按钮图标闪跳。
                        val stillActive =
                            p.playWhenReady && p.playbackState != Player.STATE_ENDED &&
                                p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                        if (!stillActive) {
                            _isPlaying.value = false
                            // Recording is sampled once in onEvents; save the paused session position.
                            flushPendingStats(
                                songStableKey = _currentSong.value?.stableKey,
                                player = p,
                            )
                        }
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (qualityMediaItemMutationDepth > 0 &&
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
                        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                            historyPlaybackIntentEpoch++
                        }
                        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                            // Old URL/quality work must not restart audio while another app owns focus.
                            historyPlaybackIntentEpoch++
                            suppressPendingAutoplay = true
                        }
                        // Seeking/buffering can already have made isPlaying false. A later pause
                        // then has no isPlaying callback, but must still save its final position.
                        if (!playWhenReady) flushPendingStats(_currentSong.value?.stableKey, p)
                        if (
                            !playWhenReady &&
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                            _sleepTimerState.value.waitingForTrackEnd &&
                            lazyOnlineQueueIndex == null
                        ) {
                            completeSleepTimerStop(p)
                        }
                    }

                    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                        // A transient loss can suppress audio while playWhenReady stays true.
                        // Preserve the interruption handler's resume policy, but cancel old replay work.
                        if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                            historyPlaybackIntentEpoch++
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (playerInstance !== p) return
                        if (!listeningSemanticPending && reason in setOf(Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)) {
                            listeningIntent(ListeningEndReason.FINISHED, lastListeningState ?: captureListeningState())
                        }
                        spectrumProcessor.setMediaIdentity(mediaItem?.mediaId.orEmpty(), mediaItem?.localConfiguration?.uri?.toString().orEmpty())
                        if (qualityMediaItemMutationDepth > 0 &&
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                            mediaItem?.mediaId == _currentSong.value?.stableKey) return
                        if (
                            _sleepTimerState.value.waitingForTrackEnd &&
                            reason in setOf(
                                Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                                Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT,
                            )
                        ) {
                            // 原生曲末暂停应在切歌前生效；这里覆盖同一帧到点/切歌的极窄竞态。
                            p.pause()
                            p.seekTo(0L)
                            completeSleepTimerStop(p)
                        }
                        // Keep session persistence separate from cumulative event storage.
                        flushPendingStats(
                            songStableKey = _currentSong.value?.stableKey,
                            player = p,
                        )
                        updateCurrentSong()
                        playbackFailureNotices.clear()
                        if (onlineRefreshAttemptKey?.startsWith("${mediaItem?.mediaId}:") != true) {
                            onlineRefreshAttemptKey = null
                        }
                        val recoveredProgress = emptyTimelineRecoveryProgress?.transition(
                            p, lazyOnlineQueueRequest, _currentSong.value?.stableKey, mediaItem?.mediaId,
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED, p.duration,
                        )
                        if (recoveredProgress == null) emptyTimelineRecoveryProgress = null
                        _positionMs.value = recoveredProgress?.positionMs ?: 0L
                        _durationMs.value = recoveredProgress?.durationMs ?: p.duration.coerceAtLeast(0L)
                        if (lazyOnlineQueueIndex == null) persistCurrentQueue(_positionMs.value)
                        // 记录最近播放
                        queueSongs.getOrNull(p.currentMediaItemIndex)?.let { song ->
                            if (song.isLocal) scope.launch {
                                recentDao.upsert(
                                    RecentPlayEntity(song.id, System.currentTimeMillis())
                                )
                            }
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playerInstance !== p) return
                        if (qualityMediaItemMutationDepth > 0) return
                        Log.d(TAG, "playbackState=$playbackState error=${p.playerError}")
                        when (playbackState) {
                            Player.STATE_READY -> {
                                if (p.currentMediaItem?.mediaId == _currentSong.value?.stableKey) {
                                    playbackFailureNotices.clear()
                                    // A healthy READY stream clears any prior expired-URL retry lock
                                    // so a later background pause can refresh the URL again if needed.
                                    onlineRefreshAttemptKey = null
                                }
                                updateCurrentSong()
                                if (!publishRecoveryReadyProgress(p)) {
                                    _durationMs.value = p.duration.coerceAtLeast(0L)
                                }
                                _isPlaying.value = p.isPlaying
                            }
                            Player.STATE_ENDED -> {
                                endListening(ListeningEndReason.FINISHED)
                                if (_sleepTimerState.value.waitingForTrackEnd) {
                                    // 在线懒队列只有一个 MediaItem，结束时先在这里截断自动续播。
                                    completeSleepTimerStop(p)
                                    return
                                }
                                val lazyIndex = lazyOnlineQueueIndex
                                if (p.playWhenReady && lazyIndex != null &&
                                    _playMode.value != PlayMode.REPEAT_ONE &&
                                    queueSongs.isNotEmpty()
                                ) {
                                    val nextIndex = nextLazyQueueIndex(lazyIndex)
                                    listeningIntent(ListeningEndReason.FINISHED)
                                    playLazyOnlineQueueAt(nextIndex)
                                } else {
                                    _isPlaying.value = false
                                }
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (playerInstance !== p || p.currentMediaItem?.mediaId != _currentSong.value?.stableKey) return
                        emptyTimelineRecoveryProgress = null
                        val msg = buildString {
                            append(error.errorCodeName)
                            error.message?.let { append(": ").append(it) }
                            error.cause?.message?.let { append(" | cause: ").append(it) }
                        }
                        Log.e(TAG, "PlaybackException: $msg", error)
                        val failure = when (error.errorCode) {
                            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                                if (_currentSong.value?.isLocal == true) "找不到本地音频文件，请确认文件仍在设备上"
                                else "播放地址暂时不可用，请重试或切换歌曲"
                            else -> "播放暂时中断，请重试或切换歌曲"
                        }
                        val notice = playbackFailureNotices.beginRecovery(failure)
                        _isPlaying.value = false
                        if (!refreshExpiredOnlineUrl(p, notice)) {
                            playbackFailureNotices.finishRecovery(notice)
                            endListening(ListeningEndReason.PLAYBACK_ERROR)
                        }
                    }
                })
                interruptionHandler = PlaybackInterruptionHandler(context, p, scope, interruptionSettings,
                    onPendingChanged = { _interruptionResumePending.value = it }) {
                    if (playerInstance === p) {
                        resumePlaybackFromInterruption(p)
                    }
                }
            }
    }

    /** 播放一个队列，从 startIndex 开始；shuffle 非空时先设置随机模式 */
    fun playQueue(
        songs: List<Song>,
        startIndex: Int = 0,
        shuffle: Boolean? = null,
        source: String = "",
        startPositionMs: Long = 0L,
        playlistKey: String? = null,
        orderedHistoryDay: Boolean = false,
        playlistArtworkUrl: String? = null,
        replayDay: LocalDate? = null,
    ) {
        if (songs.isEmpty() || startIndex !in songs.indices) return
        replaceStartupRestoration()
        configureHistoryDayOrder(orderedHistoryDay)
        listeningIntent(ListeningEndReason.REPLACED_INTENT)
        prepareForExplicitPlayback()
        lazyOnlineQueueIndex = null
        onlineShuffleNavigator.clear()
        advanceLazyOnlineQueueRequest()
        playbackFailureNotices.clear()
        if (shuffle != null && !orderedHistoryDay) {
            explicitPlayModeVersion++
            applyPlayMode(
                if (shuffle) PlayMode.SHUFFLE else PlayMode.LIST_LOOP,
                persist = true,
            )
        } else {
            applyPlayMode(_playMode.value, persist = false)
        }
        queueSongs.clear()
        queueSongs.addAll(songs)
        resetListeningQueue()
        _queueSource.value = source
        _queuePlaylistKey.value = playlistKey
        _historyReplayDay.value = replayDay
        queuePlaylistArtworkUrl = playlistArtworkUrl?.takeIf { playlistKey != null && it.isNotBlank() }
        queueRecentAccountOwner = recentAccountOwner(songs[startIndex])
        // Online metadata has no file URI until resolved. Keep the complete logical queue,
        // but only send the selected playable item to Media3 (also handles mixed queues).
        if (songs.any { !it.isLocal }) {
            lazyOnlineQueueIndex = startIndex
            _queue.value = songs
            resetOnlineShuffleNavigation()
            playLazyOnlineQueueAt(startIndex, startPositionMs)
            return
        }
        val items = songs.map { it.toMediaItem() }
        Log.d(TAG, "playQueue: ${items.size} items, start=$startIndex, pos=$startPositionMs, uri=${items.getOrNull(startIndex)?.localConfiguration?.uri}")
        player.setMediaItems(items, startIndex, startPositionMs)
        player.prepare()
        player.play()
        updateCurrentSong()
        _queue.value = songs
        // 本地与在线队列都持久化；在线播放 URL 会剥离，恢复时重新按账号权益解析。
        val orderedDaySnapshot = historyDayOriginalPlayMode != null
        val queueSnapshot = songs.toList()
        val ids = queueSnapshot.map(Song::id)
        val accountOwner = verifiedQueueRecentOwner(queueSnapshot, ids)
        checkpointWriter.enqueue {
            playbackSessionRepository.saveQueue(queueSnapshot, startIndex, source, startPositionMs,
                playlistKey, orderedDaySnapshot, accountOwner, replayEpochDay = replayDay?.toEpochDay())
            playbackSessionRepository.recordSession(
                RecentSession(
                    source = source,
                    songIds = ids,
                    index = startIndex,
                    positionMs = startPositionMs,
                    playedAt = System.currentTimeMillis(),
                    songs = queueSnapshot.map { it.copy(remoteStreamUrl = null) },
                    playlistKey = playlistKey,
                    playlistArtworkUrl = playlistArtworkUrl?.takeIf { playlistKey != null && it.isNotBlank() },
                    accountOwner = accountOwner,
                )
            )
        }
        startPlaybackService()
    }

    /**
     * 把已解析歌曲设为下一首。队列内同一首歌只保留一份：已有条目会移动到当前歌后，
     * 目标若正是当前歌曲则保留当前条目并清除其余副本。
     */
    fun playNext(song: Song) {
        if (deferStartupAction(startsPlayback = false) { playNext(song) }) return
        historyPlaybackIntentEpoch++
        val currentIndex = currentQueueIndex()
        val plan = planPlayNextQueueMutation(
            queueStableKeys = playNextQueueKeys,
            currentIndex = currentIndex,
            targetStableKey = song.stableKey,
        )
        // The planner excludes the current item and orders removals descending; its last
        // index is exactly the first non-current match used by the original UID lookup.
        val targetUid = plan.removalIndexesDescending.lastOrNull()
            ?.let { queueItemUids.getOrNull(it) } ?: nextQueueItemUid()
        val restoredIndex = lazyOnlineQueueIndex

        if (restoredIndex != null) {
            // 取消仍按旧索引运行的相邻预热，修改后再从新的当前位置重新预热。
            advanceLazyOnlineQueueRequest()
            var adjustedCurrentIndex: Int = restoredIndex
            plan.removalIndexesDescending.forEach { index ->
                queueSongs.removeAt(index)
                queueItemUids.removeAt(index)
                if (index < adjustedCurrentIndex) adjustedCurrentIndex--
            }
            val forcedNextIndex = if (!plan.currentIsTarget) {
                val insertIndex = (adjustedCurrentIndex + 1).coerceIn(0, queueSongs.size)
                queueSongs.add(insertIndex, song)
                queueItemUids.add(insertIndex, targetUid)
                insertIndex
            } else {
                null
            }
            val finalCurrentIndex = adjustedCurrentIndex.coerceIn(0, queueSongs.lastIndex)
            lazyOnlineQueueIndex = finalCurrentIndex
            if (_playMode.value == PlayMode.SHUFFLE && forcedNextIndex != null) {
                onlineShuffleNavigator.forceNext(
                    queueSize = queueSongs.size,
                    currentIndex = finalCurrentIndex,
                    targetIndex = forcedNextIndex,
                )
            } else {
                resetOnlineShuffleNavigation()
            }
            _currentSong.value = queueSongs[finalCurrentIndex]
            _queue.value = queueSongs.toList()
            prefetchNavigationRevision.value++
            if (!suppressPlayNextCheckpoint) persistCurrentQueue()
            prefetchOnlineQueueAround(finalCurrentIndex)
            publishMiniPlayPause()
            return
        }

        plan.removalIndexesDescending.forEach { index ->
            queueSongs.removeAt(index)
            queueItemUids.removeAt(index)
            player.removeMediaItem(index)
        }
        if (!plan.currentIsTarget) {
            val insertIndex = (currentQueueIndex() + 1).coerceIn(0, queueSongs.size)
            queueSongs.add(insertIndex, song)
            queueItemUids.add(insertIndex, targetUid)
            player.addMediaItem(insertIndex, song.toMediaItem())
        }
        _queue.value = queueSongs.toList()
        updateCurrentSong()
        if (!suppressPlayNextCheckpoint) persistCurrentQueue()
    }

    /** Insert a selected group in playlist order without starting playback. */
    fun playNextBatch(songs: List<Song>) {
        val targets = songs.distinctBy(Song::stableKey)
        if (targets.isEmpty()) return
        if (deferStartupAction(startsPlayback = false) { playNextBatch(targets) }) return
        val ordered = playNextBatchInsertionOrder(targets, queueSongs.isEmpty())
        val previousSuppression = suppressPlayNextCheckpoint
        var finished = false
        try {
            ordered.forEachIndexed { index, song ->
                // Keep each existing queue/Media3 mutation and shuffle decision in order; one
                // final checkpoint is sufficient for this single synchronous user action.
                suppressPlayNextCheckpoint = previousSuppression || index != ordered.lastIndex
                playNext(song)
            }
            finished = true
        } finally {
            suppressPlayNextCheckpoint = previousSuppression
            // If an exception interrupted the batch, retain the actual partially changed queue.
            if (!finished && !previousSuppression) persistCurrentQueue()
        }
    }

    /** A history URL may publish only while the captured player intent remains current. */
    fun captureHistoryPlaybackGuard(): HistoryPlaybackGuard = HistoryPlaybackGuard(
        historyPlaybackIntentEpoch, lazyOnlineQueueRequest, listeningGeneration,
        hasCurrentQueue = queueSongs.isNotEmpty() && currentQueueIndex() in queueSongs.indices,
        currentStableKey = _currentSong.value?.stableKey,
    )

    fun isHistoryPlaybackGuardCurrent(guard: HistoryPlaybackGuard): Boolean =
        guard.intentEpoch == historyPlaybackIntentEpoch && guard.queueRequest == lazyOnlineQueueRequest &&
            guard.listeningGeneration == listeningGeneration

    /** Reuse the exact queue item; a previously absent song is inserted after the current item. */
    fun playHistorySongIfCurrent(guard: HistoryPlaybackGuard, song: Song): Boolean {
        if (!isHistoryPlaybackGuardCurrent(guard)) return false
        val orderedDay = historyDayOriginalPlayMode != null
        val replayDay = _historyReplayDay.value
        val plan = planHistorySingleReplay(queueSongs, currentQueueIndex(), song)
        val source = _queueSource.value.ifBlank { "历史回听" }
        if (plan.songs.any { !it.isLocal }) {
            playOnlineQueue(plan.songs, plan.startIndex, song, source, playlistKey = _queuePlaylistKey.value,
                orderedHistoryDay = orderedDay, playlistArtworkUrl = queuePlaylistArtworkUrl, replayDay = replayDay)
        } else {
            playQueue(plan.songs, plan.startIndex, source = source, playlistKey = _queuePlaylistKey.value,
                orderedHistoryDay = orderedDay, playlistArtworkUrl = queuePlaylistArtworkUrl, replayDay = replayDay)
        }
        return true
    }

    /** Inserting next keeps native audio and the current position untouched. */
    fun enqueueHistoryNextIfCurrent(guard: HistoryPlaybackGuard, song: Song): Boolean {
        if (!isHistoryPlaybackGuardCurrent(guard)) return false
        if (queueSongs.isEmpty() || currentQueueIndex() !in queueSongs.indices) return false
        playNext(song)
        return true
    }

    /** Caller must obtain the user's explicit day-queue replacement confirmation first. */
    fun playHistoryDayIfCurrent(guard: HistoryPlaybackGuard, songs: List<Song>, date: LocalDate): Boolean {
        if (!isHistoryPlaybackGuardCurrent(guard) || songs.isEmpty() || songs.size > HistoryReplayEngine.MAX_DAY_QUEUE_ITEMS) return false
        val source = historyReplayDayQueueSource(date)
        if (songs.any { !it.isLocal }) playOnlineQueue(songs, 0, songs.first(), source, orderedHistoryDay = true, replayDay = date)
        else playQueue(songs, source = source, orderedHistoryDay = true, replayDay = date)
        return true
    }

    private fun persistCurrentQueue(
        positionOverride: Long? = null,
        writeOnlineQueue: (suspend (PlaybackSessionRepository.Session, () -> RecentSession) -> Unit)? = null,
    ): Deferred<Unit>? {
        if (queueSongs.isEmpty()) return null
        val index = currentQueueIndex().coerceIn(0, queueSongs.lastIndex)
        val position = positionOverride ?: playerInstance?.takeIf { it.mediaItemCount > 0 }?.currentPosition
            ?.coerceAtLeast(0L) ?: _positionMs.value
        val source = _queueSource.value
        val playlistKey = _queuePlaylistKey.value
        val playlistArtworkUrl = queuePlaylistArtworkUrl
        val snapshot = queueSongs.toList()
        val ids = snapshot.map(Song::id)
        val accountOwner = verifiedQueueRecentOwner(snapshot, ids)
        val orderedDaySnapshot = historyDayOriginalPlayMode != null
        val replayEpochDay = _historyReplayDay.value?.toEpochDay()
        return checkpointWriter.enqueue {
            val recent = {
                RecentSession(
                    source = source,
                    songIds = ids,
                    index = index,
                    positionMs = position,
                    playedAt = System.currentTimeMillis(),
                    songs = snapshot.map { it.copy(remoteStreamUrl = null) },
                    playlistKey = playlistKey,
                    playlistArtworkUrl = playlistArtworkUrl,
                    accountOwner = accountOwner,
                )
            }
            if (writeOnlineQueue != null) {
                writeOnlineQueue(PlaybackSessionRepository.Session(ids, index, source, position, snapshot,
                    playlistKey, orderedDaySnapshot, accountOwner, replayEpochDay), recent)
            } else {
                playbackSessionRepository.saveQueue(snapshot, index, source, position, playlistKey, orderedDaySnapshot,
                    accountOwner, replayEpochDay = replayEpochDay)
                playbackSessionRepository.recordSession(recent())
            }
        }
    }

    /** 把当前播放的歌曲从队列移除（随后自动接着播下一首） */
    fun removeCurrentSong() {
        removeAt(currentQueueIndex())
    }

    /** 移除队列中指定位置的歌曲 */
    fun removeAt(index: Int) {
        if (deferStartupAction(startsPlayback = false) { removeAt(index) }) return
        if (index < 0 || index >= queueSongs.size) return
        historyPlaybackIntentEpoch++
        if (index == currentQueueIndex()) listeningIntent(
            if (queueSongs.size == 1) ListeningEndReason.STOP else ListeningEndReason.REPLACED_INTENT,
        )
        val restoredIndex = lazyOnlineQueueIndex
        if (restoredIndex != null) {
            val wasPlaying = player.playWhenReady
            queueSongs.removeAt(index)
            queueItemUids.removeAt(index)
            if (queueSongs.isEmpty()) {
                lazyOnlineQueueIndex = null
                firstOnlineQueuePrefetchUid = null
                onlineShuffleNavigator.clear()
                player.clearMediaItems()
                _currentSong.value = null
            } else {
                val nextIndex = when {
                    index < restoredIndex -> restoredIndex - 1
                    index == restoredIndex -> index.coerceAtMost(queueSongs.lastIndex)
                    else -> restoredIndex
                }
                lazyOnlineQueueIndex = nextIndex
                resetOnlineShuffleNavigation()
                if (index == restoredIndex) playLazyOnlineQueueAt(nextIndex, autoplay = wasPlaying)
                else _currentSong.value = queueSongs[nextIndex]
            }
            _queue.value = queueSongs.toList()
            persistCurrentQueue()
            return
        }
        queueSongs.removeAt(index)
        queueItemUids.removeAt(index)
        player.removeMediaItem(index)
        _queue.value = queueSongs.toList()
        updateCurrentSong()
    }

    /** 把队列中 fromIndex 的歌曲移动到 toIndex（拖动排序用） */
    fun moveItem(fromIndex: Int, toIndex: Int) {
        if (deferStartupAction(startsPlayback = false) { moveItem(fromIndex, toIndex) }) return
        historyPlaybackIntentEpoch++
        if (fromIndex !in queueSongs.indices || toIndex !in queueSongs.indices || fromIndex == toIndex) return
        val restoredIndex = lazyOnlineQueueIndex
        if (restoredIndex == null) player.moveMediaItem(fromIndex, toIndex)
        val song = queueSongs.removeAt(fromIndex)
        val uid = queueItemUids.removeAt(fromIndex)
        queueSongs.add(toIndex, song)
        queueItemUids.add(toIndex, uid)
        if (restoredIndex != null) {
            lazyOnlineQueueIndex = when {
                restoredIndex == fromIndex -> toIndex
                fromIndex < restoredIndex && toIndex >= restoredIndex -> restoredIndex - 1
                fromIndex > restoredIndex && toIndex <= restoredIndex -> restoredIndex + 1
                else -> restoredIndex
            }
            resetOnlineShuffleNavigation()
        }
        _queue.value = queueSongs.toList()
        updateCurrentSong()
    }

    /** 跳转到队列中的指定位置并播放 */
    fun playAt(index: Int) {
        if (deferStartupAction { playAt(index) }) return
        if (index !in queueSongs.indices) return
        listeningIntent(if (index == currentQueueIndex()) ListeningEndReason.EXPLICIT_REPLAY else ListeningEndReason.REPLACED_INTENT)
        prepareForExplicitPlayback()
        playbackFailureNotices.clear()
        val lazyIndex = lazyOnlineQueueIndex
        if (lazyIndex != null) {
            if (_playMode.value == PlayMode.SHUFFLE) {
                onlineShuffleNavigator.select(queueSongs.size, lazyIndex, index)
            }
            playLazyOnlineQueueAt(index)
            return
        }
        player.seekTo(index, 0L)
        player.play()
        updateCurrentSong()
        _positionMs.value = 0L
        startPlaybackService()
    }

    /** Refresh restored metadata without changing a stream or recording a new recent play. */
    suspend fun refreshCurrentPlaybackAvailability() = qualitySwitchMutex.withLock {
        val index = currentQueueIndex()
        val snapshot = queueSongs.getOrNull(index) ?: return@withLock
        if (snapshot.source != MusicSource.NETEASE) return@withLock
        val observed = remoteMusicRepository.refreshPlaybackAvailability(snapshot)
        val latest = queueSongs.getOrNull(index) ?: return@withLock
        if (currentQueueIndex() != index || latest.stableKey != snapshot.stableKey ||
            _currentSong.value?.stableKey != snapshot.stableKey) return@withLock
        val annotated = latest.withNeteaseAvailabilityFrom(observed)
        if (annotated != latest) {
            queueSongs[index] = annotated
            _queue.value = queueSongs.toList()
            _currentSong.value = annotated
            val queueSnapshot = queueSongs.toList()
            checkpointWriter.enqueue { playbackSessionRepository.saveQueueMetadata(queueSnapshot) }
        }
    }

    /** Exact quality switch preserves queue, progress and paused/playing state. */
    suspend fun changePlaybackQuality(
        source: MusicSource,
        requested: PlaybackQuality,
    ): String? = qualitySwitchMutex.withLock {
        if (!source.supportsPlaybackQuality()) return@withLock "当前音源暂不支持切换音质"

        val normalized = normalizePlaybackQuality(source, requested)
        val currentIndex = currentQueueIndex()
        val current = queueSongs.getOrNull(currentIndex) ?: _currentSong.value
        val switchingCurrent = current?.source == source && currentIndex in queueSongs.indices

        // 没有正在播放该平台歌曲时，只更新下一次播放使用的默认档位。先持久化，成功后
        // 才清理旧 URL；持久化失败时队列和内存偏好都保持原状。
        if (!switchingCurrent) {
            try {
                settingsRepository.setPlaybackQuality(source, normalized)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                return@withLock "${source.displayName}音质设置保存失败，请稍后重试"
            }
            _playbackQualityPreferences.value = _playbackQualityPreferences.value + (source to normalized)
            advanceLazyOnlineQueueRequest()
            onlineRefreshAttemptKey = null
            queueSongs.indices.forEach { index ->
                if (queueSongs[index].source == source) {
                    queueSongs[index] = queueSongs[index].withoutResolvedPlaybackQuality()
                }
            }
            _queue.value = queueSongs.toList()
            persistCurrentQueue()
            publishMiniPlayPause()
            return@withLock null
        }
        val currentSongToSwitch = requireNotNull(current)
        val previousPreferences = _playbackQualityPreferences.value
        val previousQuality = previousPreferences[source] ?: defaultPlaybackQuality(source)

        // Cancel stale prefetch work, but do not mutate any queue entry until an exact URL is
        // resolved and the preference has been persisted successfully.
        val qualityRequest = advanceLazyOnlineQueueRequest()
        publishMiniPlayPause()
        val originalStableKey = currentSongToSwitch.stableKey
        fun targetIsStillCurrent(): Boolean =
            qualityRequest == lazyOnlineQueueRequest &&
                currentQueueIndex() == currentIndex &&
                queueSongs.getOrNull(currentIndex)?.stableKey == originalStableKey &&
                _currentSong.value?.stableKey == originalStableKey

        suspend fun restorePreviousPreference() {
            try {
                settingsRepository.setPlaybackQuality(source, previousQuality)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                Log.e(TAG, "Failed to roll back playback quality preference", error)
            }
            _playbackQualityPreferences.value = previousPreferences
        }

        _qualitySwitching.value = true
        try {
            val resolution = remoteMusicRepository.resolvePlayback(
                currentSongToSwitch.withoutResolvedPlaybackQuality(),
                normalized,
            )
            val playable = resolution.song ?: run {
                resolution.observedSong?.takeIf { targetIsStillCurrent() }?.let { observed ->
                    val annotated = if (source == MusicSource.NETEASE) {
                        currentSongToSwitch.withNeteaseAvailabilityFrom(observed)
                    } else currentSongToSwitch.mergePlaybackQualityAvailability(
                        available = observed.availablePlaybackQualities.orEmpty(),
                        unavailable = observed.unavailablePlaybackQualities.orEmpty(),
                    )
                    queueSongs[currentIndex] = annotated
                    _queue.value = queueSongs.toList()
                    _currentSong.value = annotated
                    persistCurrentQueue()
                }
                return@withLock resolution.message
                    ?: "${source.displayName}暂时无法提供所选音质"
            }
            val resolved = playable.resolvedPlaybackQuality
            if (resolved != normalized || playable.isTrial) {
                return@withLock "${source.displayName}未返回所选" +
                    playbackQualityLongLabel(source, normalized) + "，未更改音质"
            }
            if (!targetIsStillCurrent()) {
                return@withLock "歌曲已切换，本次未更改音质"
            }

            try {
                settingsRepository.setPlaybackQuality(source, normalized)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                return@withLock "${source.displayName}音质设置保存失败，请稍后重试"
            }
            // DataStore is a suspension point. If the user changed tracks while it was writing,
            // roll the preference back and leave the new current item untouched.
            if (!targetIsStillCurrent()) {
                restorePreviousPreference()
                return@withLock "歌曲已切换，本次未更改音质"
            }

            val shownPosition = _positionMs.value
            val activePlayer = player
            val resumeAt = if (activePlayer.currentMediaItem?.mediaId == originalStableKey &&
                activePlayer.playbackState != Player.STATE_IDLE) {
                activePlayer.currentPosition
            } else shownPosition
            val resumePosition = resumeAt.coerceAtLeast(0L)
            val shouldResume = activePlayer.playWhenReady
            val mediaIndex = if (lazyOnlineQueueIndex != null) 0 else currentIndex
            val listeningBefore = captureListeningState()
            val listeningTime = listeningClock.now()
            listeningSemanticPending = true
            try {
                mutateQualityMediaItem {
                    if (activePlayer.mediaItemCount == 0) {
                        if (lazyOnlineQueueIndex != null) {
                            activePlayer.setMediaItem(playable.toMediaItem(), resumePosition)
                        } else {
                            activePlayer.setMediaItems(queueSongs.mapIndexed { index, song ->
                                (if (index == currentIndex) playable else song).toMediaItem()
                            }, mediaIndex, resumePosition)
                        }
                    } else {
                        activePlayer.replaceMediaItem(mediaIndex, playable.toMediaItem())
                        activePlayer.seekTo(mediaIndex, resumePosition)
                    }
                    _positionMs.value = resumePosition
                    activePlayer.repeatMode = when {
                        _playMode.value == PlayMode.REPEAT_ONE -> Player.REPEAT_MODE_ONE
                        lazyOnlineQueueIndex != null -> Player.REPEAT_MODE_OFF
                        else -> Player.REPEAT_MODE_ALL
                    }
                    activePlayer.prepare()
                    if (shouldResume && !suppressPendingAutoplay) {
                        activePlayer.play()
                        startPlaybackService()
                    } else {
                        activePlayer.pause()
                    }
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                // The queue has not been committed yet. Best-effort restore the original MediaItem
                // as well as its exact position/play state, then restore the old preference.
                runCatching {
                    mutateQualityMediaItem {
                        activePlayer.replaceMediaItem(mediaIndex, currentSongToSwitch.toMediaItem())
                        activePlayer.seekTo(mediaIndex, resumePosition)
                        activePlayer.prepare()
                        if (shouldResume && !suppressPendingAutoplay) activePlayer.play() else activePlayer.pause()
                        _positionMs.value = resumePosition
                    }
                }.onFailure { restoreError ->
                    Log.e(TAG, "Failed to restore MediaItem after quality switch error", restoreError)
                }
                restorePreviousPreference()
                return@withLock "音质切换失败，已保留原播放状态"
            }

            // Commit observable state only after every fallible step above has succeeded.
            queueSongs.indices.forEach { index ->
                if (queueSongs[index].source == source && index != currentIndex) {
                    queueSongs[index] = queueSongs[index].withoutResolvedPlaybackQuality()
                }
            }
            queueSongs[currentIndex] = playable
            _queue.value = queueSongs.toList()
            _currentSong.value = playable
            resourceListeningBoundary(listeningBefore, listeningTime)
            _durationMs.value = playable.durationMs.coerceAtLeast(0L)
            _playbackQualityPreferences.value = previousPreferences + (source to normalized)
            onlineRefreshAttemptKey = null
            persistCurrentQueue()
            if (lazyOnlineQueueIndex != null) prefetchOnlineQueueAround(currentIndex)
            null
        } finally {
            _qualitySwitching.value = false
        }
    }

    private inline fun <T> mutateQualityMediaItem(block: () -> T): T {
        qualityMediaItemMutationDepth++
        return try { block() } finally { qualityMediaItemMutationDepth-- }
    }

    /** 播放模式轮换：列表循环 → 随机播放 → 单曲循环 */
    fun cyclePlayMode() {
        historyPlaybackIntentEpoch++
        explicitPlayModeVersion++
        historyDayOriginalPlayMode = null
        applyPlayMode(nextPlayMode(_playMode.value), persist = true)
        persistCurrentQueue()
    }

    private fun configureHistoryDayOrder(enabled: Boolean) {
        if (enabled) {
            if (historyDayOriginalPlayMode == null) historyDayOriginalPlayMode = _playMode.value
            applyPlayMode(PlayMode.LIST_LOOP, persist = false)
        } else restoreHistoryDayPlayMode()
    }

    private fun restoreHistoryDayPlayMode() {
        val original = historyDayOriginalPlayMode ?: return
        historyDayOriginalPlayMode = null
        applyPlayMode(original, persist = false)
    }

    private fun applyPlayMode(mode: PlayMode, persist: Boolean) {
        _playMode.value = mode
        when (mode) {
            PlayMode.LIST_LOOP -> {
                player.shuffleModeEnabled = false
                player.repeatMode = if (lazyOnlineQueueIndex == null) {
                    Player.REPEAT_MODE_ALL
                } else {
                    Player.REPEAT_MODE_OFF
                }
            }
            PlayMode.SHUFFLE -> {
                player.shuffleModeEnabled = true
                player.repeatMode = if (lazyOnlineQueueIndex == null) {
                    Player.REPEAT_MODE_ALL
                } else {
                    Player.REPEAT_MODE_OFF
                }
            }
            PlayMode.REPEAT_ONE -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ONE
            }
        }
        _shuffleEnabled.value = player.shuffleModeEnabled
        _repeatMode.value = player.repeatMode
        resetOnlineShuffleNavigation()
        if (persist) {
            scope.launch { settingsRepository.setPlayModeName(mode.name) }
        }
    }

    fun togglePlay() {
        if (deferStartupAction(action = ::togglePlay)) return
        playbackFailureNotices.clear()
        val activePlayer = player
        if (activePlayer.isPlaying || _isPlaying.value || emptyTimelineResumeJob?.isActive == true) {
            pausePlayback()
        } else {
            resumePlayback()
        }
    }

    internal fun toggleMiniPlayback() {
        if (deferStartupAction(action = ::toggleMiniPlayback)) return
        if (miniPlayPauseShowsPause.value) pausePlayback() else resumePlayback()
    }

    /** Explicit pauses must cancel recovery even when focus has already paused ExoPlayer. */
    fun pausePlayback() {
        playbackFailureNotices.dismiss()
        startupActions.cancelPendingPlayback()
        interruptionHandler?.cancelResume()
        suppressPendingAutoplay = true
        _onlineTransitionPending.value = false
        // Cancel pending autoplay and URL recovery while the existing same-queue cache can finish.
        advanceLazyOnlineQueueRequest(invalidateNeighborAudio = false)
        emptyTimelineResumeJob?.cancel()
        emptyTimelineResumeJob = null
        playerInstance?.let {
            it.pause()
            if (it.mediaItemCount > 0) _positionMs.value = it.currentPosition.coerceAtLeast(0L)
        }
        _isPlaying.value = false
        publishMiniPlayPause()
    }

    fun stopPlayback() {
        endListening(ListeningEndReason.STOP)
        neighborAudioRevision.value++
        pausePlayback()
        playerInstance?.stop()
    }

    fun resumePlayback() {
        if (deferStartupAction(action = ::resumePlayback)) return
        playbackFailureNotices.clear()
        // Explicit user Play always unlocks expired-URL recovery even if an earlier automatic attempt ran.
        onlineRefreshAttemptKey = null
        val activePlayer = player
        prepareForExplicitPlayback()
        if (activePlayer.mediaItemCount == 0) {
            if (listeningEnded) listeningIntent(ListeningEndReason.EXPLICIT_REPLAY)
            resumeEmptyTimeline(activePlayer)
            return
        }
        // If the previous playback ended in error (e.g. online stream URL expired while paused in
        // background), re-resolve a fresh URL at the saved position instead of retrying a dead URL.
        val currentSongSnapshot = _currentSong.value
        if (activePlayer.playerError != null && currentSongSnapshot != null && !currentSongSnapshot.isLocal) {
            val savedPosition = activePlayer.currentPosition.coerceAtLeast(_positionMs.value).coerceAtLeast(0L)
            val notice = playbackFailureNotices.beginRecovery("正在重新获取播放地址...")
            remoteMusicRepository.invalidatePlaybackCache(currentSongSnapshot)
            if (refreshExpiredOnlineUrl(activePlayer, notice, forceResume = true, overridePositionMs = savedPosition)) {
                return
            }
            playbackFailureNotices.finishRecovery(notice)
        }
        if (activePlayer.playbackState == Player.STATE_IDLE) activePlayer.prepare()
        if (activePlayer.playbackState == Player.STATE_ENDED || listeningEnded) listeningIntent(ListeningEndReason.EXPLICIT_REPLAY)
        if (activePlayer.playbackState == Player.STATE_ENDED) activePlayer.seekTo(0, 0L)
        // Media3's ExoPlayer.play() is a no-op when playWhenReady is already true (e.g. stuck under
        // TRANSIENT_AUDIO_FOCUS_LOSS from another app). Toggle false -> true to re-request audio focus.
        if (activePlayer.playWhenReady &&
            activePlayer.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        ) {
            activePlayer.pause()
        }
        activePlayer.play()
        startPlaybackService()
    }

    /** Hardened interruption recovery: handles transient focus re-request and stale idle/expired streams. */
    private fun resumePlaybackFromInterruption(p: ExoPlayer) {
        if (p.currentMediaItem == null) return
        suppressPendingAutoplay = false
        onlineRefreshAttemptKey = null
        if (p.playerError != null) {
            val song = _currentSong.value
            if (song != null && !song.isLocal) {
                val savedPos = p.currentPosition.coerceAtLeast(_positionMs.value).coerceAtLeast(0L)
                val notice = playbackFailureNotices.beginRecovery("正在恢复播放...")
                remoteMusicRepository.invalidatePlaybackCache(song)
                if (refreshExpiredOnlineUrl(p, notice, forceResume = true, overridePositionMs = savedPos)) {
                    return
                }
                playbackFailureNotices.finishRecovery(notice)
            }
        }
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playWhenReady &&
            p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        ) {
            p.pause()
        }
        p.play()
        startPlaybackService()
    }

    /** Finish only this player's explicit rebuild; READY always supplies the actual stream duration. */
    private fun publishRecoveryReadyProgress(activePlayer: ExoPlayer): Boolean {
        if (playerInstance !== activePlayer || activePlayer.mediaItemCount == 0 ||
            activePlayer.playbackState != Player.STATE_READY) return false
        val owner = emptyTimelineRecoveryProgress ?: return false
        val progress = owner.ready(
            activePlayer, lazyOnlineQueueRequest, _currentSong.value?.stableKey,
            activePlayer.currentMediaItem?.mediaId, activePlayer.currentPosition, activePlayer.duration,
        ) ?: return false
        _durationMs.value = progress.durationMs
        _positionMs.value = progress.positionMs
        if (progress.complete && emptyTimelineRecoveryProgress === owner) emptyTimelineRecoveryProgress = null
        return true
    }

    /** The controller can outlive its service. Rebuild media, not just the empty player object. */
    private fun resumeEmptyTimeline(activePlayer: ExoPlayer) {
        val recovery = planPlaybackTimelineRecovery(queueSongs, _currentSong.value?.stableKey, _positionMs.value)
        if (recovery == null) {
            playbackFailureNotices.report("没有可恢复的歌曲，请重新选择歌曲")
            return
        }
        val knownDurationMs = playbackRecoveryKnownDuration(
            recovery.song.stableKey, releasedPlayerDuration, recovery.song.durationMs,
        )
        val request = advanceLazyOnlineQueueRequest()
        val targetKey = recovery.song.stableKey
        val progressOwner = PlaybackRecoveryProgress(
            targetKey, activePlayer, request, recovery.positionMs, knownDurationMs,
        )
        fun stillCurrent(): Boolean = emptyTimelineRecoveryProgress === progressOwner && canApplyPlaybackTimelineRecovery(
            request, lazyOnlineQueueRequest, targetKey, _currentSong.value?.stableKey,
            queueSongs.any { it.stableKey == targetKey }, playerInstance === activePlayer,
            activePlayer.mediaItemCount == 0,
        )
        emptyTimelineRecoveryProgress = progressOwner
        _isPlaying.value = true // Let a second tap cancel an in-flight URL resolution.
        emptyTimelineResumeJob = scope.launch(start = CoroutineStart.LAZY) {
            publishMiniPlayPause(activePlayer)
            try {
                val playable = if (recovery.song.isLocal) recovery.song else {
                    // Paused services may be reclaimed long after a signed stream URL expires.
                    remoteMusicRepository.invalidatePlaybackCache(recovery.song)
                    val resolution = remoteMusicRepository.resolvePlayback(recovery.song.copy(remoteStreamUrl = null))
                    if (!stillCurrent()) return@launch
                    resolution.song ?: run {
                        playbackResolutionFailureNotice(
                            resolution.message, resolution.externalStarted,
                            "播放地址获取失败，请点击播放重试",
                        )?.let(playbackFailureNotices::report)
                        return@launch
                    }
                }
                if (!stillCurrent()) return@launch
                val index = queueSongs.indexOfFirst { it.stableKey == targetKey }
                queueSongs[index] = playable
                _queue.value = queueSongs.toList()
                _currentSong.value = playable
                lazyOnlineQueueIndex = if (recovery.lazyQueue) index else null
                val listeningBefore = captureListeningState()
                val listeningTime = listeningClock.now()
                listeningSemanticPending = true
                if (recovery.lazyQueue) {
                    activePlayer.setMediaItem(playable.toMediaItem(), progressOwner.positionMs)
                } else {
                    activePlayer.setMediaItems(queueSongs.map { it.toMediaItem() }, index, progressOwner.positionMs)
                }
                applyPlayMode(_playMode.value, persist = false)
                activePlayer.prepare()
                resourceListeningBoundary(listeningBefore, listeningTime)
                if (!suppressPendingAutoplay) {
                    activePlayer.play()
                    startPlaybackService()
                }
                prefetchOnlineQueueAround(index)
            } catch (cancelled: CancellationException) {
                if (emptyTimelineRecoveryProgress === progressOwner) emptyTimelineRecoveryProgress = null
                throw cancelled
            } catch (error: Exception) {
                if (emptyTimelineRecoveryProgress === progressOwner) emptyTimelineRecoveryProgress = null
                if (request == lazyOnlineQueueRequest && playerInstance === activePlayer) {
                    playbackFailureNotices.report("恢复播放失败，请点击播放重试")
                }
            } finally {
                if (emptyTimelineRecoveryProgress === progressOwner && activePlayer.mediaItemCount == 0) {
                    emptyTimelineRecoveryProgress = null
                }
                if (request == lazyOnlineQueueRequest && playerInstance === activePlayer) {
                    _isPlaying.value = activePlayer.playWhenReady && activePlayer.mediaItemCount > 0
                    emptyTimelineResumeJob = null
                    publishMiniPlayPause(activePlayer)
                }
            }
        }
        emptyTimelineResumeJob?.start()
    }

    /**
     * 设置定时停止播放；传入 null 取消。定时器属于全局播放器，离开播放页后仍然有效。
     * [finishCurrentTrack] 为 true 时，到点后等待当前曲完整结束再截断自动续播。
     */
    fun setSleepTimer(minutes: Int?, finishCurrentTrack: Boolean = false) {
        val generation = ++sleepTimerGeneration
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        playerInstance?.setPauseAtEndOfMediaItems(false)
        if (minutes == null || minutes <= 0) {
            _sleepTimerState.value = _sleepTimerState.value.asInactive()
            return
        }
        val durationMs = minutes * 60_000L
        _sleepTimerState.value = SleepTimerState(
            endEpochMs = System.currentTimeMillis() + durationMs,
            durationMinutes = minutes,
            finishCurrentTrack = finishCurrentTrack,
        )
        sleepTimerJob = scope.launch {
            delay(durationMs)
            if (generation != sleepTimerGeneration) return@launch
            sleepTimerJob = null
            val activePlayer = playerInstance
            if (
                _sleepTimerState.value.finishCurrentTrack &&
                activePlayer?.playWhenReady == true &&
                activePlayer.mediaItemCount > 0
            ) {
                _sleepTimerState.value = _sleepTimerState.value.copy(
                    endEpochMs = null,
                    waitingForTrackEnd = true,
                )
                activePlayer.setPauseAtEndOfMediaItems(true)
                if (activePlayer.playbackState == Player.STATE_ENDED) {
                    completeSleepTimerStop(activePlayer)
                }
            } else {
                completeSleepTimerStop(activePlayer)
            }
        }
    }

    /** 修改“播完本曲再停止”；若计时已到，关闭该选项会立即停止。 */
    fun setSleepTimerFinishCurrentTrack(enabled: Boolean) {
        val current = _sleepTimerState.value
        if (current.waitingForTrackEnd && !enabled) {
            completeSleepTimerStop(playerInstance)
            return
        }
        _sleepTimerState.value = current.copy(finishCurrentTrack = enabled)
    }

    fun next() {
        if (deferStartupAction(action = ::next)) return
        listeningIntent(ListeningEndReason.NEXT)
        prepareForExplicitPlayback()
        val restoredIndex = lazyOnlineQueueIndex
        if (restoredIndex != null && queueSongs.isNotEmpty()) {
            playLazyOnlineQueueAt(nextLazyQueueIndex(restoredIndex))
            return
        }
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        } else {
            player.seekTo(0, 0L)
        }
        player.play()
    }

    fun previous() {
        if (deferStartupAction(action = ::previous)) return
        listeningIntent(ListeningEndReason.PREVIOUS)
        prepareForExplicitPlayback()
        val restoredIndex = lazyOnlineQueueIndex
        if (restoredIndex != null && queueSongs.isNotEmpty()) {
            playLazyOnlineQueueAt(previousLazyQueueIndex(restoredIndex))
            return
        }
        // “上一首”始终切歌；首项按列表循环回到末项，单曲队列才回到开头。
        if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        } else if (player.mediaItemCount > 1) {
            player.seekTo(player.mediaItemCount - 1, 0L)
        } else {
            player.seekTo(0, 0L)
        }
        player.play()
    }

    @androidx.annotation.MainThread
    internal fun currentLyricPlaybackPositionMs(songKey: String): Long? {
        if (_currentSong.value?.stableKey != songKey) return null
        val active = playerInstance
        if (active != null && active.currentMediaItem?.mediaId == songKey && !_onlineTransitionPending.value) {
            return active.currentPosition.coerceAtLeast(0L)
        }
        return _positionMs.value
    }

    fun seekTo(ms: Long) {
        if (deferStartupAction(startsPlayback = false) { seekTo(ms) }) return
        historyPlaybackIntentEpoch++
        val before = captureListeningState()
        val time = listeningClock.now()
        listeningSemanticPending = true
        val activePlayer = playerInstance?.takeIf { it.mediaItemCount > 0 }
        val duration = activePlayer?.duration?.takeIf { it > 0L } ?: _durationMs.value
        val target = ms.coerceIn(0L, duration.coerceAtLeast(0L))
        val pendingPlayer = playerInstance?.takeIf { it.mediaItemCount == 0 }
        val pendingSeek = pendingPlayer != null && emptyTimelineResumeJob?.isActive == true &&
            emptyTimelineRecoveryProgress?.seekPending(
                pendingPlayer, lazyOnlineQueueRequest, _currentSong.value?.stableKey, target,
            ) == true
        if (!pendingSeek) emptyTimelineRecoveryProgress = null
        activePlayer?.seekTo(target)
        _positionMs.value = target
        submitListening(captureListeningState(), time, ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.SEEK, before))
        if (activePlayer != null && !_onlineTransitionPending.value) {
            flushPendingStats(_currentSong.value?.stableKey, activePlayer)
        }
    }

    fun seekBy(deltaMs: Long) {
        if (deferStartupAction(startsPlayback = false) { seekBy(deltaMs) }) return
        val position = playerInstance?.takeIf { it.mediaItemCount > 0 }?.currentPosition ?: _positionMs.value
        seekTo(position + deltaMs)
    }

    private fun updateCurrentSong() {
        val index = currentQueueIndex()
        _currentSong.value = if (index >= 0) queueSongs.getOrNull(index) else null
    }

    private fun currentQueueIndex(): Int = lazyOnlineQueueIndex
        ?: playerInstance?.takeIf { it.mediaItemCount > 0 }?.currentMediaItemIndex
        ?: queueSongs.indexOfFirst { it.stableKey == _currentSong.value?.stableKey }

    internal suspend fun prefetchNeighborAudio(song: Song): Boolean = withContext(Dispatchers.Main.immediate) {
        if (!song.canPrefetchNeighborAudio()) return@withContext false
        val neighbors = readPlaybackPrefetchNeighbors()
        if (!neighbors.ready || song !in neighbors.previous && song !in neighbors.next) return@withContext false
        val originPlayer = playerInstance ?: return@withContext false
        val origin = currentQueueIndex()
        val audioScope = neighbors.audioScope ?: return@withContext false
        val targetIdentity = song.neighborAudioIdentity()
        val targetUids = queueSongs.indices.asSequence().filter { it != origin && queueSongs[it] == song }
            .mapNotNull(queueItemUids::getOrNull).toSet()
        if (targetUids.isEmpty()) return@withContext false

        fun samePlaybackScope(): Boolean = playerInstance === originPlayer &&
            neighborAudioRevision.value == audioScope.revision &&
            mutableRecentAccountRevision.value == audioScope.accountRevision &&
            queueItemUids.getOrNull(currentQueueIndex()) == audioScope.currentItemUid

        fun stillANeighbor(): Boolean {
            if (!samePlaybackScope()) return false
            val current = readPlaybackPrefetchNeighbors()
            return current.ready && (current.previous + current.next).any { it.neighborAudioIdentity() == targetIdentity }
        }

        // Let the active remote track build a small buffer before spending bandwidth on another song.
        val start = SystemClock.elapsedRealtime()
        while (stillANeighbor() && !neighborAudioHasBufferHeadroom()) {
            if (SystemClock.elapsedRealtime() - start >= 5_000L) return@withContext false
            delay(250L)
        }
        if (!stillANeighbor()) return@withContext false
        val authority = readNeighborAudioAuthority(song) ?: return@withContext false
        if (targetUids.any { uid ->
                neighborAudioResolutions[uid]?.let { it.isUsableFor(song) && it.authority == authority } == true
            }) return@withContext true

        // Queue streaming URLs carry no credential provenance. Resolve the exact same source under
        // today's account before we store its bytes; the resulting scoped URL is reused on arrival.
        val playable = try {
            remoteMusicRepository.resolvePlayback(song).song
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }?.takeIf { it.stableKey == song.stableKey } ?: return@withContext false
        val cacheKey = neighborAudioKey(playable, authority) ?: return@withContext false
        val uri = playable.contentUri
        val headers = playable.remoteHeaders.takeIf { playable.source == MusicSource.PLUGIN }.orEmpty()
        val download: suspend () -> Boolean = { cacheNeighborAudio(context, httpClients, uri, headers, cacheKey) }
        val cached = neighborAudioTransfer.withLock {
            if (readNeighborAudioAuthority(playable) != authority || !stillANeighbor() || !neighborAudioHasBufferHeadroom()) {
                return@withLock false
            }
            var result = cacheNeighborAudioAttempt(download)
            // Keep this queue slot while the current track refills. The next attempt uses
            // the same scoped resource after the cancelled writer has finished cleaning up.
            while (result == null && awaitNeighborAudioHeadroom(::samePlaybackScope)) {
                if (readNeighborAudioAuthority(playable) != authority || !stillANeighbor()) return@withLock false
                if (neighborAudioHasBufferHeadroom()) result = cacheNeighborAudioAttempt(download)
            }
            result == true
        }
        if (!cached) return@withContext false
        if (readNeighborAudioAuthority(playable) != authority || !stillANeighbor()) return@withContext false

        val result = NeighborAudioResolution(
            targetIdentity = targetIdentity,
            song = if (playable.source == MusicSource.PLUGIN) song else playable,
            authority = authority,
            cacheKey = cacheKey,
            completedAtMs = SystemClock.elapsedRealtime(),
        )
        val liveOrigin = currentQueueIndex()
        queueSongs.indices.forEach { index ->
            val uid = queueItemUids[index]
            if (index != liveOrigin && uid in targetUids && queueSongs[index].neighborAudioIdentity() == targetIdentity) {
                neighborAudioResolutions.remove(uid)
                neighborAudioResolutions[uid] = result
            }
        }
        while (neighborAudioResolutions.size > NEIGHBOR_AUDIO_MAX_RESOLUTIONS) {
            neighborAudioResolutions.remove(neighborAudioResolutions.keys.first())
        }
        true
    }

    /** A null result means the existing playback clock yielded this attempt to the current song. */
    private suspend fun cacheNeighborAudioAttempt(download: suspend () -> Boolean): Boolean? = coroutineScope {
        val transfer = async(start = CoroutineStart.LAZY) { download() }
        var yielded = false
        neighborAudioBufferCheck = {
            if (transfer.isActive && playerInstance?.isPlaying == true &&
                !neighborAudioHasBufferHeadroom(NEIGHBOR_AUDIO_YIELD_BUFFER_MS)) {
                yielded = true
                transfer.cancel()
            }
        }
        try {
            transfer.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!yielded) throw cancelled
            transfer.join()
            null
        } finally {
            neighborAudioBufferCheck = null
        }
    }

    private suspend fun awaitNeighborAudioHeadroom(samePlaybackScope: () -> Boolean): Boolean {
        val ready = CompletableDeferred<Boolean>()
        val checkHeadroom: () -> Unit = {
            if (playerInstance == null || !samePlaybackScope()) {
                ready.complete(false)
            } else if (neighborAudioHasBufferHeadroom()) {
                ready.complete(true)
            }
        }
        neighborAudioBufferCheck = checkHeadroom
        return try {
            checkHeadroom()
            ready.await()
        } finally {
            neighborAudioBufferCheck = null
        }
    }

    private fun neighborAudioHasBufferHeadroom(minimum: Long = NEIGHBOR_AUDIO_START_BUFFER_MS): Boolean {
        val active = playerInstance ?: return false
        return !active.playWhenReady || _currentSong.value?.isLocal == true ||
            active.totalBufferedDuration >= minimum ||
            active.duration > 0L && active.bufferedPosition >= active.duration - 1_000L
    }

    private fun NeighborAudioResolution.isUsableFor(song: Song): Boolean =
        targetIdentity == song.neighborAudioIdentity() &&
            SystemClock.elapsedRealtime() - completedAtMs < NEIGHBOR_AUDIO_MAX_AGE_MS

    private suspend fun liveNeighborAudioResolution(index: Int, target: Song): NeighborAudioResolution? {
        val uid = queueItemUids.getOrNull(index) ?: return null
        val candidate = neighborAudioResolutions[uid]?.takeIf { it.isUsableFor(target) } ?: return null
        if (readNeighborAudioAuthority(target) != candidate.authority) return null
        return candidate.takeIf { queueItemUids.getOrNull(index) == uid && it.isUsableFor(target) }
    }

    /** Only the digest crosses the player/cache boundary. Never log the authority inputs. */
    private suspend fun readNeighborAudioAuthority(song: Song): String? {
        if (!song.canPrefetchNeighborAudio()) return null
        return try {
            val account = when (song.source) {
                MusicSource.NETEASE -> {
                    val session = neteaseAccounts.session.first()
                    accountFingerprint(session?.profile?.userId?.toString().orEmpty(), session?.cookie.orEmpty(),
                        session?.profile?.vipType?.toString().orEmpty(), session?.profile?.svipActive.toString())
                }
                MusicSource.QQ, MusicSource.KUGOU, MusicSource.QISHUI -> {
                    val session = platformAccounts.session(song.source).first()
                    accountFingerprint(session?.userId.orEmpty(), platformAccounts.cookieOrNull(song.source).orEmpty(),
                        session?.vipType?.toString().orEmpty(), session?.loggedIn.toString())
                }
                MusicSource.PLUGIN -> {
                    val id = song.pluginId ?: return null
                    val plugin = musicPlugins.store.plugins.value.firstOrNull { it.manifest.id == id && it.enabled }
                        ?: return null
                    val scope = musicPlugins.liveMetadataCacheScope(id) ?: return null
                    accountFingerprint(scope, plugin.contentHash, musicPlugins.store.setting(id, "songPlaybackQuality"))
                }
                else -> return null
            }
            val quality = if (song.source.supportsPlaybackQuality()) {
                settingsRepository.playbackQuality(song.source).first().name
            } else "default"
            accountFingerprint(song.sourceIdentity, account, quality)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun readPlaybackPrefetchNeighbors(): PlaybackPrefetchNeighbors {
        val active = playerInstance
        val onlineIndex = lazyOnlineQueueIndex
        val index = onlineIndex ?: active?.currentMediaItemIndex ?: return PlaybackPrefetchNeighbors()
        val current = queueSongs.getOrNull(index) ?: return PlaybackPrefetchNeighbors()
        val count = MAX_NEIGHBOR_PREFETCH_COUNT
        val indexes = if (onlineIndex != null) {
            if (_playMode.value == PlayMode.SHUFFLE) {
                onlineShuffleNavigator.knownNeighbors(queueSongs.size, index, count)
            } else {
                queueNeighborIndexes(queueSongs.size, index, count) { candidate, forward ->
                    (candidate + if (forward) 1 else -1).mod(queueSongs.size)
                }
            }
        } else {
            val native = active ?: return PlaybackPrefetchNeighbors()
            val timeline = native.currentTimeline
            if (timeline.windowCount != queueSongs.size || native.currentMediaItem?.mediaId != current.stableKey) {
                return PlaybackPrefetchNeighbors()
            }
            val shuffle = native.shuffleModeEnabled
            // Media3's explicit previous/next bypass Repeat One. Our controls wrap a missing target.
            val repeat = if (native.repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else native.repeatMode
            queueNeighborIndexes(queueSongs.size, index, count) { candidate, forward ->
                if (forward) {
                    timeline.getNextWindowIndex(candidate, repeat, shuffle).takeUnless { it == C.INDEX_UNSET } ?: 0
                } else {
                    timeline.getPreviousWindowIndex(candidate, repeat, shuffle).takeUnless { it == C.INDEX_UNSET }
                        ?: queueSongs.lastIndex
                }
            }
        }
        return PlaybackPrefetchNeighbors(
            current = current,
            previous = indexes.previous.map(queueSongs::get),
            next = indexes.next.map(queueSongs::get),
            audioScope = queueItemUids.getOrNull(index)?.let { uid ->
                PlaybackNeighborAudioScope(uid, neighborAudioRevision.value, mutableRecentAccountRevision.value)
            },
            ready = active != null && active.playbackState == Player.STATE_READY &&
                active.currentMediaItem?.mediaId == current.stableKey &&
                active.playerError == null && !_onlineTransitionPending.value,
        )
    }

    private fun nextLazyQueueIndex(currentIndex: Int): Int =
        if (_playMode.value == PlayMode.SHUFFLE) {
            onlineShuffleNavigator.next(queueSongs.size, currentIndex)
        } else {
            nextOnlineQueueIndex(queueSongs.size, currentIndex)
        }

    private fun previousLazyQueueIndex(currentIndex: Int): Int =
        if (_playMode.value == PlayMode.SHUFFLE) {
            onlineShuffleNavigator.previous(queueSongs.size, currentIndex)
        } else {
            (currentIndex - 1 + queueSongs.size) % queueSongs.size
        }

    private fun resetOnlineShuffleNavigation() {
        val currentIndex = lazyOnlineQueueIndex
        if (
            _playMode.value == PlayMode.SHUFFLE &&
            currentIndex != null &&
            currentIndex in queueSongs.indices
        ) {
            onlineShuffleNavigator.reset(queueSongs.size, currentIndex)
        } else {
            onlineShuffleNavigator.clear()
        }
        prefetchNavigationRevision.value++
    }

    private fun startPositionTicker() {
        scope.launch {
            var hadSubscribers = _positionMs.subscriptionCount.value > 0
            _positionMs.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collect { hasSubscribers ->
                    if (hasSubscribers) {
                        wakePositionTicker()
                    } else if (hadSubscribers) {
                        playerInstance?.takeIf { it.isPlaying }?.let { active ->
                            flushPendingStats(_currentSong.value?.stableKey, active)
                        }
                    }
                    hadSubscribers = hasSubscribers
                }
        }
        scope.launch {
            while (true) {
                val p = playerInstance
                val actuallyPlaying = p?.isPlaying == true
                val workPending = p?.playWhenReady == true || p?.playbackState == Player.STATE_BUFFERING ||
                    _isPlaying.value || _onlineTransitionPending.value || _qualitySwitching.value ||
                    pendingQueueResolution?.isActive == true || emptyTimelineResumeJob?.isActive == true ||
                    startupRestoreJob?.isActive == true
                val baseIntervalMs = PlaybackClockCadence.intervalMs(actuallyPlaying, workPending)
                val backgroundPlaying = actuallyPlaying &&
                    _positionMs.subscriptionCount.value == 0 &&
                    !_onlineTransitionPending.value &&
                    !_qualitySwitching.value &&
                    pendingQueueResolution?.isActive != true &&
                    emptyTimelineResumeJob?.isActive != true &&
                    startupRestoreJob?.isActive != true
                positionTickerIntervalMs = if (backgroundPlaying) {
                    maxOf(baseIntervalMs, BACKGROUND_PLAYING_INTERVAL_MS)
                } else {
                    baseIntervalMs
                }
                positionTickerChecks++
                neighborAudioBufferCheck?.invoke()
                // Events still publish even identical samples/boundaries. Only an
                // unchanged, nonplaying health observation can omit the ledger work.
                val state = captureListeningState()
                val sampledAt = listeningClock.now()
                if (PlaybackClockCadence.shouldSample(state, lastListeningState, sampledAt, lastListeningTime)) {
                    submitListening(state, sampledAt, fromPositionTicker = true)
                } else {
                    positionTickerIdleSamplesSkipped++
                }
                if (actuallyPlaying && p != null) publishPlayingProgress(p)
                if (positionTickerIntervalMs > PlaybackClockCadence.PLAYING_INTERVAL_MS) {
                    withTimeoutOrNull(positionTickerIntervalMs) { positionTickerWakeups.receive() }
                } else {
                    delay(positionTickerIntervalMs)
                }
            }
        }
    }

    private fun publishPlayingProgress(p: ExoPlayer) {
        _positionMs.value = p.currentPosition.coerceAtLeast(0L)
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressSaveMonotonicMs >= PROGRESS_PERSIST_INTERVAL_MS) {
            flushPendingStats(songStableKey = _currentSong.value?.stableKey, player = p)
        }
    }

    /** Read on the player thread by `dumpsys activity service`; never creates a player. */
    internal fun describePlaybackRuntime(): String {
        val p = playerInstance
        return "elapsedMs=${SystemClock.elapsedRealtime()} uptimeMs=${SystemClock.uptimeMillis()} " +
            "serviceAttached=$playbackServiceAttached playerPresent=${p != null} " +
            "uiPlaying=${_isPlaying.value} uiPositionMs=${_positionMs.value} uiDurationMs=${_durationMs.value} " +
            "clockIntervalMs=$positionTickerIntervalMs clockChecks=$positionTickerChecks " +
            "clockIdleSamplesSkipped=$positionTickerIdleSamplesSkipped listeningSequence=$listeningInputSequence " +
            "transitionPending=${_onlineTransitionPending.value} interruptionPending=${_interruptionResumePending.value} " +
            if (p == null) "" else "state=${p.playbackState} playWhenReady=${p.playWhenReady} " +
                "isPlaying=${p.isPlaying} suppression=${p.playbackSuppressionReason} " +
                "positionMs=${p.currentPosition} durationMs=${p.duration} bufferedPositionMs=${p.bufferedPosition} " +
                "mediaItems=${p.mediaItemCount} currentIdentityMatches=${p.currentMediaItem?.mediaId == _currentSong.value?.stableKey} " +
                "errorCode=${p.playerError?.errorCode ?: 0}"
    }

    /** Confirm a fresh checkpoint before backup reads a coherent database snapshot. */
    suspend fun flushForLocalBackup() = listeningManagementMutex.withLock {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            val before = captureListeningState()
            submitListening(before, listeningClock.now(), ListeningBoundary(UUID.randomUUID().toString(), ListeningBoundaryKind.CHECKPOINT, before))
            listeningRecorder.flush()
            playerInstance?.let { flushPendingStats(_currentSong.value?.stableKey, it)?.await() }
            persistCurrentQueue()?.await()
        }
    }

    private fun flushPendingStats(songStableKey: String?, player: ExoPlayer): Deferred<Unit>? {
        val index = currentQueueIndex()
        val currentKey = queueSongs.getOrNull(index)?.stableKey
        val position = if (player.mediaItemCount > 0 && !_onlineTransitionPending.value) player.currentPosition else _positionMs.value
        if (index < 0) return null
        lastProgressSaveMonotonicMs = SystemClock.elapsedRealtime()
        return checkpointWriter.enqueue {
            if (index >= 0) {
                playbackSessionRepository.saveProgress(index, position, currentKey)
            }
        }
    }

    private fun startPlaybackService() {
        if (playbackServiceAttached) return // Media3 already owns the notification/service.
        try {
            ContextCompat.startForegroundService(
            context,
            Intent(context, PlaybackService::class.java),
            )
        } catch (error: IllegalStateException) {
            if (Build.VERSION.SDK_INT < 31 || error !is ForegroundServiceStartNotAllowedException) throw error
            Log.w(TAG, "Background playback service start rejected", error)
            onPlaybackServiceStartRejected()
        }
    }

    internal fun onPlaybackServiceStartRejected() {
        historyPlaybackIntentEpoch++
        interruptionHandler?.cancelResume()
        _onlineTransitionPending.value = false
        playerInstance?.pause()
        _isPlaying.value = false
        miniReplacementRequest = null
        publishMiniPlayPause()
        persistCurrentQueue()
        playbackFailureNotices.report("后台播放启动受限，请点击播放重试")
    }

    /** 网易云匿名 URL 通常约 20 分钟过期；首次播放错误时刷新一次并从原进度续播。 */
    private fun refreshExpiredOnlineUrl(
        p: ExoPlayer,
        notice: PlaybackFailureNotices.Ticket,
        forceResume: Boolean = false,
        overridePositionMs: Long? = null,
    ): Boolean {
        val index = currentQueueIndex()
        val song = queueSongs.getOrNull(index) ?: return false
        val attemptKey = buildString {
            append(song.stableKey)
            append(':')
            append(
                song.resolvedPlaybackQuality
                    ?: _playbackQualityPreferences.value[song.source]
                    ?: defaultPlaybackQuality(song.source)
            )
        }
        if (song.isLocal || onlineRefreshAttemptKey == attemptKey) return false
        onlineRefreshAttemptKey = attemptKey
        remoteMusicRepository.invalidatePlaybackCache(song)
        val resumeAt = (overridePositionMs ?: p.currentPosition).coerceAtLeast(0L)
        val request = lazyOnlineQueueRequest
        val shouldResume = forceResume || p.playWhenReady
        scope.launch {
            val resolution = try { remoteMusicRepository.resolvePlayback(song.copy(remoteStreamUrl = null)) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            if (playerInstance !== p || request != lazyOnlineQueueRequest) return@launch
            if (currentQueueIndex() != index || queueSongs.getOrNull(index)?.stableKey != song.stableKey) return@launch
            if (!playbackFailureNotices.isCurrent(notice)) return@launch
            val refreshed = resolution?.song
            if (refreshed == null) {
                if (resolution?.externalStarted == true) {
                    playbackFailureNotices.clear()
                    return@launch
                }
                playbackFailureNotices.finishRecovery(notice, playbackResolutionFailureNotice(
                    resolution?.message, externalStarted = false, fallback = notice.failure,
                ))
                endListening(ListeningEndReason.PLAYBACK_ERROR)
                return@launch
            }
            val listeningBefore = captureListeningState()
            val listeningTime = listeningClock.now()
            listeningSemanticPending = true
            queueSongs[index] = refreshed
            _queue.value = queueSongs.toList()
            _currentSong.value = refreshed
            val mediaIndex = if (lazyOnlineQueueIndex != null) 0 else index
            p.replaceMediaItem(mediaIndex, refreshed.toMediaItem())
            p.seekTo(mediaIndex, resumeAt)
            p.prepare()
            resourceListeningBoundary(listeningBefore, listeningTime)
            if (shouldResume && !suppressPendingAutoplay) p.play()
        }
        return true
    }

    /** 用户主动恢复/切歌时解除定时器对旧异步请求的播放拦截。 */
    private fun prepareForExplicitPlayback() {
        emptyTimelineRecoveryProgress = null
        historyPlaybackIntentEpoch++
        interruptionHandler?.cancelResume()
        suppressPendingAutoplay = false
        emptyTimelineResumeJob?.cancel()
        emptyTimelineResumeJob = null
        if (_sleepTimerState.value.waitingForTrackEnd) {
            sleepTimerGeneration++
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            playerInstance?.setPauseAtEndOfMediaItems(false)
            _sleepTimerState.value = _sleepTimerState.value.asInactive()
        }
    }

    /** 所有立即停止和曲末停止共用同一收口，避免旧解析协程把播放重新拉起。 */
    private fun completeSleepTimerStop(targetPlayer: ExoPlayer?) {
        interruptionHandler?.cancelResume()
        _onlineTransitionPending.value = false
        sleepTimerGeneration++
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        suppressPendingAutoplay = true
        advanceLazyOnlineQueueRequest()
        emptyTimelineResumeJob?.cancel()
        emptyTimelineResumeJob = null
        targetPlayer?.pause()
        targetPlayer?.setPauseAtEndOfMediaItems(false)
        _isPlaying.value = false
        publishMiniPlayPause()
        _sleepTimerState.value = _sleepTimerState.value.asInactive()
    }

    private fun SleepTimerState.asInactive(): SleepTimerState = copy(
        endEpochMs = null,
        waitingForTrackEnd = false,
    )
}

private fun Song.canPrefetchNeighborAudio(): Boolean =
    !isLocal && source != MusicSource.SPOTIFY && !isTrial && !usesPrivatePlaybackAccount &&
        externalPlaybackUri.isNullOrBlank() && durationMs > 0L

private fun Song.neighborAudioIdentity(): String = "$stableKey\u0000${platformData["album_audio_id"].orEmpty()}"

private fun neighborAudioKey(song: Song, authority: String): String? {
    if (!song.canPrefetchNeighborAudio()) return null
    val raw = song.remoteStreamUrl ?: return null
    val parsed = raw.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: return null
    val streamType = song.platformData["pluginStreamType"].orEmpty().lowercase()
    if (parsed.encodedPath.lowercase().substringAfterLast('.') in setOf("m3u", "m3u8", "mpd", "ism", "isml") ||
        streamType in setOf("hls", "dash", "smoothstreaming", "m3u8", "mpd", "application/vnd.apple.mpegurl", "application/dash+xml")) return null
    val headers = if (song.source == MusicSource.PLUGIN) song.remoteHeaders.toSortedMap() else emptyMap()
    val fingerprint = accountFingerprint(*buildList {
        add(song.neighborAudioIdentity())
        add(authority)
        add(raw)
        add(song.requestedPlaybackQuality?.name.orEmpty())
        add(song.resolvedPlaybackQuality?.name.orEmpty())
        add(streamType)
        headers.forEach { (name, value) ->
            add(name)
            add(value)
        }
    }.toTypedArray())
    return NEIGHBOR_AUDIO_CACHE_KEY_PREFIX + fingerprint
}

private fun accountFingerprint(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        digest.update(0.toByte())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

@UnstableApi
private fun Song.toMediaItem(neighborCacheKey: String? = null): MediaItem =
    MediaItem.Builder()
        .setMediaId(stableKey)
        .setUri(contentUri)
        .setCustomCacheKey(neighborCacheKey)
        .setTag(remoteHeaders.takeIf { source == MusicSource.PLUGIN }?.let(::PlaybackHttpRequest))
        .setMimeType(pluginStreamMimeType(platformData["pluginStreamType"]))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
                .setArtworkUri(albumArtUri)
                .build()
        )
        .build()
