package com.songguomusic.app.ui.screens.immersive

import com.songguomusic.app.diagnostics.RenderPipelineDiagnostics

import com.songguomusic.app.ui.theme.SongText as Text

import com.songguomusic.app.ui.theme.LocalSongTextColor
import com.songguomusic.app.ui.components.clearLiquidGlass
import com.songguomusic.app.ui.components.LocalLiquidGlassMaterialMode
import com.songguomusic.app.ui.motion.SurfaceAnchor
import com.songguomusic.app.ui.motion.SurfaceFrameShape
import com.songguomusic.app.ui.motion.surfaceFrame
import com.songguomusic.app.ui.motion.sourceSurfaceAlpha

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.graphics.drawable.toBitmap
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.songguomusic.app.data.model.LyricDocument
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.R
import com.songguomusic.app.ui.components.ArtworkImage
import com.songguomusic.app.ui.components.artworkDiffusion
import com.songguomusic.app.ui.components.preparedPlayerArtworkBitmap
import com.songguomusic.app.ui.components.LocalPlaybackLight
import com.songguomusic.app.ui.components.LocalCoverAmbient
import com.songguomusic.app.ui.components.transparentMusicSourceResource
import com.songguomusic.app.ui.glass.GlassComponent
import com.songguomusic.app.ui.glass.LocalGlassConfiguration
import com.songguomusic.app.ui.components.SoftLiquidGlyph
import com.songguomusic.app.ui.components.SoftLiquidIcon
import com.songguomusic.app.ui.components.onboardingAnchor
import com.songguomusic.app.ui.motion.LocalSongMotion
import com.songguomusic.app.ui.motion.SongMotionDurations
import com.songguomusic.app.ui.motion.SourceSurfaceKind
import com.songguomusic.app.util.ArtworkRequest
import com.songguomusic.app.visual.immersive.ImmersiveSceneView
import com.songguomusic.app.visual.immersive.StageCard
import com.songguomusic.app.visual.immersive.StageFrame
import com.songguomusic.app.visual.emily.EmilySceneRetainer
import com.songguomusic.app.visual.immersive.StageShelfGlassFaces
import com.songguomusic.app.visual.emily.EmilyLyricsPayload
import com.songguomusic.app.visual.emily.EmilyStageLayout
import com.songguomusic.app.visual.emily.EmilyPositionSettingsJsonCache
import com.songguomusic.app.data.prefs.EmilyVisualSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.abs
import coil3.request.allowHardware
import coil3.asDrawable

private val StageInk = Color(0xFFF2F0EE)
private val StageMuted = Color(0xFFB0B4C4)
private val StageHorizontalInset = 12.dp

internal fun clampShelfPosition(position: Float, count: Int): Float =
    if (!position.isFinite() || count <= 1) 0f else position.coerceIn(0f, (count - 1).toFloat())

internal data class StageShelfLayout(
    val bottomInset: Float,
    val cardHeight: Float,
    val cardCenter: Float,
    val headerTop: Float,
    val bottomInsetFraction: Float,
    val centerFraction: Float,
    val heightFraction: Float,
)

