package com.songguomusic.app.ui.motion

import android.net.Uri
import android.os.Build
import android.view.RoundedCorner
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSavedStateRegistryOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavBackStackEntry
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** WindowInsets reports physical pixels, including display scaling. Keep each corner
 * independent and refresh after configuration changes without replacing the insets listener. */
@Composable
internal fun rememberSystemScreenCorners(): AbsoluteRoundedCornerShape {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val fallback = with(LocalDensity.current) { 32.dp.toPx() }
    fun readCorners(): AbsoluteRoundedCornerShape {
        fun radius(position: Int): CornerSize = CornerSize(
            if (Build.VERSION.SDK_INT >= 31)
                view.rootWindowInsets?.getRoundedCorner(position)?.radius?.toFloat() ?: fallback
            else fallback,
        )
        return AbsoluteRoundedCornerShape(
            topLeft = radius(RoundedCorner.POSITION_TOP_LEFT),
            topRight = radius(RoundedCorner.POSITION_TOP_RIGHT),
            bottomRight = radius(RoundedCorner.POSITION_BOTTOM_RIGHT),
            bottomLeft = radius(RoundedCorner.POSITION_BOTTOM_LEFT),
        )
    }
    var corners by remember(view, configuration, fallback) { mutableStateOf(readCorners()) }
    LaunchedEffect(view, configuration, fallback) {
        // The first composition may precede the window's initial insets dispatch.
        withFrameNanos { }
        corners = readCorners()
    }
    return corners
}

/** Public observation of one remembered body, independent of private data or route arguments. */
internal val RetainedRootBodyGenerationKey = SemanticsPropertyKey<Int>("RetainedRootBodyGeneration")

@Composable
internal fun RetainedRootBody(
    entry: NavBackStackEntry,
    stateHolder: SaveableStateHolder,
    content: @Composable () -> Unit,
) {
    // The fixed drawing producer uses the original Root entry. A covered body must not inherit the
    // current detail page's ViewModels, Lifecycle, SavedStateHandle or source ownership.
    CompositionLocalProvider(
        LocalViewModelStoreOwner provides entry,
        LocalLifecycleOwner provides entry,
        LocalSavedStateRegistryOwner provides entry,
        LocalSurfaceOwner provides entry.id,
    ) {
        // Own the registry inside the fixed content. Capturing a disposed NavHost registry
        // would preserve its object but stop saving later state changes while covered.
        stateHolder.SaveableStateProvider(entry.id) {
            val generation = remember { Any() }
            Box(Modifier.fillMaxSize().testTag("retained_root_body").semantics {
                this[RetainedRootBodyGenerationKey] = System.identityHashCode(generation)
            }) { content() }
        }
    }
}

/** Actual measured slots, including unequal-height account cards. Coordinates are list-local. */
internal data class CardSlot(val top: Float, val height: Float) {
    val center: Float get() = top + height / 2f
}

internal fun <K> cardSlots(keys: List<K>, heights: Map<K, Int>, spacing: Float): Map<K, CardSlot> {
    var top = 0f
    return keys.associateWith { key ->
        val height = (heights[key] ?: 0).toFloat()
        CardSlot(top, height).also { top += height + spacing }
    }
}

internal fun <K> movedCard(keys: List<K>, from: Int, to: Int): List<K> =
    keys.toMutableList().apply { add(to, removeAt(from)) }

/**
 * Choose between the dragged card's measured landing slots, not a neighbour's old centre.
 * The latter is unreachable at clamped list edges and reacts too late for live previews.
 * A small dead band around each midpoint prevents neighbours oscillating under a still finger.
 */
internal fun <K> cardDropIndex(
    original: List<K>,
    from: Int,
    currentTarget: Int,
    draggedCenter: Float,
    heights: Map<K, Int>,
    spacing: Float,
): Int {
    val draggedKey = original[from]
    val draggedTop = draggedCenter - (heights[draggedKey] ?: 0) / 2f
    val landingTops = original.indices.map { index ->
        cardSlots(movedCard(original, from, index), heights, spacing).getValue(draggedKey).top
    }
    var target = currentTarget
    while (true) {
        val top = landingTops[target]
        target = when {
            target < original.lastIndex &&
                draggedTop >= top + (landingTops[target + 1] - top) * 0.58f -> target + 1
            target > 0 &&
                draggedTop <= top - (top - landingTops[target - 1]) * 0.58f -> target - 1
            else -> return target
        }
    }
}

