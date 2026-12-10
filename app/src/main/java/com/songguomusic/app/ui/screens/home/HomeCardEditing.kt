package com.songguomusic.app.ui.screens.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.songguomusic.app.data.prefs.HomeModule
import com.songguomusic.app.ui.components.ClearGlassInk
import com.songguomusic.app.ui.components.LocalCoverBackdrop
import com.songguomusic.app.ui.components.LocalGlassBackgroundBackdrop
import com.songguomusic.app.ui.components.PageCardMetrics
import com.songguomusic.app.ui.components.PageHeaderMetrics
import com.songguomusic.app.ui.components.clearLiquidGlass
import com.songguomusic.app.ui.components.onboardingAnchor
import com.songguomusic.app.ui.glass.GlassRenderRole
import com.songguomusic.app.ui.motion.LocalSongMotion
import com.songguomusic.app.ui.theme.SongText as Text
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlinx.coroutines.isActive

private val HomeEditActionShape = RoundedCornerShape(24.dp)
private val HomeEditControlGap = 6.dp
private val HomeTrayTargetWash = Color(0xFFC94135)
private val HomeTrayTargetRim = Color(0xFFFF685E)
private val HomeTrayTargetInk = Color(0xFFFF9186)

private val HomeTrayGlyph = ImageVector.Builder(
    name = "PlaylistShelf",
    defaultWidth = 34.dp,
    defaultHeight = 22.dp,
    viewportWidth = 34f,
    viewportHeight = 22f,
).path(
    stroke = SolidColor(Color.Black),
    strokeLineWidth = 1.65f,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round,
) {
    moveTo(5.1f, 19.3f)
    verticalLineTo(5.9f)
    quadTo(5.1f, 4.7f, 6.3f, 4.7f)
    horizontalLineTo(9.1f)
    quadTo(10.3f, 4.7f, 10.3f, 5.9f)
    verticalLineTo(19.3f)
    close()
    moveTo(5.1f, 9.1f)
    horizontalLineTo(10.3f)

    moveTo(13.4f, 19.3f)
    verticalLineTo(3.9f)
    quadTo(13.4f, 2.7f, 14.6f, 2.7f)
    horizontalLineTo(17.6f)
    quadTo(18.8f, 2.7f, 18.8f, 3.9f)
    verticalLineTo(19.3f)
    close()
    moveTo(13.4f, 7.2f)
    horizontalLineTo(18.8f)

    moveTo(25.6f, 19.3f)
    lineTo(21.7f, 7.2f)
    quadTo(21.3f, 6f, 22.5f, 5.6f)
    lineTo(24.7f, 4.9f)
    quadTo(25.9f, 4.5f, 26.3f, 5.7f)
    lineTo(30.7f, 19.3f)
    close()
    moveTo(22.5f, 9.8f)
    lineTo(27.1f, 8.3f)

    moveTo(2.1f, 19.3f)
    horizontalLineTo(31.9f)
}.build()

internal fun HomeModule.title(): String = when (this) {
    HomeModule.NETEASE_DAILY -> "网易云每日推荐"
    HomeModule.NETEASE_RADAR -> "私人雷达"
    HomeModule.QQ_DAILY -> "QQ 每日推荐"
    HomeModule.KUGOU_DAILY -> "酷狗每日推荐"
    HomeModule.PLUGIN_RECOMMENDATIONS -> "插件推荐"
    HomeModule.WEEKLY_LISTENING -> "聆听墙"
    HomeModule.LISTENING_CURVE -> "聆听曲线"
    HomeModule.NETEASE_LISTEN_STATS -> "听歌足迹"
    HomeModule.IMMERSIVE -> "沉浸 · Enjoy"
    HomeModule.RECENT_PLAYBACK -> "最近播放"
}

