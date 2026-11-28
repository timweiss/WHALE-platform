package de.mimuc.senseeverything.activity.esm.screenshot

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import de.mimuc.senseeverything.R
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val SHOW_VISIBLE_FRACTION = 0.20f
private const val HIDE_VISIBLE_FRACTION = 0.35f
private const val MAX_MINIATURE_WIDTH_DP = 104f
private const val MAX_MINIATURE_HEIGHT_DP = 148f

val LocalFloatingScreenshotController = compositionLocalOf<FloatingScreenshotController?> { null }

/**
 * Coordinates the inline screenshot inside a scrolling questionnaire with the floating miniature
 * overlay pinned above the list.
 */
@Stable
class FloatingScreenshotController {
    var viewportTop by mutableFloatStateOf(0f)
        internal set

    var snapshotId by mutableStateOf<String?>(null)
        private set

    var label by mutableStateOf("")
        private set

    var bitmap by mutableStateOf<ImageBitmap?>(null)
        private set

    var visible by mutableStateOf(false)
        private set

    fun update(
        snapshotId: String,
        label: String,
        bitmap: ImageBitmap?,
        imageTop: Float,
        imageHeight: Float,
        sectionBottom: Float
    ) {
        val sameItem = this.snapshotId == snapshotId
        val shouldShow = bitmap != null && shouldShowFloatingScreenshot(
            currentlyVisible = sameItem && visible,
            imageTop = imageTop,
            imageHeight = imageHeight,
            sectionBottom = sectionBottom,
            viewportTop = viewportTop
        )
        this.snapshotId = snapshotId
        this.label = label
        this.bitmap = bitmap
        this.visible = shouldShow
    }

    fun clear(snapshotId: String) {
        if (this.snapshotId == snapshotId) {
            this.snapshotId = null
            this.bitmap = null
            this.visible = false
        }
    }
}

/**
 * Decides whether the floating miniature should be shown, with hysteresis so scrolling near
 * the threshold doesn't flicker. Only activates once the inline screenshot has scrolled off
 * the top of the viewport while its rating section is still on screen.
 */
internal fun shouldShowFloatingScreenshot(
    currentlyVisible: Boolean,
    imageTop: Float,
    imageHeight: Float,
    sectionBottom: Float,
    viewportTop: Float
): Boolean {
    if (imageHeight <= 0f || sectionBottom <= viewportTop) return false
    if (imageTop >= viewportTop) return false
    val visibleBelowTop = (imageTop + imageHeight - viewportTop).coerceAtLeast(0f)
    val visibleFraction = visibleBelowTop / imageHeight
    return if (currentlyVisible) {
        visibleFraction < HIDE_VISIBLE_FRACTION
    } else {
        visibleFraction < SHOW_VISIBLE_FRACTION
    }
}

/** Fits the screenshot's natural aspect ratio inside the miniature bounds without letterboxing. */
internal fun miniatureSizeDp(
    imageWidth: Int,
    imageHeight: Int,
    maxWidthDp: Float = MAX_MINIATURE_WIDTH_DP,
    maxHeightDp: Float = MAX_MINIATURE_HEIGHT_DP
): Pair<Float, Float> {
    if (imageWidth <= 0 || imageHeight <= 0) return maxWidthDp to maxHeightDp
    val ratio = imageWidth.toFloat() / imageHeight.toFloat()
    val widthIfMaxHeight = maxHeightDp * ratio
    return if (widthIfMaxHeight <= maxWidthDp) {
        widthIfMaxHeight to maxHeightDp
    } else {
        maxWidthDp to (maxWidthDp / ratio)
    }
}

/** Returns the horizontal resting position for PiP edge snapping (left or right edge). */
internal fun snapToEdgeX(currentX: Float, cardWidth: Float, containerWidth: Float): Float {
    val maxX = (containerWidth - cardWidth).coerceAtLeast(0f)
    val centerX = currentX + cardWidth / 2f
    return if (centerX < containerWidth / 2f) 0f else maxX
}

/**
 * Translation offset from the miniature's docked position back toward where the large inline
 * screenshot scrolled off (horizontally centered at the top of the viewport), so the miniature
 * glides and shrinks out of the large screenshot and expands back toward it on scroll-up.
 */
internal fun originSlideOffset(
    dockedX: Float,
    dockedY: Float,
    cardWidth: Float,
    cardHeight: Float,
    containerWidth: Float,
    containerHeight: Float
): Pair<Float, Float> {
    val sourceX = (containerWidth - cardWidth) / 2f
    val sourceY = -cardHeight * 0.25f
    val dx = sourceX - dockedX
    val maxVerticalTravel = containerHeight * 0.45f
    val dy = (sourceY - dockedY).coerceAtLeast(-maxVerticalTravel)
    return dx to dy
}