internal data class AnchoredSurfacePlacement(val offset: IntOffset, val origin: TransformOrigin)

/** Keep the panel on screen and expand from its trigger, including bottom-edge/RTL menus. */
internal fun anchoredSurfacePlacement(
    anchor: IntRect,
    window: IntSize,
    panel: IntSize,
    direction: LayoutDirection,
    margin: Int,
    bottomLimit: Int? = null,
    preferEnd: Boolean = false,
    expandToLeft: Boolean = false,
): AnchoredSurfacePlacement {
    val maxX = (window.width - panel.width - margin).coerceAtLeast(0)
    val availableBottom = bottomLimit?.coerceIn(0, window.height) ?: (window.height - margin)
    val maxY = (availableBottom - panel.height).coerceAtLeast(0)
    val minX = margin.coerceAtMost(maxX)
    val minY = margin.coerceAtMost(maxY)
    if (expandToLeft) {
        // Keep the trigger in the rightmost cell; grow along its horizontal centre line.
        val x = (anchor.right - panel.width).coerceIn(minX, maxX)
        val y = (anchor.center.y - panel.height / 2).coerceIn(minY, maxY)
        return AnchoredSurfacePlacement(IntOffset(x, y), TransformOrigin(
            if (panel.width > 0) ((anchor.center.x - x).toFloat() / panel.width).coerceIn(0f, 1f) else .5f,
            if (panel.height > 0) ((anchor.center.y - y).toFloat() / panel.height).coerceIn(0f, 1f) else .5f))
    }
    val start = if (direction == LayoutDirection.Ltr) anchor.left else anchor.right - panel.width
    val end = if (direction == LayoutDirection.Ltr) anchor.right - panel.width else anchor.left
    val candidates = if (preferEnd) listOf(end, start) else listOf(start, end)
    val x = candidates.firstOrNull { it in minX..maxX } ?: end.coerceIn(minX, maxX)
    val below = anchor.bottom
    val above = anchor.top - panel.height
    val y = when {
        bottomLimit != null -> maxY
        below in minY..maxY -> below
        above in minY..maxY -> above
        else -> (anchor.center.y - panel.height / 2).coerceIn(minY, maxY)
    }
    val origin = TransformOrigin(
        if (panel.width > 0) (anchor.center.x - x).toFloat() / panel.width else .5f,
        if (panel.height > 0) (anchor.center.y - y).toFloat() / panel.height else .5f,
    )
    return AnchoredSurfacePlacement(IntOffset(x, y), origin)
}

/** A card may replace its opener, or open beside a control which stays on screen. */
enum class SurfaceSourceRole { AUTO, REPLACE, COEXIST }

internal fun replacesSurfaceSource(role: SurfaceSourceRole, anchor: SurfaceAnchor, destination: Rect): Boolean =
    role == SurfaceSourceRole.REPLACE || (role == SurfaceSourceRole.AUTO && surfaceCoversAnchor(anchor, destination))

/** All cards share the reference surface response; kind still identifies the existing caller. */
@Suppress("UNUSED_PARAMETER")
internal fun cardSurfaceSpec(motion: SongMotionScheme, opening: Boolean,
    kind: SourceSurfaceKind = SourceSurfaceKind.PANEL): FiniteAnimationSpec<Float> =
    motion.referenceSurface(opening)

private fun boundedCardProgress(progress: Float): Float =
    if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f

private fun cardSmoothStep(progress: Float): Float {
    val p = boundedCardProgress(progress)
    return p * p * (3f - 2f * p)
}

/** The last part of a return is the source control settling, after the card body has retired. */
internal fun cardOutlineProgress(progress: Float): Float =
    cardSmoothStep((boundedCardProgress(progress) - .18f) / .82f)

internal fun cardIdentityMix(progress: Float): Float =
    cardSmoothStep((cardOutlineProgress(progress) - .02f) / .38f)

