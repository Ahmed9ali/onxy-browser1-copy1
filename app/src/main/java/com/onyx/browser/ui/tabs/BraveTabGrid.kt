package com.onyx.browser.ui.tabs

import android.graphics.Bitmap
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onyx.browser.R
import com.onyx.browser.data.model.TabItem
import kotlinx.coroutines.launch

/**
 * Exact port of Brave/Chrome Android's tab grid ("tab switcher") geometry, colors and item
 * animations. Every constant below is taken from the shipped Brave 1.101.63 APK and the matching
 * Chromium source; the originating resource / class is noted next to each value. Do not tweak
 * values without re-checking the source, they are pixel/ms exact.
 *
 * Sources:
 *  - chrome/browser/tasks/tab_management/TabListCoordinator.java        (span counts)
 *  - chrome/browser/tab_ui/.../res/layout/tab_list_recycler_view_layout.xml (list padding 8dp)
 *  - chrome/browser/tab_ui/.../res/values/dimens.xml                    (card dimens)
 *  - chrome/browser/tab_ui/.../TabCardThemeUtil.java                    (PORTRAIT_THUMBNAIL_ASPECT_RATIO 0.85)
 *  - chrome/.../tab/TabUtils.java                                       (deriveGridCardHeight)
 *  - chrome/browser/tasks/tab_management/TabListItemAnimator.java       (add/move/remove timings)
 *  - chrome/browser/tasks/tab_management/TabGridView.java               (zoom 0.8 / 218ms, restore 50ms)
 *  - APK res/values[-night]/colors.xml                                  (card bg #FFFFFF / #28282A)
 */
object BraveTabGridSpec {
    // TabListCoordinator.GRID_LAYOUT_SPAN_COUNT_*
    const val SPAN_COMPACT = 2
    const val SPAN_MEDIUM = 3
    const val SPAN_LARGE = 4
    // TabListCoordinator.MAX_SCREEN_WIDTH_*_DP
    const val MAX_WIDTH_COMPACT_DP = 600
    const val MAX_WIDTH_MEDIUM_DP = 800

    // TabCardThemeUtil.PORTRAIT_THUMBNAIL_ASPECT_RATIO (thumbnail width / height)
    const val THUMBNAIL_ASPECT_RATIO = 0.85f

    // tab_list_recycler_view_layout.xml: paddingStart/End 8dp
    val LIST_PADDING: Dp = 8.dp
    // dimens.xml
    val CARD_MARGIN: Dp = 8.dp                 // tab_grid_card_margin
    val THUMBNAIL_MARGIN: Dp = 4.dp            // tab_grid_card_thumbnail_margin
    val TITLE_HEIGHT: Dp = 40.dp               // tab_grid_card_header_height
    val CARD_RADIUS: Dp = 24.dp                // tab_grid_card_bg_radius
    val FOCUS_INSET: Dp = 4.dp                 // tab_grid_focus_ring_inset
    val FOCUS_RADIUS: Dp = 28.dp               // tab_grid_card_highlight_bg_radius
    val FAVICON_PADDING_START: Dp = 11.dp      // tab_grid_card_favicon_padding_start
    val FAVICON_PADDING_END: Dp = 9.dp         // tab_grid_card_favicon_padding_end
    val TITLE_END_MARGIN: Dp = 44.dp           // tab_grid_card_title_end_margin
    val CLOSE_TOUCH: Dp = 48.dp                // tab_grid_card_item_layout action_button size
    val CLOSE_PADDING: Dp = 15.dp              // action_button padding
    val CLOSE_MARGIN: Dp = 4.dp                // action_button margin
    val CLOSE_ICON: Dp = 18.dp                 // tab_grid_close_button_size
    // tab title style (TextAppearance ... : sans-serif-medium, 14sp / 20sp)
    val TITLE_SIZE = 14.sp
    val TITLE_LINE_HEIGHT = 20.sp

    // TabListItemAnimator
    const val REMOVE_DURATION_MS = 200L
    const val MOVE_DURATION_MS = 250L
    const val ADD_DURATION_MS = 200L
    const val REMOVE_PART_FINAL_SCALE = 0.6f
    // TabGridView
    const val ZOOM_IN_SCALE = 0.8f
    const val ANIMATION_DURATION_MS = 218L
    const val RESTORE_DURATION_MS = 50L

    // Interpolators.java
    val STANDARD = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val STANDARD_ACCELERATE = CubicBezierEasing(0.3f, 0f, 1f, 1f)
    val LINEAR_OUT_SLOW_IN = CubicBezierEasing(0f, 0f, 0.2f, 1f)

