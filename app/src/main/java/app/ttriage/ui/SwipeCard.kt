package app.ttriage.ui

import android.text.format.DateUtils
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ttriage.data.Article
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Lets the parent (e.g. the button row) ask the top card to fly off in a direction. */
class SwipeController {
    internal val requests = Channel<Decision>(Channel.CONFLATED)
    fun request(decision: Decision) { requests.trySend(decision) }
}

/**
 * A stack of article cards. Only the top card is interactive:
 *  - drag right  → [Decision.Star]
 *  - drag left   → [Decision.MarkRead]
 *  - drag up     → [Decision.Open]
 *  - tap         → expand/collapse the full text
 *
 * [onDecision] receives the article that was swiped and returns whether it was removed from the
 * pile; if not, the card springs back. When [openRemovesCard] is false, an "open" gesture does not
 * fly the card away at all (the article is only opened).
 */
@Composable
fun SwipeCardStack(
    articles: List<Article>,
    controller: SwipeController,
    openRemovesCard: Boolean,
    onDecision: (Article, Decision) -> Boolean,
    modifier: Modifier = Modifier,
) {
    // Progress (0..1) of the top card leaving, used to grow the card beneath it.
    var topProgress by remember { mutableStateOf(0f) }
    val visible = articles.take(3)
    // Whenever a different card becomes the top one, the cards beneath start from rest.
    LaunchedEffect(articles.firstOrNull()?.id) { topProgress = 0f }

    Box(modifier) {
        // Draw back-to-front so the top card is composed last (on top).
        for (index in visible.indices.reversed()) {
            val article = visible[index]
            val isTop = index == 0
            val depth = (index - topProgress).coerceAtLeast(0f)
            val scale = 1f - 0.05f * depth
            val yShift = with(LocalDensity.current) { (14.dp * depth).toPx() }
            key(article.id) {
                if (isTop) {
                    SwipeableCard(
                        article = article,
                        controller = controller,
                        openRemovesCard = openRemovesCard,
                        onProgress = { topProgress = it },
                        onSwiped = { d -> onDecision(article, d) },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale; scaleY = scale
                                translationY = yShift
                                alpha = (1f - 0.25f * depth).coerceIn(0f, 1f)
                            }
                    ) { ArticleCard(article, expanded = false) }
                }
            }
        }
    }
}