/** All values use the same full-surface units, including the actual global-player inset. */
internal fun stageShelfLayout(surfaceHeight: Float, bottomInset: Float): StageShelfLayout {
    val height = surfaceHeight.takeIf { it.isFinite() && it > 0f } ?: 1f
    val inset = bottomInset.takeIf { it.isFinite() }?.coerceIn(0f, height) ?: 0f
    val available = height - inset
    val gap = minOf(6f, available * 0.12f)
    val cardHeight = minOf(110f, (available - gap) * 0.7f)
    val cardCenter = available - gap - cardHeight / 2f
    val headerTop = (cardCenter - cardHeight / 2f - 6f).coerceAtLeast(0f)
    return StageShelfLayout(inset, cardHeight, cardCenter, headerTop,
        inset / height, cardCenter / height, cardHeight / height)
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun ImmersiveScreen(
    isPageActive: Boolean,
    onOpenPlayer: () -> Unit,
    onInteractionChange: (Boolean) -> Unit = {},
    artworkTint: Int? = null,
    onStageGestureBoundsChange: (Rect?) -> Unit = {},
    globalQueueOpen: Boolean = false,
    contentBottomPadding: Dp = 0.dp,
    playerGlassColor: Color = Color(0xFF25352D),
    viewModel: ImmersiveViewModel = hiltViewModel(),
) {
    if (RenderPipelineDiagnostics.buildAllowed) SideEffect {
        RenderPipelineDiagnostics.mark(RenderPipelineDiagnostics.Role.IMMERSIVE_COMMIT)
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) {
        var current = context
        while (current is ContextWrapper && current !is ComponentActivity) {
            val base = current.baseContext
            if (base === current) break
            current = base
        }
        current as? ComponentActivity
    }
    var activityResumed by remember(activity) {
        mutableStateOf(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, _ ->
            activityResumed = activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    var resumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var started by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            started = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val active = isPageActive && resumed
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val prepareEntry = isPageActive && started && !resumed && activityResumed && windowFocused
    val prepareEntryNow by rememberUpdatedState {
        prepareEntry && activity != null && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !activity.isFinishing && !activity.isDestroyed &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }
    DisposableEffect(resumed, viewModel) {
        viewModel.setForeground(resumed)
        onDispose { viewModel.setForeground(false) }
    }
    val interactionCallback by rememberUpdatedState(onInteractionChange)
    DisposableEffect(active, viewModel) {
        viewModel.setActive(active)
        onDispose { viewModel.setActive(false) }
    }
    DisposableEffect(Unit) { onDispose { interactionCallback(false) } }
    DisposableEffect(active, context) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val lightStatus = controller?.isAppearanceLightStatusBars
        val lightNav = controller?.isAppearanceLightNavigationBars
        if (active) { controller?.isAppearanceLightStatusBars = false; controller?.isAppearanceLightNavigationBars = false }
        onDispose {
            if (active) {
                lightStatus?.let { controller?.isAppearanceLightStatusBars = it }
                lightNav?.let { controller?.isAppearanceLightNavigationBars = it }
            }
        }
    }
    val song by viewModel.song.collectAsStateWithLifecycle()
    val queueLabel by viewModel.queueSource.collectAsStateWithLifecycle()
    val queuePlaylistKey by viewModel.queuePlaylistKey.collectAsStateWithLifecycle()
    val lyrics by viewModel.lyrics.collectAsStateWithLifecycle()
    val lyricsLoading by viewModel.lyricsLoading.collectAsStateWithLifecycle()
    val translated by viewModel.translation.collectAsStateWithLifecycle()
    val lyricOffset by viewModel.lyricOffset.collectAsStateWithLifecycle()
    val emilySettings by viewModel.emilySettings.collectAsStateWithLifecycle()
    var emilyFailure by remember { mutableStateOf<String?>(null) }
    var emilyReload by remember { mutableIntStateOf(0) }
    var emilyAutoRecovered by rememberSaveable { mutableStateOf(false) }
    val catalog by viewModel.catalog.collectAsStateWithLifecycle()
    val catalogLoading by viewModel.catalogLoading.collectAsStateWithLifecycle()
    val catalogRestored by viewModel.catalogRestored.collectAsStateWithLifecycle()
    val selectedSource by viewModel.selectedSource.collectAsStateWithLifecycle()
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    val playbackError by viewModel.playbackError.collectAsStateWithLifecycle()
    val shelfPreference by viewModel.shelfPreference.collectAsStateWithLifecycle()
    val shelfOpen = shelfPreference == true
    var shelfPosition by rememberSaveable { mutableFloatStateOf(0f) }
    val shelfMotion = remember { StageShelfMotion() }
    val shelfMotionScope = rememberCoroutineScope()
    val stageMotion = LocalSongMotion.current
    val shelfInteractionEnabled = active && shelfOpen && detail == null && !globalQueueOpen
    fun settleShelf(next: Float) {
        shelfMotion.settle(shelfMotionScope, shelfPosition, clampShelfPosition(next, catalog.size),
            if (shelfInteractionEnabled) stageMotion else stageMotion.copy(animationSpeed = 0f)) {
            shelfPosition = clampShelfPosition(it, catalog.size)
        }
    }
    DisposableEffect(shelfMotion) { onDispose { shelfMotion.dispose() } }
    var pendingShelfFocus by remember { mutableStateOf(true) }
    var orbitX by rememberSaveable { mutableFloatStateOf(0f) }
    var orbitY by rememberSaveable { mutableFloatStateOf(0f) }
    var stageScale by rememberSaveable { mutableFloatStateOf(1f) }
    var renderError by remember { mutableStateOf(false) }
    var gestureActive by remember { mutableStateOf(false) }
    // Detail scrolling and scene dragging share one parent-pager lock. A late drag cancellation
    // must not unlock a detail list, and leaving this page must release both reasons.
    val updateGestureLock by rememberUpdatedState<(Boolean) -> Unit> { dragging ->
        gestureActive = dragging
        interactionCallback(active && (detail != null || dragging))
    }
    val reducedMotion = !stageMotion.spatialMotionEnabled
    var retainedDetail by remember { mutableStateOf(detail) }
    SideEffect { if (detail != null) retainedDetail = detail }
    val detailRevealState = animateFloatAsState(
        targetValue = if (detail != null) 1f else 0f,
        animationSpec = com.songguomusic.app.ui.motion.sourceSurfaceSpec(LocalSongMotion.current, detail != null), label = "stage_detail_reveal",
    )
    var shelfPrepared by remember { mutableStateOf(false) }
    val shelfRevealState = animateFloatAsState(
        targetValue = if (shelfOpen && shelfPrepared) 1f else 0f,
        animationSpec = com.songguomusic.app.ui.motion.sourceSurfaceSpec(LocalSongMotion.current, shelfOpen, SourceSurfaceKind.PANEL),
        label = "stage_shelf_reveal",
    )
    val detailRevealVisible by remember(detailRevealState) {
        derivedStateOf(structuralEqualityPolicy()) { detailRevealState.value > .001f }
    }
    val detailRevealFull by remember(detailRevealState) {
        derivedStateOf(structuralEqualityPolicy()) { detailRevealState.value >= .999f }
    }
    val shelfRevealVisible by remember(shelfRevealState) {
        derivedStateOf(structuralEqualityPolicy()) { shelfRevealState.value > .001f }
    }
    LaunchedEffect(detail, detailRevealVisible) { if (detail == null && !detailRevealVisible) retainedDetail = null }
    LaunchedEffect(shelfOpen, shelfRevealVisible) {
        if (!shelfOpen && !shelfRevealVisible) shelfPrepared = false
    }
    SideEffect {
        if (shelfOpen && catalogRestored && !catalogLoading && catalog.isEmpty()) shelfPrepared = true
    }
    val selectedIndex = clampShelfPosition(shelfPosition, catalog.size).roundToInt()
    val selected = catalog.getOrNull(selectedIndex)
    LaunchedEffect(resumed, shelfOpen) {
        viewModel.setShelfOpen(resumed && shelfOpen)
    }
    LaunchedEffect(active, detail != null) {
        if (!active) gestureActive = false
        interactionCallback(active && (detail != null || gestureActive))
    }
    LaunchedEffect(shelfInteractionEnabled) {
        if (!shelfInteractionEnabled) shelfMotion.finish(shelfPosition, catalog.size) { shelfPosition = it }
    }
    LaunchedEffect(stageMotion) { shelfMotion.target?.let(::settleShelf) }
    LaunchedEffect(catalog.size) {
        shelfMotion.updateBounds(shelfMotionScope, shelfPosition, catalog.size,
            if (shelfInteractionEnabled) stageMotion else stageMotion.copy(animationSpeed = 0f)) {
            shelfPosition = clampShelfPosition(it, catalog.size)
        }
    }
    LaunchedEffect(shelfOpen, selectedSource) {
        shelfMotion.cancel()
        if (shelfOpen) { pendingShelfFocus = true; shelfPosition = 0f }
    }
    LaunchedEffect(catalog, shelfOpen, selectedSource, pendingShelfFocus, queueLabel, queuePlaylistKey) {
        if (shelfOpen && pendingShelfFocus) {
            val target = playingStagePlaylistIndex(catalog, song?.source, queueLabel, queuePlaylistKey)
            if (target >= 0) {
                shelfMotion.cancel()
                shelfPosition = target.toFloat()
                pendingShelfFocus = false
            }
        }
    }
    BackHandler(enabled = isPageActive && !globalQueueOpen && detail != null) {
        viewModel.closeDetail()
    }
    val artworkUri = song?.albumArtUri?.toString()
    val artworkFrame = rememberStageArtwork(artworkUri, 512, resumed || prepareEntry)
    val artwork = artworkFrame.bitmap
    val emilyArtwork = artworkFrame.bitmap.takeIf { artworkFrame.bitmapUri == artworkUri }
    val emilyArtworkMissing = emilyArtwork == null && (artworkUri.isNullOrBlank() ||
        artworkFrame.requestedUri == artworkUri && artworkFrame.resolved)
    val cards = rememberStageCards(viewModel, catalog, selectedIndex, resumed || prepareEntry, shelfOpen)
    val playingCardKey = catalog.getOrNull(playingStagePlaylistIndex(catalog, song?.source, queueLabel, queuePlaylistKey))?.key

    BoxWithConstraints(Modifier.fillMaxSize().testTag("immersive_page")) {
        val sceneHeight = maxHeight
        val sceneWidth = maxWidth
        val bottomInset = (contentBottomPadding - 24.dp).coerceAtLeast(0.dp) + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val rail = stageShelfLayout(sceneHeight.value, bottomInset.value)
        val stageTouchTop = maxOf(100.dp, sceneHeight * 0.12f)
        val closedStageBottom = sceneHeight - bottomInset - sceneHeight * 0.018f
        val openStageBottom = minOf(rail.headerTop.dp,
            (rail.cardCenter - rail.cardHeight / 2f).dp - sceneHeight * 0.02f)
        val stageTouchBottom = if (shelfOpen || shelfRevealVisible) openStageBottom else closedStageBottom
        val stageTopFraction = (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 32.dp).value / sceneHeight.value
        val density = LocalDensity.current
        val layoutGeometry = remember(sceneWidth, sceneHeight, stageTopFraction, bottomInset, density) {
            with(density) { EmilyStageLayout.geometry(sceneWidth.toPx(), sceneHeight.toPx(), stageTopFraction,
                rail.bottomInsetFraction, StageHorizontalInset.value / sceneWidth.value) }
        }
        val emilyTouchBounds = with(density) { Rect(24.dp.toPx(), stageTouchTop.toPx(),
            (sceneWidth - 24.dp).toPx(), stageTouchBottom.toPx()) }
        // The real GPU stage is the producer. The filters and their completed
        // carrier/lens stay outside this capture, preventing recursive sampling.
        val glassModeActive = LocalLiquidGlassMaterialMode.current != null
        val innerCapture by remember(
            shelfOpen, retainedDetail, active, cards.isNotEmpty(), emilyFailure, glassModeActive,
            shelfRevealState, detailRevealState,
        ) {
            derivedStateOf(structuralEqualityPolicy()) {
                immersiveCaptureNeeded(
                    shelfRequested = shelfOpen, shelfReveal = shelfRevealState.value,
                    retainedDetail = retainedDetail != null,
                    shelfFacesActive = active, hasCards = cards.isNotEmpty(),
                    sceneRetry = emilyFailure != null && glassModeActive,
                    detailRetry = retainedDetail?.error != null && glassModeActive,
                    detailReveal = detailRevealState.value,
                )
            }
        }
        ImmersiveGlassBackgroundSurface(Modifier.fillMaxSize(), captureEnabled = innerCapture,
            background = Modifier.background(playerGlassColor).artworkDiffusion(),
            backgroundContent = {
                if (!renderError) {
                    StageScene(
                        viewModel, active, reducedMotion, song?.stableKey.orEmpty(), song?.title.orEmpty(), song?.displayArtist.orEmpty(),
                        artwork, emptyList(), shelfPosition,
                        shelfInteractionEnabled && (shelfMotion.isDragging || shelfMotion.isSettling),
                        shelfOpen, detail != null, shelfRevealState, detailRevealState, orbitX, orbitY, stageScale,
                        rail.bottomInsetFraction, rail.centerFraction, rail.heightFraction,
                        1f - StageHorizontalInset.value * 2f / sceneWidth.value,
                        0f,
                        stageTopFraction,
                        StageHorizontalInset.value / sceneWidth.value, artworkTint, playingCardKey,
                        onError = { renderError = true },
                    )
                }
                key(emilyReload) { EmilyStage(
                        viewModel = viewModel, song = song, artworkIdentity = artworkUri,
                        artwork = emilyArtwork, artworkMissing = emilyArtworkMissing, document = lyrics,
                        translated = translated, offsetMs = lyricOffset, settings = emilySettings,
                        active = active && !detailRevealFull && emilyFailure == null,
                        prepareEntry = prepareEntry && !detailRevealFull && emilyFailure == null,
                        preparationAllowed = { prepareEntryNow() && detailRevealState.value < .999f && emilyFailure == null },
                        interactive = active && detail == null && !globalQueueOpen && emilyFailure == null,
                        reduced = reducedMotion,
                        layoutGeometry = layoutGeometry, touchBounds = emilyTouchBounds,
                        modifier = Modifier.fillMaxSize()
                            .graphicsLayer { alpha = 1f - detailRevealState.value.coerceIn(0f, 1f) },
                        onBoundsChange = onStageGestureBoundsChange,
                        onInteraction = { updateGestureLock(it) },
                        onToggleShelf = { viewModel.setShelfPreference(!shelfOpen) },
                        onError = { message ->
                            // Recover the same visual host once, using the current real player.
                            // Repeated failures remain reviewable and cannot start a rebuild loop.
                            if (active && !emilyAutoRecovered) {
                                emilyAutoRecovered = true
                                emilyReload++
                            } else emilyFailure = message
                        },
                    )
                }
        }) {
            if (active && !shelfOpen && detail == null) {
                val stageSide = minOf(sceneWidth - 48.dp, (closedStageBottom - stageTouchTop - 16.dp).coerceAtLeast(120.dp))
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = stageTouchTop)
                        .size(stageSide)
                        .onboardingAnchor("immersive_stage"),
                )
            }
            // The real background and Emily remain the earlier producer. The shelf
            // samples that body and covers its lyrics without shrinking their viewport.
            IsolatedShelfGlassFacesHost(cards, shelfPosition, shelfRevealState, detailRevealState,
                rail.centerFraction, rail.heightFraction,
                1f - StageHorizontalInset.value * 2f / sceneWidth.value,
                StageHorizontalInset.value / sceneWidth.value, playingCardKey, reducedMotion,
                modifier = Modifier.fillMaxSize(), active = active,
                prepare = shelfOpen && started,
                onReadyChanged = { if (it) shelfPrepared = true })
            if (emilyFailure != null) {
                Column(Modifier.align(Alignment.Center).padding(36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("沉浸画面暂未就绪", color = StageInk)
                    Text("音乐继续播放", color = StageMuted, fontSize = 13.sp)
                    StagePill("重新载入画面", onClick = { emilyFailure = null; emilyReload++ })
                }
            }
            // The middle of the rendered stage owns rotation. Side gutters and the space above it
            // remain available for paging; cards, details and the global player own their own gestures.
            if (song == null && !shelfOpen) Column(
                Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("让音乐占据整个空间", color = StageInk, fontSize = 25.sp, fontWeight = FontWeight.Light)
                Spacer(Modifier.height(14.dp))
                Text("从歌单架选一首歌，进入沉浸舞台", color = StageMuted, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Text("双击舞台展开歌单", color = StageMuted, fontSize = 12.sp)
            }
            if ((shelfOpen || shelfRevealVisible) && retainedDetail == null) {
                StageShelfTouchTarget(
                    modifier = Modifier.fillMaxWidth().offset(y = (rail.cardCenter - rail.cardHeight / 2f).dp)
                        .height(rail.cardHeight.dp),
                    active = shelfInteractionEnabled,
                    selected = selected,
                    selectedIndex = selectedIndex,
                    count = catalog.size,
                    cardWidth = sceneWidth - StageHorizontalInset * 2,
                    cardLeft = StageHorizontalInset,
                    onLock = { updateGestureLock(it) },
                    onGrab = { time -> if (shelfInteractionEnabled) shelfMotion.grab(shelfPosition, time) else null },
                    onDrag = { owner, fraction, time ->
                        if (shelfInteractionEnabled && shelfMotion.ownsGesture(owner)) {
                            pendingShelfFocus = false
                            shelfPosition = clampShelfPosition(shelfPosition - fraction, catalog.size)
                            shelfMotion.dragged(owner, shelfPosition, time)
                        }
                    },
                    onSnap = { owner, time ->
                        if (shelfInteractionEnabled) shelfMotion.release(owner, shelfMotionScope, shelfPosition,
                            catalog.size, stageMotion, time) { shelfPosition = clampShelfPosition(it, catalog.size) }
                    },
                    onStep = { step -> pendingShelfFocus = false; settleShelf((selectedIndex + step).toFloat()) },
                    onOpen = { selected?.let(viewModel::openDetail) },
                )
                if (catalog.isEmpty()) Text(if (!active || !catalogRestored || catalogLoading) "正在读取歌单…" else "暂无可用歌单",
                    color = StageMuted, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopCenter).offset(y = (rail.cardCenter - 10f).dp))
            }
            // Playback controls belong to AppRoot's existing MiniPlayer. Keep playback and loading state in the stage.
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = when {
                        detail != null -> bottomInset + 8.dp
                        shelfOpen -> sceneHeight - rail.headerTop.dp + 6.dp
                        else -> bottomInset + 16.dp
                    }),
                horizontalAlignment = Alignment.Start,
            ) {
                playbackError?.let { Text("播放提示：$it", color = Color(0xFFE4B9B9), fontSize = 11.sp, maxLines = 2) }
                if (detail == null && song != null && lyrics?.lines.isNullOrEmpty() && lyricsLoading) {
                    Text("正在读取歌词…", color = StageMuted, fontSize = 10.sp)
                }
            }
            retainedDetail?.let { current ->
                val detailHeight = (sceneHeight * 0.795f - bottomInset - 38.dp).coerceAtLeast(140.dp)
                Column(
                    Modifier.fillMaxWidth().offset(y = sceneHeight * 0.205f)
                        .height(detailHeight)
                        .graphicsLayer {
                            // The shelf is GL-rendered, so use its actual rail footprint rather than
                            // stretching Compose text vertically. Both directions use one outline.
                            if (size.width <= 0f || size.height <= 0f) {
                                alpha = 0f
                                return@graphicsLayer
                            }
                            val reveal = detailRevealState.value
                            val left = StageHorizontalInset.toPx()
                            val right = (size.width - left).coerceAtLeast(left)
                            val top = (rail.cardCenter - rail.cardHeight / 2f - sceneHeight.value * .205f).dp.toPx()
                            val source = SurfaceAnchor(Rect(left, top, right,
                                top + rail.cardHeight.dp.toPx()), 24.dp.toPx())
                            val destination = Rect(androidx.compose.ui.geometry.Offset.Zero, size)
                            val frame = surfaceFrame(source, destination, reveal, 30.dp.toPx())
                            alpha = sourceSurfaceAlpha(reveal)
                            transformOrigin = TransformOrigin.Center
                            scaleX = frame.scale
                            scaleY = frame.scale
                            translationX = frame.bounds.center.x - destination.center.x
                            translationY = frame.bounds.center.y - destination.center.y
                            shape = SurfaceFrameShape(frame)
                            clip = true
                        }
                        .pointerInput(detail == null) {
                            if (detail == null) awaitPointerEventScope {
                                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        }
                        .testTag("immersive_playlist_detail"),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(current.playlist.title, color = StageInk, fontWeight = FontWeight.Medium,
                                fontSize = 23.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(5.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                stageSourceResource(current.playlist.sourceKey)?.let { resource ->
                                    Image(painterResource(resource), current.playlist.sourceLabel,
                                        Modifier.size(15.dp).testTag("immersive_detail_source"))
                                }
                                Text(if (current.loading) "正在读取歌曲…" else "${current.songs.size} 首",
                                    color = StageMuted, fontSize = 12.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    when {
                        current.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(2.dp),
                            color = StageMuted, trackColor = Color.White.copy(alpha = 0.06f))
                        current.error != null -> Column(Modifier.padding(24.dp)) {
                            Text(current.error, color = StageMuted)
                            Spacer(Modifier.height(12.dp))
                            StagePill("重试", { viewModel.openDetail(current.playlist) })
                        }
                        current.songs.isEmpty() -> Text("歌单中暂无可显示的歌曲", color = StageMuted, modifier = Modifier.padding(24.dp))
                        else -> StagePlaylistRows(current, song?.stableKey, reducedMotion, Color(artworkTint ?: 0xFF859DA8.toInt()), Modifier.weight(1f)) { index ->
                            viewModel.playDetail(index)
                            viewModel.setShelfPreference(false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IsolatedShelfGlassFacesHost(
    cards: List<StageCard>,
    shelfPosition: Float,
    shelfRevealState: State<Float>,
    detailRevealState: State<Float>,
    centerFraction: Float,
    heightFraction: Float,
    widthFraction: Float,
    horizontalInsetFraction: Float,
    playingCardKey: String?,
    reducedMotion: Boolean,
    modifier: Modifier,
    active: Boolean,
    prepare: Boolean,
    onReadyChanged: (Boolean) -> Unit,
) {
    StageShelfGlassFaces(
        cards, shelfPosition, shelfRevealState.value, detailRevealState.value,
        centerFraction, heightFraction, widthFraction, horizontalInsetFraction,
        playingCardKey, reducedMotion, modifier = modifier, active = active,
        prepare = prepare, onReadyChanged = onReadyChanged,
    )
}

@Composable
private fun StageScene(
    viewModel: ImmersiveViewModel, active: Boolean, reduced: Boolean, songKey: String, title: String, artist: String,
    artwork: Bitmap?, cards: List<StageCard>, shelfPosition: Float,
    shelfPositionMoving: Boolean,
    shelfOpen: Boolean, detailOpen: Boolean, shelfRevealState: State<Float>, detailRevealState: State<Float>, orbitX: Float, orbitY: Float, stageScale: Float,
    bottomInsetFraction: Float, shelfCenterFraction: Float, shelfHeightFraction: Float, shelfWidthFraction: Float, shelfTopInsetFraction: Float, stageTopFraction: Float, stageHorizontalInsetFraction: Float, artworkTint: Int?, playingCardKey: String?, onError: () -> Unit,
) {
    if (RenderPipelineDiagnostics.buildAllowed) SideEffect {
        RenderPipelineDiagnostics.mark(RenderPipelineDiagnostics.Role.STAGE_COMMIT)
    }
    val playing by viewModel.playing.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scene = remember(context) { ImmersiveSceneView(context) }
    val renderErrorCallback by rememberUpdatedState(onError)
    LaunchedEffect(scene, lifecycleOwner, viewModel) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.features.collect { scene.submitAudio(it) }
        }
    }
    val glassMaterialMode = when (com.songguomusic.app.ui.components.LocalLiquidGlassMaterialMode.current) {
        com.songguomusic.app.ui.components.PlayerMenuMaterialMode.BASIC -> com.songguomusic.app.visual.immersive.StageGlassMaterialMode.BASIC
        com.songguomusic.app.ui.components.PlayerMenuMaterialMode.LIGHT_REFRACTION -> com.songguomusic.app.visual.immersive.StageGlassMaterialMode.LIGHT_REFRACTION
        else -> com.songguomusic.app.visual.immersive.StageGlassMaterialMode.OFF
    }
    val motion = LocalSongMotion.current
    val customTextColor = LocalSongTextColor.current
    val frame = StageFrame(
        // The native surface retains the background; the shelf is a real-glass foreground sibling.
        renderMusicStage = false,
        playing = playing, reducedMotion = reduced, songKey = songKey, artworkPending = artwork == null && songKey.isNotBlank(),
        manualMotionDurationScale = motion.manualDurationScale,
        revealDurationMillis = motion.durationMillis(SongMotionDurations.MICRO).toLong(),
        beatTracking = true, title = title, artist = artist,
        shelfCards = cards, shelfPosition = shelfPosition, shelfPositionMoving = shelfPositionMoving,
        shelfOpen = shelfOpen, detailOpen = detailOpen,
        shelfReveal = shelfRevealState.value, detailReveal = detailRevealState.value, orbitX = orbitX, orbitY = orbitY,
        stageScale = stageScale, stageTopFraction = stageTopFraction, stageHorizontalInsetFraction = stageHorizontalInsetFraction, artworkTint = artworkTint,
        playerGlassTint = (LocalCoverAmbient.current ?: Color(0xFF1D4348)).toArgb(), playingPlaylistKey = playingCardKey,
        bottomInsetFraction = bottomInsetFraction, shelfCenterFraction = shelfCenterFraction, shelfHeightFraction = shelfHeightFraction, shelfWidthFraction = shelfWidthFraction,
        shelfTopInsetFraction = shelfTopInsetFraction,
        glassMaterialMode = glassMaterialMode,
        playbackLightTint = LocalPlaybackLight.current.toArgb(), displayDensity = LocalDensity.current.density,
        playbackGlassParameters = LocalGlassConfiguration.current?.effective(GlassComponent.MINI_PLAYER)?.let {
            com.songguomusic.app.ui.components.miniPlayerUnifiedGlassParameters(it.cornerRadiusDp, it.cornerSmoothing)
        },
        textColorArgb = if (customTextColor == Color.Unspecified) null else customTextColor.toArgb(),
    )
    BoxWithConstraints(Modifier.fillMaxSize()) {
    AndroidView(
        factory = { scene.apply { onRenderError = { renderErrorCallback() } } },
        modifier = Modifier.fillMaxSize().semantics {
            contentDescription = "沉浸背景与歌单架"
        },
        onReset = null,
        onRelease = { it.release() },
        update = { view ->
            RenderPipelineDiagnostics.section(RenderPipelineDiagnostics.Role.STAGE_UPDATE) {
                view.setArtwork(artwork); view.submit(frame); view.setActive(active)
            }
        },
    )
    }
}

@Composable
private fun EmilyStage(
    viewModel: ImmersiveViewModel, song: Song?, artworkIdentity: String?, artwork: Bitmap?, artworkMissing: Boolean, document: LyricDocument?,
    translated: Boolean, offsetMs: Long, settings: EmilyVisualSettings, active: Boolean,
    prepareEntry: Boolean, preparationAllowed: () -> Boolean,
    interactive: Boolean, reduced: Boolean, modifier: Modifier,
    layoutGeometry: EmilyStageLayout.Geometry, touchBounds: Rect,
    onBoundsChange: (Rect?) -> Unit, onInteraction: (Boolean) -> Unit,
    onToggleShelf: () -> Unit, onError: (String) -> Unit,
) {
    if (RenderPipelineDiagnostics.buildAllowed) SideEffect {
        RenderPipelineDiagnostics.mark(RenderPipelineDiagnostics.Role.EMILY_COMMIT)
    }
    val context = LocalContext.current
    val lease = remember(context, viewModel) { EmilySceneRetainer.acquire(context, viewModel.emilyHttpClient) }
    val scene = lease.view
    val analysisAuthority by viewModel.emilyAnalysisAuthority.collectAsStateWithLifecycle()
    LaunchedEffect(lease, analysisAuthority) {
        if (lease.isCurrent) scene.refreshAnalysisAuthority()
    }
    val failure by rememberUpdatedState(onError)
    val lock by rememberUpdatedState(onInteraction)
    val toggle by rememberUpdatedState(onToggleShelf)
    val publishBounds by rememberUpdatedState(onBoundsChange)
    val canPrepare by rememberUpdatedState(preparationAllowed)
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val positionSettingsJson = remember(settings, reduced) {
        EmilyPositionSettingsJsonCache(settings.toStored(), motionEnabled = !reduced)
    }
    val buildPositionSettings by rememberUpdatedState { at: Long, key: String ->
        if (song == null || key != song.stableKey) null else {
            val layoutJson = EmilyStageLayout.encode(layoutGeometry, document,
                (at + offsetMs).coerceAtLeast(0L), translated,
                settings.lyricTranslationMode, settings.lyricDisplayMode)
            positionSettingsJson.encode(layoutJson)
        }
    }
    val lyricJson = remember(document, song?.stableKey, offsetMs, translated) {
        document?.takeIf { it.lines.any { line -> line.text.isNotBlank() } }?.let {
            EmilyLyricsPayload.encode(it, song?.title.orEmpty(), offsetMs, translated)
        }
    }
    LaunchedEffect(interactive, bounds, touchBounds) {
        publishBounds(if (interactive) bounds?.let { full -> Rect(full.left + touchBounds.left,
            full.top + touchBounds.top, full.left + touchBounds.right, full.top + touchBounds.bottom) } else null)
    }
    DisposableEffect(lease) {
        onDispose {
            if (lease.isCurrent) { publishBounds(null); lock(false); lease.release() }
        }
    }
    AndroidView(
        factory = { scene.apply {
            this.onError = { failure(it) }
            this.onInteraction = { lock(it) }
            this.onToggleShelf = { toggle() }
            analysisAuthorityProvider = { viewModel.emilyAnalysisAuthority.value }
            bindPlayer(viewModel.emilyPlayer, viewModel.emilySpectrum)
            attach()
        } },
        modifier = modifier.testTag("immersive_emily_stage")
            .onGloballyPositioned { bounds = it.boundsInRoot() }
            .semantics { contentDescription = "沉浸舞台 ${song?.title.orEmpty()}，拖动旋转，双指缩放，双击歌单架" },
        onReset = null,
        onRelease = {
            if (lease.isCurrent) { publishBounds(null); lock(false); lease.release() }
        },
        update = { view ->
            if (!lease.isCurrent) return@AndroidView
            RenderPipelineDiagnostics.section(RenderPipelineDiagnostics.Role.EMILY_UPDATE) {
                view.pausedSessionSnapshot = viewModel::emilyPausedVisualSnapshot
                view.currentPlayerProvider = { viewModel.emilyPlayer }
                view.analysisAuthorityProvider = { viewModel.emilyAnalysisAuthority.value }
                view.presentationPreparationAllowed = { lease.isCurrent && canPrepare() }
                view.refreshAnalysisAuthority()
                view.positionSettings = { at, key -> buildPositionSettings(at, key) }
                // The service may release/recreate ExoPlayer while this View remains retained.
                view.bindPlayer(viewModel.emilyPlayer, viewModel.emilySpectrum)
                if (view.isEnabled != interactive) view.isEnabled = interactive
                view.submitTouchBounds(touchBounds.left, touchBounds.top, touchBounds.right, touchBounds.bottom)
                view.submitSong(song)
                view.refreshPositionSettings()
                view.submitLyrics(lyricJson)
                view.submitCover(song?.stableKey.orEmpty(), artworkIdentity, artwork, artworkMissing)
                if (active) view.resume()
                else if (prepareEntry) view.preparePresentation()
                else view.suspendScene()
            }
        },
    )
}

@Composable
private fun StageShelfTouchTarget(
    modifier: Modifier,
    active: Boolean,
    selected: ImmersivePlaylist?,
    selectedIndex: Int,
    count: Int,
    cardWidth: Dp,
    cardLeft: Dp,
    onLock: (Boolean) -> Unit,
    onGrab: (Long) -> Long?,
    onDrag: (Long, Float, Long) -> Unit,
    onSnap: (Long, Long?) -> Unit,
    onStep: (Int) -> Unit,
    onOpen: () -> Unit,
) {
    val lock by rememberUpdatedState(onLock)
    val grab by rememberUpdatedState(onGrab)
    val drag by rememberUpdatedState(onDrag)
    val snap by rememberUpdatedState(onSnap)
    val step by rememberUpdatedState(onStep)
    val open by rememberUpdatedState(onOpen)
    Box(modifier.testTag("immersive_shelf_drag")
        .pointerInput(active, cardWidth, cardLeft) {
            if (!active) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.isConsumed || currentEvent.changes.count { it.pressed } != 1) return@awaitEachGesture
                // Claim the rail on DOWN, before HorizontalPager can cross its drag threshold.
                val owner = grab(down.uptimeMillis) ?: return@awaitEachGesture
                lock(true)
                var dragging = false
                var cancelled = false
                var handledTap = false
                var releaseTime: Long? = null
                var totalX = 0f
                var totalY = 0f
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        // The global pinch observer owns Initial pass. Release immediately when
                        // its second pointer arrives, without consuming any part of that gesture.
                        if (event.changes.count { it.pressed } > 1 || event.changes.any { it.isConsumed }) break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            val released = change.changedToUp()
                            change.consume()
                            if (released && !cancelled && dragging) releaseTime = change.uptimeMillis
                            if (released && !cancelled && !dragging) {
                                handledTap = true
                                val frontLeft = cardLeft.toPx()
                                when {
                                    change.position.x < frontLeft -> step(-1)
                                    change.position.x > frontLeft + cardWidth.toPx() -> step(1)
                                    else -> { snap(owner, null); open() }
                                }
                            }
                            break
                        }
                        val dx = change.position.x - change.previousPosition.x
                        val dy = change.position.y - change.previousPosition.y
                        totalX += dx
                        totalY += dy
                        val wasDragging = dragging
                        if (!dragging && !cancelled) {
                            if (abs(totalY) > viewConfiguration.touchSlop && abs(totalY) > abs(totalX)) cancelled = true
                            else if (abs(totalX) > viewConfiguration.touchSlop) dragging = true
                        }
                        change.consume()
                        if (dragging) drag(owner,
                            (if (wasDragging) dx else totalX) / (size.width.coerceAtLeast(1) * 0.38f), change.uptimeMillis)
                    }
                } finally {
                    // A tap's step already owns its landing. Cancellation has no release momentum.
                    if (!handledTap) snap(owner, releaseTime)
                    lock(false)
                }
            }
        }
        .semantics {
            role = Role.Button
            if (!active) disabled()
            contentDescription = selected?.let {
                "三维歌单架，${it.sourceLabel}，左右拖动选择，点击打开${it.title}"
            } ?: "三维歌单架"
            stateDescription = "${if (count > 0) selectedIndex + 1 else 0}/$count ${selected?.key.orEmpty()} ${selected?.title.orEmpty()}"
            onClick("打开选中歌单") { if (active && selected != null) { open(); true } else false }
            customActions = listOf(
                CustomAccessibilityAction("上一张歌单") {
                    if (active && selectedIndex > 0) { step(-1); true } else false
                },
                CustomAccessibilityAction("下一张歌单") {
                    if (active && selectedIndex < count - 1) { step(1); true } else false
                },
            )
        })
}

@Composable
private fun StagePlaylistRows(
    detail: StagePlaylistDetail,
    playingKey: String?,
    reduced: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onPlay: (Int) -> Unit,
) {
    val listState = rememberLazyListState()
    // Only the centered index affects composition. Continuous depth changes stay in each graphics layer.
    val focusedIndex by remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
            layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - center) }?.index ?: 0
        }
    }
    LaunchedEffect(detail.playlist.key) {
        listState.scrollToItem(detail.songs.indexOfFirst { it.stableKey == playingKey }.coerceAtLeast(0))
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val edgeSpace = (maxHeight / 2 - 39.dp).coerceAtLeast(0.dp)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("immersive_detail_songs"),
            contentPadding = PaddingValues(horizontal = 22.dp, vertical = edgeSpace),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(detail.songs, key = { index, item -> "$index:${item.stableKey}" }) { index, item ->
                val focused = index == focusedIndex
                val isPlaying = item.stableKey == playingKey
                val light by animateFloatAsState(if (isPlaying) 1f else if (focused) .45f else 0f,
                    animationSpec = LocalSongMotion.current.color(), label = "stage_row_light")
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 76.dp).zIndex(if (focused) 1f else 0f)
                        .graphicsLayer {
                            val layout = listState.layoutInfo
                            val info = layout.visibleItemsInfo.firstOrNull { it.index == index }
                            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                            val distance = if (info != null && center > 0f)
                                ((info.offset + info.size / 2f - center) / (layout.viewportSize.height * 0.5f)).coerceIn(-1f, 1f)
                            else 0f
                            val depth = if (reduced) 0f else abs(distance)
                            transformOrigin = TransformOrigin(0.68f, 0.5f)
                            cameraDistance = 12f * density
                            scaleX = 1f - depth * 0.13f
                            scaleY = 1f - depth * 0.08f
                            rotationY = -depth * 13f
                            rotationX = if (reduced) 0f else distance * 3f
                            translationX = depth * 12.dp.toPx()
                            alpha = 1f - depth * 0.39f
                        }
                        .stageRowGlass(accent, light)
                        .semantics { stateDescription = if (isPlaying) "当前播放 · 发光高亮" else if (focused) "聚焦" else "" }
                        .clickable(onClickLabel = "播放${item.title}") { onPlay(index) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ArtworkImage(uri = item.albumArtUri, cornerRadius = 8.dp, fallbackSeed = item.stableKey,
                        modifier = Modifier.size(48.dp).testTag("immersive_detail_artwork")
                            .semantics { contentDescription = "${item.title}封面" })
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.title, color = StageInk,
                            fontWeight = if (focused || isPlaying) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = if (focused) 16.sp else 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Text("${item.displayArtist} · ${item.album.ifBlank { Song.UNKNOWN_ALBUM }}", color = StageInk.copy(alpha = if (isPlaying || focused) .88f else .72f),
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("immersive_detail_metadata"))
                    }
                    Spacer(Modifier.width(12.dp))
                    SoftLiquidIcon(SoftLiquidGlyph.PLAY, modifier = Modifier.size(if (focused) 24.dp else 18.dp),
                        tint = StageInk.copy(alpha = if (focused) 0.95f else 0.48f))
                }
            }
        }
    }
}