    // Card background colors resolved from APK (light / dark).
    val CARD_BG_LIGHT = Color(0xFFFFFFFF)
    val CARD_BG_DARK = Color(0xFF28282A)

    /** TabListMediator.getSpanCount() mirrored for a phone/tablet width. */
    fun spanCount(screenWidthDp: Int, isTablet: Boolean): Int {
        if (!isTablet) {
            return if (screenWidthDp < MAX_WIDTH_COMPACT_DP) SPAN_COMPACT else SPAN_MEDIUM
        }
        return when {
            screenWidthDp < MAX_WIDTH_COMPACT_DP -> SPAN_COMPACT
            screenWidthDp < MAX_WIDTH_MEDIUM_DP -> SPAN_MEDIUM
            else -> SPAN_LARGE
        }
    }
}

/**
 * Brave's grid card height for a given cell width, from TabUtils.deriveGridCardHeight():
 *   thumbnailHeight = (cellWidth - 2*(cardMargin + thumbnailMargin)) / aspectRatio
 *   cardHeight      = thumbnailHeight + titleHeight + 2*cardMargin + thumbnailMargin
 */
@Composable
private fun deriveCardHeight(cellWidth: Dp): Dp {
    val density = LocalDensity.current
    return with(density) {
        val cellPx = cellWidth.toPx()
        val widthDiff = (2 * (BraveTabGridSpec.CARD_MARGIN + BraveTabGridSpec.THUMBNAIL_MARGIN)).toPx()
        val thumbHeight = (cellPx - widthDiff) / BraveTabGridSpec.THUMBNAIL_ASPECT_RATIO
        val heightDiff = (BraveTabGridSpec.TITLE_HEIGHT +
            2 * BraveTabGridSpec.CARD_MARGIN + BraveTabGridSpec.THUMBNAIL_MARGIN).toPx()
        (thumbHeight + heightDiff).toDp()
    }
}

/**
 * Exact Brave tab grid. Feed it the normal or incognito tab list; it lays cards out with the same
 * span count, padding, sizing and per-item animations as the shipping Brave app.
 */
@Composable
fun BraveTabGrid(
    tabs: List<TabItem>,
    activeTabId: String?,
    isTablet: Boolean,
    getThumbnail: (String) -> Bitmap?,
    getFavicon: (String) -> Bitmap?,
    onTabClick: (TabItem) -> Unit,
    onTabClose: (TabItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val configuration = LocalConfiguration.current
    val span = BraveTabGridSpec.spanCount(configuration.screenWidthDp, isTablet)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val cellWidth = (maxWidth - 2 * BraveTabGridSpec.LIST_PADDING) / span
        val cardHeight = deriveCardHeight(cellWidth)

        LazyVerticalGrid(
            columns = GridCells.Fixed(span),
            state = rememberLazyGridState(),
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = BraveTabGridSpec.LIST_PADDING),
            horizontalArrangement = Arrangement.Start,
            verticalArrangement = Arrangement.Top,
        ) {
            items(items = tabs, key = { it.id }) { tab ->
                BraveTabGridCard(
                    tab = tab,
                    isActive = tab.id == activeTabId,
                    thumbnail = getThumbnail(tab.id),
                    favicon = getFavicon(tab.url),
                    height = cardHeight,
                    onClick = { onTabClick(tab) },
                    onClose = { onTabClose(tab) },
                )
            }
        }
    }
}