/** Only small round controls get the reference's gentle expansion. Text rows & embedded glyphs keep native size. */
internal fun cardSourceMagnification(anchor: SurfaceAnchor, progress: Float, compactLimitPx: Float): Float {
    if (anchor.embeddedIcon) return 1f
    val w = anchor.bounds.width
    val h = anchor.bounds.height
    val compactRound = w > 0f && h > 0f && max(w, h) <= compactLimitPx &&
        min(w, h) / max(w, h) >= .85f && anchor.radius >= min(w, h) * .35f
    if (!compactRound) return 1f
    val p = boundedCardProgress(progress)
    return 1f + .45f * cardSmoothStep(p / .18f) * (1f - cardOutlineProgress(p))
}

/** Same outline in either direction, with continuous size/radius and no text-axis distortion. */
internal fun cardSurfaceFrame(anchor: SurfaceAnchor, destination: Rect, progress: Float,
    radius: Float, compactLimitPx: Float): SurfaceFrame {
    val p = boundedCardProgress(progress)
    val body = cardOutlineProgress(p)
    val expansion = cardSourceMagnification(anchor, p, compactLimitPx)
    fun blend(a: Float, b: Float, amount: Float) = a + (b - a) * amount
    val width = blend(anchor.bounds.width * expansion, destination.width, body)
    val height = blend(anchor.bounds.height * expansion, destination.height, body)
    val center = Offset(blend(anchor.center.x, destination.center.x, p),
        blend(anchor.center.y, destination.center.y, p))
    val halfBounds = Offset(width / 2f, height / 2f)
    val bounds = Rect(center - halfBounds, center + halfBounds)
    val scale = max(width / destination.width.coerceAtLeast(1f),
        height / destination.height.coerceAtLeast(1f)).coerceAtLeast(.001f)
    val localCenter = Offset(destination.width / 2f, destination.height / 2f)
    val localHalf = Offset(width / scale / 2f, height / scale / 2f)
    val shortSide = min(width, height)
    val maxCorner = if (anchor.embeddedIcon) shortSide * .34f else shortSide / 2f
    val startRadius = if (anchor.embeddedIcon) min(anchor.bounds.width, anchor.bounds.height) * .32f
        else anchor.radius * expansion
    val movingRadius = blend(startRadius, radius, body).coerceIn(0f, maxCorner)
    return SurfaceFrame(bounds, scale, Rect(localCenter - localHalf, localCenter + localHalf), movingRadius / scale)
}

internal val LocalSurfaceOwner = staticCompositionLocalOf<String?> { null }
internal data class PageMenuSnapshot(val owner: String, val layer: GraphicsLayer, val screenPosition: Offset) {
    val painted = kotlinx.coroutines.CompletableDeferred<Unit>()
    // Ordinary popup handoffs remain visible. An inline dialog first prepares its
    // dependency without displaying a second copy of its translucent scene.
    var presented by mutableStateOf(true)
    internal val preparationPaint = Paint().apply { alpha = 0f }
}

/** Move a popup's last painted frame into its owning page before navigating above that page.
 * A Popup window would otherwise stay above the new page instead of being covered by it. */
@Composable
internal fun PageMenuUnderlay(owner: String?) {
    val source = LocalSurfaceSource.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    Canvas(Modifier.fillMaxSize().zIndex(20f).onGloballyPositioned { origin = it.localToScreen(Offset.Zero) }) {
        // Keep this draw node mounted before a click. Creating it during Popup dismissal leaves
        // one frame without either window on devices with independent window render scheduling.
        val selected = source.pageMenuFor(owner)
        selected?.let { snapshot ->
            val offset = snapshot.screenPosition - origin
            translate(offset.x, offset.y) {
                if (snapshot.presented) drawLayer(snapshot.layer)
                else {
                    drawContext.canvas.saveLayer(Rect(Offset.Zero, size), snapshot.preparationPaint)
                    drawLayer(snapshot.layer)
                    drawContext.canvas.restore()
                }
            }
            snapshot.painted.complete(Unit)
        }
    }
}

/** NavHost callback whose transition is being selected. */
internal enum class NavigationTransitionSlot {
    ENTER,
    EXIT,
    POP_ENTER,
    POP_EXIT,
}