@Composable
internal fun HomeTrayDropSlot(module: HomeModule) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (module == HomeModule.WEEKLY_LISTENING ||
        module == HomeModule.LISTENING_CURVE || module == HomeModule.NETEASE_LISTEN_STATS) 28.dp else 22.dp)
    Box(
        // Leave the rim visible even when the held card sits directly over its slot.
        Modifier.fillMaxSize().padding(horizontal = (PageCardMetrics.HorizontalPadding - 4.dp).coerceAtLeast(0.dp))
            .drawWithCache {
                val outline = shape.createOutline(size, layoutDirection, this)
                val film = Brush.verticalGradient(listOf(
                    lerp(colors.surface, Color.White, .68f).copy(alpha = .22f),
                    lerp(colors.surface, Color.White, .46f).copy(alpha = .09f),
                ))
                val rim = Brush.verticalGradient(listOf(
                    Color.White.copy(alpha = .86f), Color.White.copy(alpha = .49f), Color.White.copy(alpha = .67f),
                ))
                val contrast = Stroke(1.8.dp.toPx())
                val hairline = Stroke(.95.dp.toPx())
                onDrawBehind {
                    drawOutline(outline, film)
                    drawOutline(outline, Color(0xFF263641).copy(alpha = .23f), style = contrast)
                    drawOutline(outline, rim, style = hairline)
                }
            }
            .testTag("home_tray_drop_slot_${module.id}"),
    ) {
        Row(
            Modifier.align(Alignment.TopCenter).padding(start = 8.dp, end = 8.dp, top = 7.dp)
                .background(colors.surface.copy(alpha = .79f), CircleShape)
                .border(.65.dp, Color.White.copy(alpha = .40f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(13.dp))
            Text("松手放回${module.title()}", style = MaterialTheme.typography.labelMedium,
                color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun HomeModuleFrame(
    module: HomeModule,
    editing: Boolean,
    onRemove: () -> Unit,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
    onContentPositioned: ((LayoutCoordinates) -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val title = module.title()
    val anchorModifier = if (moveUp == null) {
        Modifier.onboardingAnchor("home_card")
    } else Modifier
    Box(modifier.fillMaxWidth().then(anchorModifier).testTag("home_module_${module.id}")
        .then(if (editing) Modifier.semantics {
            customActions = buildList {
                add(CustomAccessibilityAction("将${title}移入收纳箱") { onRemove(); true })
                moveUp?.let { move -> add(CustomAccessibilityAction("上移$title") { move(); true }) }
                moveDown?.let { move -> add(CustomAccessibilityAction("下移$title") { move(); true }) }
            }
        } else Modifier)) {
        val body = if (editing) Modifier.testTag("home_module_content_${module.id}")
            .semantics { contentDescription = title } else Modifier
        Box(if (onContentPositioned != null) body.onGloballyPositioned(onContentPositioned) else body) {
            Box(if (editing) Modifier.clearAndSetSemantics { } else Modifier) { content() }
            if (editing) {
                // Guard card actions in the editor while leaving vertical swipes to the page.
                Box(Modifier.matchParentSize().pointerInput(Unit) {
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                })
            }
        }
    }
}

@Composable
internal fun BoxScope.HomeEditToolbar(
    progress: Float,
    trayTargeted: Boolean,
    onTrayPositioned: (LayoutCoordinates) -> Unit,
    onAdd: () -> Unit,
    onDone: () -> Unit,
    interactive: Boolean = progress > 0f,
) {
    val p = progress.coerceIn(0f, 1.22f)
    if (p == 0f && !interactive) return
    val controlsAlpha = editPhase(p, .87f, 1f)
    val shellAlpha = editPhase(p, 0f, .28f) * (1f - controlsAlpha)
    val iconAlpha = editPhase(p, .20f, .80f)
    val iconTravel = 12.dp * (1f - editPhase(p, .24f, .94f))
    val rebound = (p - 1f).coerceAtLeast(0f)

    BoxWithConstraints(
        modifier = Modifier.align(Alignment.TopCenter).zIndex(1f).fillMaxWidth().statusBarsPadding()
            .padding(horizontal = PageCardMetrics.HorizontalPadding).padding(top = 8.dp)
            .height(PageHeaderMetrics.TouchSize)
            .then(if (interactive) Modifier.testTag("home_edit_toolbar") else Modifier),
    ) {
        val doneWidth = minOf(PageHeaderMetrics.TouchSize, maxWidth * .5f)
        val gap = minOf(HomeEditControlGap, maxWidth * .08f)
        val trayWidth = maxWidth - doneWidth - gap
        CompositionLocalProvider(LocalGlassBackgroundBackdrop provides LocalCoverBackdrop.current) {
            if (shellAlpha > 0f) {
                val contour = HomeEditCapsuleShape(p, doneWidth, gap)
                Box(Modifier.matchParentSize().graphicsLayer { alpha = shellAlpha }
                    .clipToEditContour(contour).clearLiquidGlass(contour, role = GlassRenderRole.CONTROL))
            }
            HomeEditIconButton(HomeTrayGlyph, "打开收纳箱", "home_edit_add", onAdd,
                modifier = Modifier.align(AbsoluteAlignment.CenterLeft).onGloballyPositioned(onTrayPositioned),
                touchWidth = trayWidth, surfaceAlpha = controlsAlpha, iconAlpha = iconAlpha, iconTravel = iconTravel,
                rebound = rebound, interactive = interactive, targeted = trayTargeted)
            HomeEditIconButton(Icons.Rounded.Check, "完成", "home_edit_done", onDone,
                modifier = Modifier.align(AbsoluteAlignment.CenterRight), touchWidth = doneWidth, surfaceAlpha = controlsAlpha,
                iconAlpha = iconAlpha, iconTravel = -iconTravel, rebound = rebound, interactive = interactive)
        }
    }
}

// The optical carrier can draw its rounded bounding box even when the mask has two lobes.
private fun Modifier.clipToEditContour(shape: Shape): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val path = when (outline) {
        is Outline.Generic -> outline.path
        is Outline.Rounded -> Path().apply { addRoundRect(outline.roundRect) }
        is Outline.Rectangle -> Path().apply { addRect(outline.rect) }
    }
    val stroke = Stroke(.8.dp.toPx())
    onDrawWithContent {
        clipPath(path) { this@onDrawWithContent.drawContent() }
        drawOutline(outline, Color.White.copy(alpha = .24f), style = stroke)
    }
}

private fun editPhase(progress: Float, start: Float, end: Float): Float {
    val fraction = ((progress - start) / (end - start)).coerceIn(0f, 1f)
    return fraction * fraction * (3f - 2f * fraction)
}

private data class HomeEditCapsuleShape(val progress: Float, val doneWidth: Dp, val gap: Dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val inset = with(density) { PageHeaderMetrics.ButtonSurfaceInset.toPx() }
        val radius = (size.height / 2f - inset).coerceAtLeast(0f)
        val centerY = size.height / 2f
        val close = editPhase(progress, .76f, .87f)
        val outerLeft = inset * close
        val outerRight = size.width - outerLeft
        if (radius <= 0f || outerRight <= outerLeft) return Outline.Rectangle(Rect(0f, 0f, size.width, size.height))
        fun lobe(start: Float, end: Float): RoundRect {
            val corner = minOf((end - start) / 2f, radius).coerceAtLeast(0f)
            return RoundRect(Rect(start, centerY - radius, end, centerY + radius), CornerRadius(corner))
        }
        if (progress <= .14f) return Outline.Rounded(lobe(outerLeft, outerRight))

        val neck = editPhase(progress, .14f, .54f)
        val retreat = editPhase(progress, .37f, .87f)
        val doneStart = size.width - with(density) { doneWidth.toPx() }
        val settledLeft = (doneStart - with(density) { gap.toPx() } - inset).coerceIn(outerLeft, outerRight)
        val settledRight = (doneStart + inset).coerceIn(outerLeft, outerRight)
        val split = (settledLeft + settledRight) * .5f
        val overlap = radius * (1f - neck)
        val leftEnd = minOf(split + overlap, outerRight) * (1f - retreat) + settledLeft * retreat
        val rightStart = maxOf(split - overlap, outerLeft) * (1f - retreat) + settledRight * retreat
        val neckRadius = radius * .57f * editPhase(progress, .14f, .29f) * (1f - editPhase(progress, .40f, .67f))
        val leftWidth = leftEnd - outerLeft
        val rightWidth = outerRight - rightStart

        // One contour supplies backdrops, clipping and rim. Away from the neck the original
        // rounded controls can be described exactly, without tracing or an extra glass pass.
        if (neckRadius < .02f || rightStart - leftEnd >= neckRadius * 2f || minOf(leftWidth, rightWidth) < radius * 2f) {
            val left = Path().apply { if (leftWidth > 0f) addRoundRect(lobe(outerLeft, leftEnd)) }
            val right = Path().apply { if (rightWidth > 0f) addRoundRect(lobe(rightStart, outerRight)) }
            if (rightStart < leftEnd) return Outline.Generic(Path.combine(PathOperation.Union, left, right))
            return Outline.Generic(left.apply { addPath(right) })
        }

        // Blend the two rounded end fields near the join. As the field closes it pinches into
        // two loops, so the rim travels with the neck instead of jumping to a second drawing.
        val steps = ceil((outerRight - outerLeft) / with(density) { .85.dp.toPx() }.coerceAtLeast(1f)).toInt()
        val xs = FloatArray(steps + 1)
        val ys = FloatArray(steps + 1)
        val path = Path()
        var count = 0
        fun finishLobe() {
            if (count == 0) return
            path.moveTo(xs[0], centerY - ys[0])
            for (i in 1 until count) path.lineTo(xs[i], centerY - ys[i])
            for (i in count - 1 downTo 0) path.lineTo(xs[i], centerY + ys[i])
            path.close()
            count = 0
        }
        for (step in 0..steps) {
            val x = if (step == steps) outerRight else outerLeft + (outerRight - outerLeft) * step / steps
            val dxLeft = (x - x.coerceIn(outerLeft + radius, leftEnd - radius)).let { it * it }
            val dxRight = (x - x.coerceIn(rightStart + radius, outerRight - radius)).let { it * it }
            val halfHeight = when {
                x <= rightStart - neckRadius -> sqrt(radius * radius - dxLeft)
                x >= leftEnd + neckRadius -> sqrt(radius * radius - dxRight)
                else -> {
                    fun distance(y: Float): Float {
                        val left = sqrt(dxLeft + y * y) - radius
                        val right = sqrt(dxRight + y * y) - radius
                        val mix = (.5f + .5f * (right - left) / neckRadius).coerceIn(0f, 1f)
                        return right + mix * (left - right) - neckRadius * mix * (1f - mix)
                    }
                    if (distance(0f) > .001f) Float.NaN else {
                        var low = 0f
                        var high = minOf(size.height / 2f, radius + neckRadius / 4f)
                        repeat(8) {
                            val mid = (low + high) / 2f
                            if (distance(mid) > 0f) high = mid else low = mid
                        }
                        low
                    }
                }
            }
            if (!halfHeight.isFinite()) {
                finishLobe()
                continue
            }
            xs[count] = x
            ys[count] = halfHeight
            count++
        }
        finishLobe()
        return Outline.Generic(path)
    }
}

@Composable
internal fun HomeEditEmpty(onAdd: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = PageCardMetrics.HorizontalPadding), contentAlignment = Alignment.CenterStart) {
        Row(
            Modifier.heightIn(min = 48.dp).testTag("home_edit_empty")
                .clearLiquidGlass(HomeEditActionShape, role = GlassRenderRole.CONTROL)
                .clickable(role = Role.Button, onClick = onAdd)
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = ClearGlassInk, modifier = Modifier.size(20.dp))
            Text("添加卡片", color = ClearGlassInk, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun HomeEditIconButton(
    glyph: ImageVector,
    label: String,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier,
    touchWidth: Dp,
    surfaceAlpha: Float,
    iconAlpha: Float,
    iconTravel: Dp,
    rebound: Float,
    interactive: Boolean,
    targeted: Boolean = false,
) {
    val motion = LocalSongMotion.current
    val hover by animateFloatAsState(if (targeted) 1f else 0f,
        motion.control(pressed = targeted), label = "homeTrayTarget")
    val input = if (interactive) {
        Modifier.testTag(tag).clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
    } else Modifier
    Box(modifier.width(touchWidth).height(PageHeaderMetrics.TouchSize).then(input), contentAlignment = Alignment.Center) {
        val visibleWidth = (touchWidth - PageHeaderMetrics.ButtonSurfaceInset * 2).coerceAtLeast(0.dp)
        if (surfaceAlpha > 0f) {
            Box(Modifier.size(visibleWidth, PageHeaderMetrics.ButtonSurfaceSize).graphicsLayer {
                alpha = surfaceAlpha
                scaleX = 1f - rebound * .27f
                scaleY = 1f + rebound * .62f
            }.clearLiquidGlass(CircleShape, role = GlassRenderRole.CONTROL))
        }
        if (hover > 0f || targeted) {
            Box(Modifier.size(visibleWidth, PageHeaderMetrics.ButtonSurfaceSize)
                .then(if (targeted) Modifier.testTag("home_edit_tray_targeted")
                    .semantics { contentDescription = "松手收起卡片" } else Modifier)
                .graphicsLayer {
                    alpha = hover.coerceIn(0f, 1f) * iconAlpha
                    scaleX = if (motion.spatialMotionEnabled) 1f + alpha * .025f else 1f
                    scaleY = if (motion.spatialMotionEnabled) 1f + alpha * .045f else 1f
                }
                .background(HomeTrayTargetWash.copy(alpha = .38f), HomeEditActionShape)
                .border(1.5.dp, HomeTrayTargetRim.copy(alpha = .90f), HomeEditActionShape))
        }
        Icon(glyph, contentDescription = null, tint = lerp(ClearGlassInk, HomeTrayTargetInk, hover.coerceIn(0f, 1f)),
            modifier = Modifier.size(glyph.defaultWidth, glyph.defaultHeight).graphicsLayer {
                alpha = iconAlpha
                if (motion.spatialMotionEnabled) {
                    translationX = iconTravel.toPx()
                    val lift = 1f + hover.coerceIn(0f, 1f) * .12f
                    scaleX = lift - rebound * .12f
                    scaleY = lift + rebound * .12f
                }
            })
    }
}

@Composable
internal fun ScrollWhileMovingHomeCard(
    scroll: ScrollState,
    pointerY: () -> Float,
    viewport: Rect,
    bottomPadding: Dp,
) {
    val latestY by rememberUpdatedState(pointerY)
    val latestViewport by rememberUpdatedState(viewport)
    val tracking by remember { derivedStateOf { latestY().isFinite() } }
    val density = LocalDensity.current
    val band = with(density) { 58.dp.toPx() }
    val topInset = with(density) { 92.dp.toPx() }
    val bottomInset = with(density) { bottomPadding.toPx() }
    val maxSpeed = with(density) { 650.dp.toPx() }
    LaunchedEffect(scroll, tracking, band, topInset, bottomInset, maxSpeed) {
        if (!tracking) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (isActive) {
            val frame = withFrameNanos { it }
            val pointer = latestY()
            if (!pointer.isFinite()) break
            val seconds = (frame - previous).coerceAtMost(50_000_000L) / 1_000_000_000f
            previous = frame
            val top = latestViewport.top + topInset
            val bottom = latestViewport.bottom - bottomInset
            if (bottom <= top) continue
            val up = (1 - (pointer - top) / band).coerceIn(0f, 1f)
            val down = (1 - (bottom - pointer) / band).coerceIn(0f, 1f)
            val amount = (down - up) * maxSpeed * seconds
            if ((amount > 0 && scroll.canScrollForward) || (amount < 0 && scroll.canScrollBackward)) scroll.scrollBy(amount)
        }
    }
}