@Composable
fun FloatingScreenshotOverlay(
    controller: FloatingScreenshotController,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }

    // Retain last rendered image during exit animation, then drop it once hidden so the bitmap can be freed
    var displayedBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var displayedLabel by remember { mutableStateOf("") }
    if (controller.bitmap != null) {
        displayedBitmap = controller.bitmap
        displayedLabel = controller.label
    }

    LaunchedEffect(controller.snapshotId, controller.visible) {
        if (!controller.visible || controller.bitmap == null) {
            expanded = false
        }
    }

    val transitionState = remember { MutableTransitionState(false) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var positioned by remember { mutableStateOf(false) }
    var snappedToEnd by remember { mutableStateOf(true) }
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current

    val bitmap = displayedBitmap
    val (cardWidthDp, cardHeightDp) = if (bitmap != null) {
        miniatureSizeDp(bitmap.width, bitmap.height)
    } else {
        MAX_MINIATURE_WIDTH_DP to MAX_MINIATURE_HEIGHT_DP
    }
    val cardWidthPx = with(density) { cardWidthDp.dp.toPx() }
    val cardHeightPx = with(density) { cardHeightDp.dp.toPx() }

    LaunchedEffect(containerSize, cardWidthPx, cardHeightPx) {
        if (containerSize.width > 0 && containerSize.height > 0) {
            val maxX = (containerSize.width - cardWidthPx).coerceAtLeast(0f)
            val maxY = (containerSize.height - cardHeightPx).coerceAtLeast(0f)
            if (!positioned) {
                offsetX.snapTo(maxX)
                offsetY.snapTo(0f)
                positioned = true
            } else {
                offsetX.snapTo(if (snappedToEnd) maxX else 0f)
                offsetY.snapTo(offsetY.value.coerceIn(0f, maxY))
            }
        }
    }

    val showMiniature = controller.visible && controller.bitmap != null && !expanded && positioned
    transitionState.targetState = showMiniature

    LaunchedEffect(transitionState.isIdle, transitionState.currentState, expanded, controller.bitmap) {
        if (transitionState.isIdle && !transitionState.currentState && !expanded && controller.bitmap == null) {
            displayedBitmap = null
        }
    }

    // Reserve space for the bottom navigation bar so the miniature cannot cover Back/Next/Send
    Box(
        modifier = modifier
            .padding(bottom = 56.dp)
            .onSizeChanged { containerSize = it }
    ) {
        if (bitmap != null) {
            val (originDx, originDy) = originSlideOffset(
                dockedX = offsetX.value,
                dockedY = offsetY.value,
                cardWidth = cardWidthPx,
                cardHeight = cardHeightPx,
                containerWidth = containerSize.width.toFloat(),
                containerHeight = containerSize.height.toFloat()
            )
            val originIntOffset = IntOffset(originDx.roundToInt(), originDy.roundToInt())

            AnimatedVisibility(
                visibleState = transitionState,
                modifier = Modifier.offset {
                    IntOffset(offsetX.value.roundToInt(), offsetY.value.roundToInt())
                },
                enter = fadeIn(tween(180)) +
                    scaleIn(
                        initialScale = 1.45f,
                        transformOrigin = TransformOrigin.Center,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioLowBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    ) +
                    slideIn(
                        initialOffset = { originIntOffset },
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioLowBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    ),
                exit = fadeOut(tween(180)) +
                    scaleOut(
                        targetScale = 1.35f,
                        transformOrigin = TransformOrigin.Center,
                        animationSpec = tween(220, easing = FastOutSlowInEasing)
                    ) +
                    slideOut(
                        targetOffset = { originIntOffset },
                        animationSpec = tween(220, easing = FastOutSlowInEasing)
                    )
            ) {
                val expandDescription = stringResource(R.string.screenshot_rating_expand_preview)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    shadowElevation = 8.dp,
                    tonalElevation = 2.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .size(width = cardWidthDp.dp, height = cardHeightDp.dp)
                        .semantics {
                            contentDescription = expandDescription
                            role = Role.Button
                        }
                        .pointerInput(containerSize, cardWidthPx, cardHeightPx) {
                            detectDragGestures(
                                onDragEnd = {
                                    val targetX = snapToEdgeX(
                                        offsetX.value,
                                        cardWidthPx,
                                        containerSize.width.toFloat()
                                    )
                                    snappedToEnd = targetX > 0f
                                    coroutineScope.launch {
                                        offsetX.animateTo(
                                            targetX,
                                            spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMediumLow
                                            )
                                        )
                                    }
                                },
                                onDragCancel = {
                                    val targetX = snapToEdgeX(
                                        offsetX.value,
                                        cardWidthPx,
                                        containerSize.width.toFloat()
                                    )
                                    snappedToEnd = targetX > 0f
                                    coroutineScope.launch {
                                        offsetX.animateTo(
                                            targetX,
                                            spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMediumLow
                                            )
                                        )
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val maxX = (containerSize.width - cardWidthPx).coerceAtLeast(0f)
                                    val maxY = (containerSize.height - cardHeightPx).coerceAtLeast(0f)
                                    coroutineScope.launch {
                                        offsetX.snapTo((offsetX.value + dragAmount.x).coerceIn(0f, maxX))
                                        offsetY.snapTo((offsetY.value + dragAmount.y).coerceIn(0f, maxY))
                                    }
                                }
                            )
                        }
                        .clickable { expanded = true }
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = displayedLabel,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (expanded && bitmap != null) {
        ExpandedScreenshotPreviewDialog(
            bitmap = bitmap,
            label = displayedLabel,
            onDismiss = { expanded = false }
        )
    }
}

@Composable
private fun ExpandedScreenshotPreviewDialog(
    bitmap: ImageBitmap,
    label: String,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        val animProgress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            animProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                )
            )
        }
        val progress = animProgress.value
        val scale = 0.88f + 0.12f * progress
        val alpha = progress.coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.82f * alpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
                .padding(horizontal = 16.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = label,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.screenshot_rating_close_preview),
                            tint = Color.White
                        )
                    }
                }
                Image(
                    bitmap = bitmap,
                    contentDescription = label,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Fit
                )
            }
        }
    }
}