internal enum class NavigationMotionKind(
    /** Whether the foreground page itself changes opacity. Underlay dimming is independent. */
    val changesForegroundAlpha: Boolean,
    val movesWholePage: Boolean,
) {
    PLAYER_VERTICAL_ENTER(changesForegroundAlpha = false, movesWholePage = true),
    PLAYER_VERTICAL_EXIT(changesForegroundAlpha = false, movesWholePage = true),
    UNDERLAY_REVEAL(changesForegroundAlpha = false, movesWholePage = true),
    UNDERLAY_RETREAT(changesForegroundAlpha = false, movesWholePage = true),
    NO_TRANSITION(changesForegroundAlpha = false, movesWholePage = false),
    STANDARD_FORWARD(changesForegroundAlpha = false, movesWholePage = true),
    STANDARD_BACK(changesForegroundAlpha = false, movesWholePage = true),
}

/**
 * Chooses the visual treatment for one of NavHost's four transition callbacks.
 *
 * [initialRoute] and [targetRoute] deliberately stay as route strings so this policy does not
 * depend on the navigation runtime. [playerRoute] is supplied by the caller to avoid duplicating
 * the app's route constant.
 */
internal fun navigationMotionKind(
    slot: NavigationTransitionSlot,
    initialRoute: String?,
    targetRoute: String?,
    playerRoute: String,
    spatialMotionEnabled: Boolean,
): NavigationMotionKind {
    if (!spatialMotionEnabled) return NavigationMotionKind.NO_TRANSITION

    val enteringPlayer = targetRoute == playerRoute
    val leavingPlayerOnPop = initialRoute == playerRoute

    return when (slot) {
        NavigationTransitionSlot.ENTER -> if (enteringPlayer) {
            NavigationMotionKind.PLAYER_VERTICAL_ENTER
        } else NavigationMotionKind.STANDARD_FORWARD

        NavigationTransitionSlot.EXIT -> if (enteringPlayer) NavigationMotionKind.NO_TRANSITION
            else NavigationMotionKind.UNDERLAY_RETREAT

        NavigationTransitionSlot.POP_ENTER -> if (leavingPlayerOnPop) {
            NavigationMotionKind.NO_TRANSITION
        } else NavigationMotionKind.UNDERLAY_REVEAL

        NavigationTransitionSlot.POP_EXIT -> if (leavingPlayerOnPop) {
            NavigationMotionKind.PLAYER_VERTICAL_EXIT
        } else NavigationMotionKind.STANDARD_BACK
    }
}

/** Retained Root keeps its pager state, but only the visible active Root may own user input. */
internal fun rootPagerUserInputEnabled(
    rootInputActive: Boolean,
    homeSearch: Boolean,
    accounts: Boolean,
    librarySearch: Boolean,
    immersiveInteraction: Boolean,
): Boolean = rootInputActive && !homeSearch && !accounts && !librarySearch && !immersiveInteraction

/** Lifecycle boundary for the retained pager; never moves its page or offset. */
internal suspend fun releaseCoveredRootScroll(
    state: ScrollableState,
    rootInputActive: Boolean,
) {
    if (!rootInputActive) state.stopScroll(MutatePriority.PreventUserInput)
}

/**
 * Owns only Root's asynchronous page commands, on the UI thread. Native Pager keeps all physics.
 * A newer valid destination, including the current page, replaces the previous command.
 */
internal class RootPagerPageRequestCoordinator {
    private class Request(val generation: Long, val dockTarget: Int?) {
        lateinit var job: Job
        var animationStarted = false
    }

    private var generation = 0L
    private var active: Request? = null

    val dockTarget: Int?
        get() = active?.takeIf { it.generation == generation && it.animationStarted }?.dockTarget