@Composable
private fun StagePill(text: String, onClick: () -> Unit, tag: String = "", quiet: Boolean = false, enabled: Boolean = true) {
    Box(Modifier.clip(CircleShape)
        .then(if (LocalLiquidGlassMaterialMode.current != null && !quiet) Modifier.clearLiquidGlass(
            CircleShape,
            role = com.songguomusic.app.ui.glass.UiLayerSpec.FloatingControlRole,
        )
            else Modifier.background(Color.White.copy(alpha = if (quiet) 0f else 0.065f))
                .border(0.5.dp, Color.White.copy(alpha = if (quiet) 0f else 0.16f), CircleShape))
        .clickable(enabled = enabled, onClick = onClick)
        .testTag(tag).heightIn(min = 44.dp).padding(horizontal = 13.dp), contentAlignment = Alignment.Center) {
        Text(text, color = StageInk.copy(alpha = if (enabled) 0.92f else 0.35f), fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun rememberStageArtwork(uri: String?, size: Int, active: Boolean): StageArtworkFrame {
    val context = LocalContext.current
    val prepared = preparedPlayerArtworkBitmap(uri?.let(android.net.Uri::parse))
    val retained by produceState(StageArtworkFrame(uri, prepared, uri, prepared != null || uri.isNullOrBlank()), uri, active, prepared) {
        // Keep the last complete bitmap while the next request is in flight (or fails).
        // produceState cancels an obsolete request before it can publish stale artwork.
        if (prepared != null) {
            value = StageArtworkFrame(uri, prepared, uri, true)
        } else if (uri.isNullOrBlank()) {
            value = value.copy(requestedUri = uri, resolved = true)
        } else if (active && !uri.isNullOrBlank()) {
            value = value.copy(requestedUri = uri, resolved = false)
            val loaded = loadStageArtwork(context, uri, size)
            value = if (loaded != null) StageArtworkFrame(uri, loaded, uri, true)
                else value.copy(requestedUri = uri, resolved = true)
        }
    }
    // Do not wait for a LaunchedEffect before the first GL submission after returning from the
    // player: that would present lyrics against a solid tint before the cover texture arrives.
    return prepared?.let { StageArtworkFrame(uri, it, uri, true) } ?: retained
}

private data class StageArtworkFrame(
    val bitmapUri: String?, val bitmap: Bitmap?, val requestedUri: String?, val resolved: Boolean,
)

private suspend fun loadStageArtwork(context: android.content.Context, uri: String, size: Int): Bitmap? = try {
    val result = context.imageLoader.execute(ImageRequest.Builder(context).data(ArtworkRequest(android.net.Uri.parse(uri)))
        .size(size).allowHardware(false).build())
    withContext(Dispatchers.Default) { (result as? SuccessResult)?.image?.asDrawable(context.resources)?.toBitmap() }
} catch (e: CancellationException) { throw e } catch (_: Exception) { null }

/** Load the visible covers first without changing the bounded window or library order. */
internal fun stageArtworkLoadOrder(catalog: List<ImmersivePlaylist>, center: Int): List<ImmersivePlaylist> {
    val first = (center - 3).coerceAtLeast(0)
    val window = catalog.subList(first, (center + 4).coerceAtMost(catalog.size))
    return buildList(window.size) {
        for (distance in 0..3) {
            val left = center - distance - first
            if (left in window.indices) add(window[left])
            if (distance > 0) {
                val right = center + distance - first
                if (right in window.indices) add(window[right])
            }
        }
    }
}

@Composable
private fun rememberStageCards(viewModel: ImmersiveViewModel, catalog: List<ImmersivePlaylist>, center: Int, active: Boolean, visible: Boolean): List<StageCard> {
    val context = LocalContext.current
    // StateFlow's current value is available in the first composition of a new Scene.
    val artwork by viewModel.stageArtwork.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel, catalog, center, active, visible) {
        if (!active || !visible) return@LaunchedEffect
        val window = stageArtworkLoadOrder(catalog, center)
        viewModel.retainStageArtworkWindow(window)
        window.forEach { card ->
            if (!card.artwork.isNullOrBlank()) {
                viewModel.loadStageCardArtwork(card) { loadStageArtwork(context, card.artwork, StageArtworkRequestSize) }
            }
        }
    }
    val resources = catalog.mapNotNull { stageSourceResource(it.sourceKey) }.distinct()
    val marks = remember(context, resources) {
        resources.associateWith { ContextCompat.getDrawable(context, it)?.toBitmap(72, 72) }
    }
    return remember(catalog, artwork, marks) {
        catalog.map { StageCard(it.key, it.title, it.subtitle, viewModel.matchingStageArtwork(it),
            stageSourceResource(it.sourceKey)?.let(marks::get)) }
    }
}

private fun stageSourceResource(selection: String?): Int? =
    transparentMusicSourceResource(selection)
        ?: R.drawable.immersive_plugin_mark.takeIf { selection?.startsWith("plugin:") == true }