@Composable
private fun SwipeableCard(
    article: Article,
    controller: SwipeController,
    openRemovesCard: Boolean,
    onProgress: (Float) -> Unit,
    onSwiped: (Decision) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }
    var expanded by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val thresholdPx = with(density) { 100.dp.toPx() }
    val flingVelocityPx = with(density) { 1200.dp.toPx() } // per second

    fun progress(): Float = (maxOf(abs(offsetX.value), abs(offsetY.value)) / thresholdPx).coerceIn(0f, 1f)

    fun settleBack() {
        scope.launch {
            launch { offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
            offsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
            onProgress(0f)
        }
    }

    fun flyOut(decision: Decision) {
        if (leaving) return
        if (decision == Decision.Open && !openRemovesCard) {
            // Just open the article; the card stays where it is.
            onSwiped(decision)
            settleBack()
            return
        }
        leaving = true
        val w = (if (size.width == 0) 1200 else size.width).toFloat()
        val h = (if (size.height == 0) 2000 else size.height).toFloat()
        scope.launch {
            try {
                val spec = tween<Float>(durationMillis = 220)
                val startProgress = progress()
                launch { animate(startProgress, 1f, animationSpec = spec) { v, _ -> onProgress(v) } }
                when (decision) {
                    Decision.Star -> {
                        launch { offsetY.animateTo(offsetY.value - h * 0.05f, spec) }
                        offsetX.animateTo(w * 1.4f, spec)
                    }
                    Decision.MarkRead -> {
                        launch { offsetY.animateTo(offsetY.value - h * 0.05f, spec) }
                        offsetX.animateTo(-w * 1.4f, spec)
                    }
                    Decision.Open -> offsetY.animateTo(-h * 1.2f, spec)
                }
                onProgress(1f)
                val removed = onSwiped(decision)
                if (!removed) {
                    // The view model kept (or no longer has) this card: bring it back.
                    leaving = false
                    settleBack()
                }
            } catch (e: CancellationException) {
                // Interrupted animation (e.g. a second finger dragging): never leave the card frozen.
                leaving = false
                throw e
            }
        }
    }

    LaunchedEffect(controller) {
        for (d in controller.requests) flyOut(d)
    }

    val dirX = offsetX.value / thresholdPx
    val dirY = offsetY.value / thresholdPx
    val starAlpha = dirX.coerceIn(0f, 1f)
    val readAlpha = (-dirX).coerceIn(0f, 1f)
    val openAlpha = if (abs(dirX) < 0.6f) (-dirY).coerceIn(0f, 1f) else 0f

    Box(
        modifier
            .onSizeChanged { size = it }
            // Gesture handling sits OUTSIDE the offset/rotation transforms so drag deltas and
            // velocities are measured in the stable parent frame, not in the moving card's frame.
            .pointerInput(expanded, leaving) {
                if (leaving) return@pointerInput
                val tracker = VelocityTracker()
                var travelled = Offset.Zero
                detectDragGestures(
                    onDragStart = { tracker.resetTracking(); travelled = Offset.Zero },
                    onDrag = drag@{ change, drag ->
                        if (leaving) return@drag
                        change.consume()
                        travelled += drag
                        tracker.addPosition(change.uptimeMillis, travelled)
                        scope.launch {
                            offsetX.snapTo(offsetX.value + drag.x)
                            // When expanded the body scrolls vertically, so only allow horizontal swipes.
                            if (!expanded) offsetY.snapTo(offsetY.value + drag.y)
                            onProgress(progress())
                        }
                    },
                    onDragCancel = { settleBack() },
                    onDragEnd = {
                        val v = tracker.calculateVelocity()
                        val x = offsetX.value
                        val y = offsetY.value
                        val decision = when {
                            x > thresholdPx || (x > thresholdPx * 0.3f && v.x > flingVelocityPx) -> Decision.Star
                            x < -thresholdPx || (x < -thresholdPx * 0.3f && v.x < -flingVelocityPx) -> Decision.MarkRead
                            !expanded && abs(x) < thresholdPx &&
                                (y < -thresholdPx * 1.2f || (y < -thresholdPx * 0.4f && v.y < -flingVelocityPx)) -> Decision.Open
                            else -> null
                        }
                        if (decision != null) flyOut(decision) else settleBack()
                    },
                )
            }
            .offset { IntOffset(offsetX.value.roundToInt(), offsetY.value.roundToInt()) }
            .graphicsLayer {
                rotationZ = (dirX * 6f).coerceIn(-12f, 12f)
                transformOrigin = TransformOrigin(0.5f, 1f)
            }
    ) {
        ArticleCard(
            article = article,
            expanded = expanded,
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures(onTap = { expanded = !expanded })
            },
        )
        SwipeStamp(
            text = if (article.starred) "KEEP" else "STAR", icon = Icons.Filled.Star, color = TriageColors.Star, alpha = starAlpha,
            alignment = Alignment.TopStart, rotation = -12f,
        )
        SwipeStamp(
            text = "READ", icon = Icons.Outlined.CheckCircle, color = TriageColors.Read, alpha = readAlpha,
            alignment = Alignment.TopEnd, rotation = 12f,
        )
        SwipeStamp(
            text = "OPEN", icon = Icons.Outlined.OpenInNew, color = TriageColors.Open, alpha = openAlpha,
            alignment = Alignment.BottomCenter, rotation = 0f,
        )
    }
}

@Composable
private fun BoxScope.SwipeStamp(
    text: String,
    icon: ImageVector,
    color: Color,
    alpha: Float,
    alignment: Alignment,
    rotation: Float,
) {
    if (alpha <= 0.01f) return
    Box(
        Modifier
            .align(alignment)
            .padding(24.dp)
            .alpha(alpha)
            .graphicsLayer { rotationZ = rotation }
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.15f))
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = color)
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(
                text,
                color = color,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 22.sp,
                letterSpacing = 2.sp,
            )
        }
    }
}

@Composable
fun ArticleCard(
    article: Article,
    expanded: Boolean,
    modifier: Modifier = Modifier,
) {
    val published = remember(article.publishedEpochSeconds) {
        if (article.publishedEpochSeconds <= 0) "" else
            DateUtils.getRelativeTimeSpanString(
                article.publishedEpochSeconds * 1000L,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            ).toString()
    }
    Card(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape(20.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxSize().padding(20.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    article.feedTitle.ifBlank { "Feed" },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (published.isNotEmpty()) {
                    Spacer(Modifier.padding(horizontal = 6.dp))
                    Text(
                        published,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                article.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                lineHeight = 30.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (article.author.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    article.author,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(14.dp))
            if (expanded) {
                Text(
                    article.content.ifBlank { article.excerpt.ifBlank { "No text in this feed item." } },
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                )
            } else {
                Text(
                    article.excerpt.ifBlank { article.content.take(600).ifBlank { "No text in this feed item." } },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (article.tags.isEmpty()) "" else article.tags.take(3).joinToString("  ") { "#$it" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (expanded) "tap to collapse" else "tap for full text",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