    fun request(
        scope: CoroutineScope,
        page: Int,
        owner: String?,
        isCurrentOwner: (String) -> Boolean,
        isCurrent: () -> Boolean,
        fromDock: Boolean = false,
        animate: suspend (Int) -> Unit,
    ): Job? {
        // An invalid request is not a newer accepted intent and must not revoke the current one.
        if (page < 0 || owner == null || !scope.isActive || !isCurrentOwner(owner) || !isCurrent()) return null
        interrupt()
        val request = Request(generation, page.takeIf { fromDock })
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (active !== request || generation != request.generation ||
                !isCurrentOwner(owner) || !isCurrent()
            ) return@launch
            request.animationStarted = true
            animate(page)
        }
        request.job = job
        active = request
        job.invokeOnCompletion {
            // Finishing an obsolete command must not detach a newer request's cancellation hook.
            if (active === request) active = null
        }
        // Register ownership before execution, including with an immediate dispatcher/no-op body.
        job.start()
        return job
    }

    /**
     * Fence queued work on DOWN. Do not cancel a running busy native mutation before Scrollable
     * reads its busy state: it uses that state to start dragging immediately. Its new UserInput
     * mutation will cancel the old page animation, preserving hold/reverse and native UP snap.
     * The caller samples pagerBusyAtDown before invoking this method.
     */
    fun onUserInput(pagerBusyAtDown: Boolean) {
        generation++
        val request = active ?: return
        if (!pagerBusyAtDown || !request.animationStarted) {
            active = null
            request.job.cancel()
        }
    }

    /** Root cover, owner replacement and disposal revoke both queued and running commands. */
    fun interrupt() {
        generation++
        val previous = active
        active = null
        previous?.job?.cancel()
    }
}

/** Physical, screen-space footprint. It belongs to the control, not the last finger position. */
internal data class SurfaceAnchor(
    val bounds: Rect,
    val radius: Float,
    val visual: SurfaceVisual? = null,
    val artworkOnly: Boolean = false,
    val visibleBounds: Rect? = null,
    // A panel-to-panel transfer starts at an already painted non-circular outline.
    val continuousPanel: Boolean = false,
    val artworkUri: Uri? = null,
    // A glyph in an existing surface has no glass of its own to carry into a menu.
    val embeddedIcon: Boolean = false,
) {
    val center: Offset get() = bounds.center
}

internal fun LayoutCoordinates.visibleSurfaceAnchor(radiusPx: Float, artworkOnly: Boolean = false): SurfaceAnchor? {
    if (!isAttached || size.width <= 0 || size.height <= 0) return null
    val visible = boundsInWindow()
    if (visible.width * visible.height < size.width.toFloat() * size.height * .2f) return null
    val top = localToScreen(Offset.Zero)
    val end = localToScreen(Offset(size.width.toFloat(), size.height.toFloat()))
    if (!top.x.isFinite() || !top.y.isFinite() || !end.x.isFinite() || !end.y.isFinite()) return null
    val bounds = Rect(top, end)
    if (bounds.width <= 0f || bounds.height <= 0f) return null
    val visibleScreen = if (artworkOnly) visible.translate(top - localToWindow(Offset.Zero)) else null
    return SurfaceAnchor(bounds, radiusPx.coerceIn(0f, min(bounds.width, bounds.height) / 2f),
        artworkOnly = artworkOnly, visibleBounds = visibleScreen)
}

internal data class SurfaceFrame(val bounds: Rect, val scale: Float, val localClip: Rect, val localRadius: Float)

/** Shared identity is appropriate only when the arriving surface actually replaces its opener. */
internal fun surfaceCoversAnchor(anchor: SurfaceAnchor, destination: Rect): Boolean {
    val overlap = anchor.bounds.intersect(destination)
    val area = max(0f, overlap.width) * max(0f, overlap.height)
    return area >= anchor.bounds.width * anchor.bounds.height * .98f
}

/** Coexisting controls stay put; their panel unfolds inside its own nearest edge. */
internal fun surfaceMotionAnchor(anchor: SurfaceAnchor, destination: Rect): SurfaceAnchor {
    if (surfaceCoversAnchor(anchor, destination)) return anchor
    val w = min(anchor.bounds.width, destination.width)
    val h = min(anchor.bounds.height, destination.height)
    val x = anchor.center.x.coerceIn(destination.left + w / 2, destination.right - w / 2)
    val y = anchor.center.y.coerceIn(destination.top + h / 2, destination.bottom - h / 2)
    return SurfaceAnchor(Rect(x - w / 2, y - h / 2, x + w / 2, y + h / 2),
        min(anchor.radius, min(w, h) / 2))
}