/**
 * Exact port of Brave's tab_grid_card_item_layout.xml + TabListItemAnimator close animation.
 * Visual structure (verified against the decoded layout):
 *   card (radius 24dp, margin 8dp) → thumbnail (inset 4dp) above a 40dp footer
 *   footer: favicon (pad 11dp/9dp) + 14sp title, with 44dp reserved end gap
 *   close button: 48dp touch, 15dp padding (18dp icon), 4dp margin, top-right overlay
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BraveTabGridCard(
    tab: TabItem,
    isActive: Boolean,
    thumbnail: Bitmap?,
    favicon: Bitmap?,
    height: Dp,
    onClick: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val cardColor = if (isDark) BraveTabGridSpec.CARD_BG_DARK else BraveTabGridSpec.CARD_BG_LIGHT
    val titleColor = MaterialTheme.colorScheme.onSurface
    // action_button android:tint=?default_icon_color -> #1D1B20 light / #E6E0E9 dark,
    // which is exactly Material3 onSurface.
    val closeColor = MaterialTheme.colorScheme.onSurface

    val scope = rememberCoroutineScope()
    var scale by remember(tab.id) { mutableFloatStateOf(1f) }
    var alpha by remember(tab.id) { mutableFloatStateOf(1f) }
    var closing by remember(tab.id) { mutableStateOf(false) }

    // TabListItemAnimator.animateAdd: alpha 0 -> 1, 200ms, LINEAR.
    LaunchedEffect(tab.id) {
        animate(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = BraveTabGridSpec.ADD_DURATION_MS.toInt(),
                easing = LinearEasing,
            ),
        ) { value, _ -> alpha = value }
    }

    fun playClose() {
        if (closing) return
        closing = true
        scope.launch {
            // Part 1: scale 1 -> 0.6, 100ms, LINEAR.
            val part = (BraveTabGridSpec.REMOVE_DURATION_MS / 2).toInt()
            animate(
                initialValue = 1f,
                targetValue = BraveTabGridSpec.REMOVE_PART_FINAL_SCALE,
                animationSpec = tween(durationMillis = part, easing = LinearEasing),
            ) { value, _ -> scale = value }
            // Part 2: scale 0.6 -> 0 + fade out, 100ms, LINEAR_OUT_SLOW_IN.
            animate(
                initialValue = BraveTabGridSpec.REMOVE_PART_FINAL_SCALE,
                targetValue = 0f,
                animationSpec = tween(durationMillis = part, easing = BraveTabGridSpec.LINEAR_OUT_SLOW_IN),
            ) { value, _ ->
                scale = value
                alpha = value / BraveTabGridSpec.REMOVE_PART_FINAL_SCALE
            }
            onClose()
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            },
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(BraveTabGridSpec.CARD_MARGIN)
                .clip(RoundedCornerShape(BraveTabGridSpec.CARD_RADIUS))
                .combinedClickable(
                    onClick = { if (!closing) onClick() },
                    onLongClick = null,
                ),
            shape = RoundedCornerShape(BraveTabGridSpec.CARD_RADIUS),
            color = cardColor,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Header at the TOP: favicon + title, exactly 40dp tall
                    // (tab_title: Top_toTopOf card_view, height tab_grid_card_header_height).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(BraveTabGridSpec.TITLE_HEIGHT),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(
                                    start = BraveTabGridSpec.FAVICON_PADDING_START,
                                    end = BraveTabGridSpec.FAVICON_PADDING_END,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (favicon != null) {
                                Image(
                                    bitmap = favicon.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Text(
                            text = tab.title.ifBlank { "New Tab" },
                            color = titleColor,
                            fontSize = BraveTabGridSpec.TITLE_SIZE,
                            lineHeight = BraveTabGridSpec.TITLE_LINE_HEIGHT,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.SansSerif,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = BraveTabGridSpec.TITLE_END_MARGIN),
                        )
                    }

                    // Thumbnail BELOW the title (Top_toBottomOf tab_title, Bottom_toBottomOf
                    // card_view) with start/end/bottom margins of 4dp and no top margin.
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(
                                start = BraveTabGridSpec.THUMBNAIL_MARGIN,
                                end = BraveTabGridSpec.THUMBNAIL_MARGIN,
                                bottom = BraveTabGridSpec.THUMBNAIL_MARGIN,
                            )
                            .clip(
                                RoundedCornerShape(
                                    topStart = 20.dp,
                                    topEnd = 20.dp,
                                    bottomStart = 12.dp,
                                    bottomEnd = 12.dp,
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (thumbnail != null) {
                            Image(
                                bitmap = thumbnail.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }

        // content_view foreground focus ring: inset 4dp from the tab item, radius 28dp,
        // 2dp colorPrimary stroke when focused/active.
        if (isActive) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(BraveTabGridSpec.FOCUS_INSET)
                    .border(
                        width = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(BraveTabGridSpec.FOCUS_RADIUS),
                    ),
            )
        }

        // Close / action button: top-right overlay.
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(BraveTabGridSpec.CLOSE_MARGIN)
                .size(BraveTabGridSpec.CLOSE_TOUCH)
                .clip(RoundedCornerShape(24.dp))
                .clickable(enabled = !closing) { playClose() },
            contentAlignment = Alignment.Center,
        ) {
            // Real Brave close glyph (R.drawable.btn_close bitmap, 0x7f090255),
            // scaled to tab_grid_close_button_size (18dp) and tinted by default_icon_color.
            Image(
                painter = painterResource(R.drawable.brave_tab_close),
                contentDescription = "Close tab",
                colorFilter = ColorFilter.tint(closeColor),
                modifier = Modifier
                    .padding(BraveTabGridSpec.CLOSE_PADDING)
                    .size(BraveTabGridSpec.CLOSE_ICON),
            )
        }
    }
}
