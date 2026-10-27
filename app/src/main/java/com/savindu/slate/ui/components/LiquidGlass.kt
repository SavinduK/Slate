package com.savindu.slate.ui.components

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.savindu.slate.ui.theme.LocalSlatePalette

/**
 * Core Liquid Glass modifier:
 * - Translucent frosted tint (12-18% white sheen + smoked glass contrast layer on light canvas)
 * - Soft inner glow along top edge
 * - 1dp diagonal gradient border brighter at top-left (specular highlight) fading toward bottom-right
 * - Subtle drop shadow
 * - Fully rounded capsule/pill or circle geometry
 */
@Composable
fun Modifier.liquidGlass(
    shape: Shape = CircleShape,
    cornerRadius: Dp = 50.dp,
    elevation: Dp = 10.dp,
    surfaceColorOverride: Color? = null
): Modifier {
    val palette = LocalSlatePalette.current
    val baseFill = surfaceColorOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        palette.glassSurface
    } else {
        palette.glassSurfaceFallback
    }

    val borderBrush = Brush.linearGradient(
        colors = listOf(
            palette.glassBorderHighlight,
            palette.glassInnerGlow,
            palette.glassBorderShadow
        ),
        start = Offset(0f, 0f),
        end = Offset(420f, 420f)
    )

    val innerSheenBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.18f),
            Color.White.copy(alpha = 0.05f),
            Color.Transparent
        )
    )

    return this
        .shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = palette.glassDropShadow,
            spotColor = palette.glassDropShadow
        )
        .clip(shape)
        .background(baseFill, shape)
        .drawWithContent {
            // Subtle top specular inner glow
            drawRect(brush = innerSheenBrush)
            drawContent()
            // Soft inner specular rim
            val cr = cornerRadius.toPx().coerceAtMost(size.minDimension / 2f)
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.24f),
                        Color.Transparent
                    ),
                    start = Offset.Zero,
                    end = Offset(size.width * 0.65f, size.height * 0.65f)
                ),
                cornerRadius = CornerRadius(cr, cr),
                style = Stroke(width = 1.2.dp.toPx())
            )
        }
        .border(width = 1.dp, brush = borderBrush, shape = shape)
}

/**
 * Applies Android 12+ RenderEffect blur to a background layer when a full-screen dialog/popover
 * frosts the underlying content, with clean no-op fallback on Android 8-11.
 */
fun Modifier.backdropBlurIfSupported(radiusPx: Float): Modifier {
    if (radiusPx <= 0.5f) return this
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        this.graphicsLayer {
            renderEffect = AndroidRenderEffect.createBlurEffect(
                radiusPx,
                radiusPx,
                Shader.TileMode.CLAMP
            ).asComposeRenderEffect()
        }
    } else {
        this
    }
}

/**
 * Spring scale-down press micro-interaction for Liquid Glass capsules and buttons.
 */
@Composable
fun GlassCircleButton(
    icon: SlateIconType,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    iconSize: Dp = 20.dp,
    enabled: Boolean = true,
    active: Boolean = false,
    testTagName: String? = null
) {
    val palette = LocalSlatePalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.90f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "glassCircleScale"
    )

    val tagMod = if (testTagName != null) Modifier.testTag(testTagName) else Modifier

    Box(
        modifier = modifier
            .then(tagMod)
            .minimumInteractiveComponentSize()
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.42f
            }
            .liquidGlass(
                shape = CircleShape,
                cornerRadius = size / 2,
                surfaceColorOverride = if (active) palette.glassBubbleActive else null
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        SlateVectorIcon(
            icon = icon,
            contentDescription = contentDescription,
            size = iconSize,
            tint = if (active) Color.White else palette.iconTint
        )
    }
}

/**
 * Individual button inside a shared Liquid Glass capsule (e.g. Share, Import, New, Undo, Redo).
 * Maintains >= 48dp accessible touch target and spring scale-down feedback.
 */