/** Morph the outline with one uniform content scale; never squeeze glyphs independently in X/Y. */
internal fun surfaceFrame(anchor: SurfaceAnchor, destination: Rect, progress: Float, radius: Float): SurfaceFrame {
    val p = progress.coerceIn(0f, 1f)
    fun blend(a: Float, b: Float) = a + (b - a) * p
    val rawLeft = blend(anchor.bounds.left, destination.left)
    val rawTop = blend(anchor.bounds.top, destination.top)
    val rawRight = blend(anchor.bounds.right, destination.right)
    val rawBottom = blend(anchor.bounds.bottom, destination.bottom)
    val bounds = Rect(rawLeft, rawTop, max(rawLeft, rawRight), max(rawTop, rawBottom))
    val scale = max(bounds.width / destination.width.coerceAtLeast(1f),
        bounds.height / destination.height.coerceAtLeast(1f)).coerceAtLeast(.001f)
    val center = Offset(destination.width / 2f, destination.height / 2f)
    val half = Offset(bounds.width / scale / 2f, bounds.height / scale / 2f)
    val shortSide = min(bounds.width, bounds.height).coerceAtLeast(0f)
    val startRadius = if (anchor.embeddedIcon) min(anchor.bounds.width.coerceAtLeast(0f), anchor.bounds.height.coerceAtLeast(0f)) * .32f else anchor.radius.coerceAtLeast(0f)
    val maxCorner = (if (anchor.embeddedIcon) shortSide * (.34f + .16f * p) else shortSide / 2f).coerceAtLeast(0f)
    val movingRadius = blend(startRadius, radius.coerceAtLeast(0f)).coerceIn(0f, maxCorner)
    return SurfaceFrame(bounds, scale, Rect(center - half, center + half), movingRadius / scale)
}

internal class SurfaceFrameShape(private val frame: SurfaceFrame) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(frame.localClip, CornerRadius(frame.localRadius)))
}

/** Samples the painted item, so a clamped finger or external scroll cannot add a false fling. */
internal class ReorderReleaseMotion {
    private var extent = 0.0
    private var top = 0.0
    private var time = 0L
    private var speed = 0.0

    fun begin(top: Float, itemExtent: Float, timeMillis: Long) {
        extent = if (top.isFinite() && itemExtent.isFinite() && itemExtent > 0f && timeMillis >= 0L)
            itemExtent.toDouble() else 0.0
        this.top = if (top.isFinite()) top.toDouble() else 0.0
        time = timeMillis
        speed = 0.0
    }

    fun sample(top: Float, timeMillis: Long) {
        if (extent <= 0.0 || !top.isFinite() || timeMillis <= time) return
        val elapsed = timeMillis.toDouble() - time.toDouble()
        val limit = 8.0 * extent
        val instantaneous = ((top.toDouble() - this.top) * 1000.0 / elapsed).coerceIn(-limit, limit)
        speed = if (elapsed > 100.0) instantaneous else speed * .25 + instantaneous * .75
        this.top = top.toDouble()
        time = timeMillis
    }

    fun velocity(timeMillis: Long, cancelled: Boolean, spatialMotionEnabled: Boolean): Float =
        if (cancelled || !spatialMotionEnabled || extent <= 0.0 || timeMillis < time ||
            timeMillis.toDouble() - time.toDouble() > 100.0) 0f else finiteReorderFloat(speed)
}

private fun finiteReorderFloat(value: Double): Float = if (!value.isFinite()) 0f else
    value.coerceIn(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble()).toFloat()

/** Only a fresh handoff from real px/s needs system-clock conversion; animation velocity does not. */
internal fun reorderAnimationVelocity(
    paintedVelocity: Float,
    systemDurationScale: Float,
    spatialMotionEnabled: Boolean,
): Float = if (!spatialMotionEnabled || !paintedVelocity.isFinite() ||
    !systemDurationScale.isFinite() || systemDurationScale <= 0f) 0f else
    finiteReorderFloat(paintedVelocity.toDouble() * systemDurationScale.toDouble())

/** Repository acknowledgement can arrive while the finite landing is still running. */
internal suspend fun settleReorderPosition(
    position: Animatable<Float, AnimationVector1D>,
    target: Float,
    motion: SongMotionScheme,
    initialVelocity: Float,
    completedEpoch: Any?,
    latestSettled: State<(Any?) -> Unit>,
) {
    if (!motion.spatialMotionEnabled) position.snapTo(target) else
        position.animateTo(target, motion.surface(0.5f), initialVelocity = initialVelocity)
    if (completedEpoch != null) latestSettled.value(completedEpoch)
}

/** Native CANCEL is an already-consumed synthetic release. Classify before claiming our own UP. */
internal fun consumeReorderRelease(change: PointerInputChange): Boolean {
    val completed = change.changedToUp()
    change.consume()
    return completed
}

/** Old animation completion must not remove a newly caught gesture, even at the same position. */
internal class ReorderSessionOwner {
    private var current: Any? = null
    fun begin(): Any = Any().also { current = it }
    fun finish(epoch: Any): Boolean = if (current === epoch) {
        current = null
        true
    } else false
    fun clear() { current = null }
}

/** A released visual can be caught only after its order corresponds to the current real keys. */
internal fun <K> reorderCatchIndex(expected: List<K>, current: List<K>, heldKey: K): Int? {
    if (expected != current || current.count { it == heldKey } != 1) return null
    return current.indexOf(heldKey).takeIf { it >= 0 }
}

internal fun reorderCatchHit(pointer: Float, top: Float, extent: Float): Boolean =
    pointer.isFinite() && top.isFinite() && extent.isFinite() && extent > 0f &&
        pointer >= top - extent * .01f && pointer <= top + extent * 1.01f

internal data class ReorderCommit(val from: Int, val to: Int)

/** Indices belong to this gesture's real key snapshot, never to a previous release or new order. */
internal fun <K> reorderCommit(snapshot: List<K>, current: List<K>, from: Int, to: Int): ReorderCommit? =
    if (snapshot == current && from in current.indices && to in current.indices && from != to)
        ReorderCommit(from, to) else null

/** Only presentation strings are retained; playback actions and semantics keep the live song. */
internal data class PlaybackMetadataValue(val songKey: String?, val title: String, val artist: String)

/** At most two native-size labels are drawn, with one conflated pending target. */
@Stable
internal class PlaybackMetadataState(initial: PlaybackMetadataValue) {
    var current by mutableStateOf(initial)
        private set
    var outgoing by mutableStateOf<PlaybackMetadataValue?>(null)
        private set
    private var pending: PlaybackMetadataValue? = null
    val progress = Animatable(1f)

    fun offer(value: PlaybackMetadataValue) {
        if (value.songKey == current.songKey) {
            // Metadata corrections, resolved quality and same-song refreshes are not skips.
            current = value
            pending = null
        } else pending = value
    }

    fun beginNext(animate: Boolean): Boolean {
        val target = pending ?: return false
        pending = null
        val animateChange = animate && current.songKey != null && target.songKey != null
        outgoing = current.takeIf { animateChange }
        current = target
        return animateChange
    }

    fun finish() { outgoing = null }
}

/** Title and artist share the artwork/color optical duration, without another cover fade. */
@Composable
internal fun rememberPlaybackMetadata(
    value: PlaybackMetadataValue,
    animationAllowed: Boolean = true,
): PlaybackMetadataState {
    val motion = LocalSongMotion.current
    val state = remember { PlaybackMetadataState(value) }
    val wake = remember { Channel<Unit>(Channel.CONFLATED) }
    val currentMotion by rememberUpdatedState(motion)
    val currentAllowed by rememberUpdatedState(animationAllowed)
    SideEffect {
        state.offer(value)
        wake.trySend(Unit)
    }
    DisposableEffect(wake) { onDispose { wake.close() } }
    LaunchedEffect(state, wake) {
        // Finish the visible pair before adopting the newest pending strings. Rapid skipping
        // cannot stack translucent labels or restart an already blended label from opacity 1.
        for (ignored in wake) {
            while (state.beginNext(currentAllowed && currentMotion.animationsEnabled)) {
                state.progress.snapTo(0f)
                coroutineScope {
                    val complete = CompletableDeferred<Unit>()
                    val policy = launch {
                        snapshotFlow { currentMotion to currentAllowed }.collectLatest { (scheme, allowed) ->
                            if (allowed) state.progress.animateTo(1f, scheme.color())
                            else state.progress.snapTo(1f)
                            complete.complete(Unit)
                        }
                    }
                    try { complete.await() } finally { policy.cancel() }
                }
                state.finish()
            }
        }
    }
    return state
}