@Composable
fun GlassCapsuleIconButton(
    icon: SlateIconType,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isActive: Boolean = false,
    buttonSize: Dp = 44.dp,
    iconSize: Dp = 20.dp,
    testTagName: String? = null
) {
    val palette = LocalSlatePalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.88f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "capsuleBtnScale"
    )

    val tagMod = if (testTagName != null) Modifier.testTag(testTagName) else Modifier

    Box(
        modifier = modifier
            .then(tagMod)
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.38f
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(buttonSize)
                .then(
                    if (isActive) {
                        Modifier
                            .clip(CircleShape)
                            .background(palette.glassBubbleActive)
                            .border(
                                1.dp,
                                Brush.linearGradient(
                                    listOf(Color.White.copy(alpha = 0.65f), Color.White.copy(alpha = 0.12f))
                                ),
                                CircleShape
                            )
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            SlateVectorIcon(
                icon = icon,
                contentDescription = contentDescription,
                size = iconSize,
                tint = if (isActive) Color.White else palette.iconTint
            )
        }
    }
}

/**
 * Liquid Glass container capsule (fully rounded pill or generously rounded popover).
 */
@Composable
fun GlassCapsule(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 999.dp,
    elevation: Dp = 12.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = if (cornerRadius >= 500.dp) CircleShape else RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier.liquidGlass(
            shape = shape,
            cornerRadius = cornerRadius,
            elevation = elevation
        ),
        content = content
    )
}

/**
 * Top-center 4-tool Liquid Glass Capsule with a brighter glass "bubble" that slides smoothly
 * between tools using a spring animation!
 */
@Composable
fun SlidingToolGlassCapsule(
    selectedIndex: Int,
    icons: List<Pair<SlateIconType, String>>,
    testTags: List<String>,
    onToolTapped: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalSlatePalette.current
    val itemSlotSize = 48.dp
    val pad = 4.dp

    val bubbleOffsetX by animateDpAsState(
        targetValue = itemSlotSize * selectedIndex,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "slidingGlassBubble"
    )

    GlassCapsule(
        modifier = modifier,
        cornerRadius = 999.dp,
        elevation = 14.dp
    ) {
        Box(modifier = Modifier.padding(pad)) {
            // Sliding brighter glass bubble behind the active tool
            Box(
                modifier = Modifier
                    .offset(x = bubbleOffsetX)
                    .size(itemSlotSize)
                    .clip(CircleShape)
                    .background(palette.glassBubbleActive)
                    .drawWithContent {
                        drawRect(
                            Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.28f),
                                    Color.Transparent
                                )
                            )
                        )
                        drawContent()
                    }
                    .border(
                        width = 1.dp,
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.85f),
                                Color.White.copy(alpha = 0.15f)
                            )
                        ),
                        shape = CircleShape
                    )
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                icons.forEachIndexed { index, (icon, desc) ->
                    val interactionSource = remember { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()
                    val pressScale by animateFloatAsState(
                        targetValue = if (isPressed) 0.86f else 1f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMedium
                        ),
                        label = "toolPressScale"
                    )
                    val isSelected = index == selectedIndex

                    Box(
                        modifier = Modifier
                            .testTag(testTags.getOrElse(index) { "tool_$index" })
                            .size(itemSlotSize)
                            .graphicsLayer {
                                scaleX = pressScale
                                scaleY = pressScale
                            }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = { onToolTapped(index) }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        SlateVectorIcon(
                            icon = icon,
                            contentDescription = desc,
                            size = 21.dp,
                            tint = if (isSelected) Color.White else palette.iconTint.copy(alpha = 0.85f),
                            strokeWidthDp = if (isSelected) 1.85.dp else 1.55.dp
                        )
                    }
                }
            }
        }
    }
}

/**
 * Pressable Liquid Glass Pill button with custom spring scale-down and optional long-press.
 */
@Composable
fun GlassPillButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    active: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalSlatePalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.94f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "pillScale"
    )

    val clickMod = if (onLongClick != null) {
        Modifier.pointerInput(onClick, onLongClick) {
            detectTapGestures(
                onTap = { onClick() },
                onLongPress = { onLongClick() }
            )
        }
    } else {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick
        )
    }

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .liquidGlass(
                shape = CircleShape,
                cornerRadius = 999.dp,
                surfaceColorOverride = if (active) palette.glassBubbleActive else null
            )
            .then(clickMod),
        contentAlignment = Alignment.Center,
        content = content
    )
}