internal const val ListeningCardSourceKey = "card-page:listening"
internal const val LibraryCardSourceKey = "card-page:library"
internal const val SettingsCardSourceKey = "card-page:settings"
internal fun dailyCardSourceKey(source: String, collection: String = "DAILY"): String =
    if (source == "NETEASE" && collection == "RADAR") "card-page:daily:$source:RADAR"
    else "card-page:daily:$source"
internal fun playlistCardSourceKey(source: String, id: String): String = "card-page:playlist:$source:$id"
internal fun playlistArtworkSourceKey(cardKey: String): String = "$cardKey:artwork"

/** The clicked card belongs to this back-stack entry, not to a later touch in its child. */
internal data class CardPageOpener(
    val sourceKey: String,
    val entryAnchor: SurfaceAnchor?,
    val artworkAnchor: SurfaceAnchor? = null,
)

/** Reuse the page-level source contour, identity handoff and seekable native Back return. */
@Composable
internal fun AnimatedVisibilityScope.cardPageMotion(
    opener: CardPageOpener,
    returning: Boolean,
    liquidCardGeometry: Boolean = false,
    onProgressProviderChanged: ((() -> Float)?) -> Unit = {},
    artworkEntry: AlbumCoverEntry? = null,
    returnTarget: () -> SurfaceAnchor?,
): Modifier = immersivePageMotion(
    origin = opener.entryAnchor?.center,
    entryAnchor = opener.entryAnchor,
    returning = returning,
    nativeEntryIdentity = true,
    nativeReturnIdentity = true,
    preserveEntryPoseOnReturn = artworkEntry == null,
    liquidCardGeometry = liquidCardGeometry,
    interpolateDisplayCorners = opener.sourceKey == ListeningCardSourceKey,
    artworkEntry = artworkEntry,
    onProgressProviderChanged = onProgressProviderChanged,
    returnTarget = returnTarget,
)

/** A real card becomes a full page without stretching its native text or losing its source radius. */
internal fun liquidCardPageFrame(anchor: SurfaceAnchor, destination: Rect, progress: Float,
    targetRadius: Float): SurfaceFrame {
    val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
    val bounds = ReferenceCardMorphGeometry(anchor.bounds, destination,
        anchor.center.y >= destination.center.y, anchor.center.x >= destination.center.x).surfaceAt(p)
    val center = Offset(destination.width / 2f, destination.height / 2f)
    val half = Offset(bounds.width / 2f, bounds.height / 2f)
    val phase = referenceCardSmoothPhase(p)
    val radius = (anchor.radius + (targetRadius - anchor.radius) * phase)
        .coerceIn(0f, bounds.size.minDimension / 2f)
    return SurfaceFrame(bounds, 1f, Rect(center - half, center + half), radius)
}

/** Carry the listening card's live radius into all four physical display corners. */
internal class ListeningCardPageShape(
    private val clip: Rect,
    private val sourceRadius: Float,
    private val displayCorners: AbsoluteRoundedCornerShape,
    private val progress: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(roundRect(size, density))

    fun roundRect(size: Size, density: Density): RoundRect {
        val phase = referenceCardSmoothPhase(progress)
        val limit = clip.size.minDimension / 2f
        fun radius(target: CornerSize): CornerRadius {
            val end = target.toPx(size, density)
            return CornerRadius((sourceRadius + (end - sourceRadius) * phase).coerceIn(0f, limit))
        }
        // AbsoluteRoundedCornerShape exposes these in physical order, including in RTL.
        return RoundRect(clip.left, clip.top, clip.right, clip.bottom,
            radius(displayCorners.topStart), radius(displayCorners.topEnd),
            radius(displayCorners.bottomEnd), radius(displayCorners.bottomStart))
    }
}
