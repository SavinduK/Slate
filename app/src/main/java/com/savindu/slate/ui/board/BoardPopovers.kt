package com.savindu.slate.ui.board

import android.graphics.Color as AndroidColor
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.savindu.slate.model.DefaultColorSwatches
import com.savindu.slate.model.EraserMode
import com.savindu.slate.model.ToolPreset
import com.savindu.slate.model.ToolType
import com.savindu.slate.ui.components.GlassCapsule
import com.savindu.slate.ui.components.GlassPillButton
import com.savindu.slate.ui.components.SlateIconType
import com.savindu.slate.ui.components.SlateVectorIcon
import com.savindu.slate.ui.components.liquidGlass
import com.savindu.slate.viewmodel.ActivePopover
import kotlin.math.roundToInt

/**
 * Animated Liquid Glass popover wrapper that morphs and expands smoothly from the top capsule.
 */
@Composable
fun LiquidPopoverContainer(
    visible: Boolean,
    transformOrigin: TransformOrigin = TransformOrigin(0.5f, 0f),
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(spring(stiffness = Spring.StiffnessMedium)) +
            scaleIn(
                initialScale = 0.84f,
                transformOrigin = transformOrigin,
                animationSpec = spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessMediumLow)
            ) +
            expandVertically(
                expandFrom = Alignment.Top,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
            ),
        exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) +
            scaleOut(
                targetScale = 0.88f,
                transformOrigin = transformOrigin,
                animationSpec = spring(stiffness = Spring.StiffnessMedium)
            ) +
            shrinkVertically(shrinkTowards = Alignment.Top),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 270.dp, max = 330.dp)
                .liquidGlass(
                    shape = RoundedCornerShape(30.dp),
                    cornerRadius = 30.dp,
                    elevation = 18.dp
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {} // Consume taps inside popover
                )
                .padding(18.dp)
        ) {
            content()
        }
    }
}

/**
 * Pen & Highlighter Liquid Glass Settings Popover:
 * - Live S-curve stroke preview (round cap for Pen, flat/chisel tip for Highlighter)
 * - Size slider
 * - Opacity slider
 * - Row of preset color dots + expandable custom HSV spectrum picker
 */
@Composable
fun BrushSettingsGlassPopover(
    isHighlighter: Boolean,
    colorArgb: Long,
    size: Float,
    opacity: Float,
    fingerDraws: Boolean,
    onColorChange: (Long) -> Unit,
    onSizeChange: (Float) -> Unit,
    onOpacityChange: (Float) -> Unit,
    onToggleFingerDraws: (Boolean) -> Unit
) {
    var showCustomSpectrum by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Live Stroke Preview Capsule
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.12f))
                .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 22.dp)
            ) {
                val path = Path().apply {
                    moveTo(0f, this@Canvas.size.height * 0.68f)
                    quadraticTo(
                        this@Canvas.size.width * 0.30f,
                        this@Canvas.size.height * 0.12f,
                        this@Canvas.size.width * 0.54f,
                        this@Canvas.size.height * 0.52f
                    )
                    quadraticTo(
                        this@Canvas.size.width * 0.78f,
                        this@Canvas.size.height * 0.88f,
                        this@Canvas.size.width,
                        this@Canvas.size.height * 0.28f
                    )
                }
                val previewColor = Color(colorArgb.toInt()).copy(alpha = opacity.coerceIn(0.08f, 1f))
                drawPath(
                    path = path,
                    color = previewColor,
                    style = Stroke(
                        width = size.coerceAtMost(34f),
                        cap = if (isHighlighter) StrokeCap.Butt else StrokeCap.Round,
                        join = if (isHighlighter) StrokeJoin.Bevel else StrokeJoin.Round
                    )
                )
            }
        }

        // Size Slider
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.label_size),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.85f)
                )
                Text(
                    text = "${size.roundToInt()} px",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )
            }
            GlassSlider(
                value = size,
                onValueChange = onSizeChange,
                valueRange = if (isHighlighter) 10f..60f else 1.5f..38f,
                testTag = "brush_size_slider"
            )
        }

        // Opacity Slider
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.label_opacity),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.85f)
                )
                Text(
                    text = "${(opacity * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )
            }
            GlassSlider(
                value = opacity,
                onValueChange = onOpacityChange,
                valueRange = if (isHighlighter) 0.12f..0.80f else 0.15f..1.0f,
                testTag = "brush_opacity_slider"
            )
        }

        // Preset Color Dots + Custom Rainbow Dot
        ColorDotsRow(
            selectedColorArgb = colorArgb,
            showCustom = showCustomSpectrum,
            onSelectColor = onColorChange,
            onToggleCustom = { showCustomSpectrum = !showCustomSpectrum }
        )

        AnimatedVisibility(visible = showCustomSpectrum) {
            CustomHueSpectrumBar(
                currentColorArgb = colorArgb,
                onColorPicked = onColorChange
            )
        }

        // Subtle Stylus vs Touch input pill (Default: Finger Scrolls & Stylus Draws; optional Finger Draw for non-stylus phones)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.10f))
                .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            EraserModeChip(
                label = "Stylus Only",
                selected = !fingerDraws,
                onClick = { onToggleFingerDraws(false) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("input_mode_stylus")
            )
            EraserModeChip(
                label = "Finger Draw",
                selected = fingerDraws,
                onClick = { onToggleFingerDraws(true) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("input_mode_finger")
            )
        }
    }
}

/**
 * Eraser Liquid Glass Popover:
 * - Mode toggle capsule: "Area" vs "Line"
 * - Size slider + live circular eraser cursor preview
 */
@Composable
fun EraserSettingsGlassPopover(
    eraserSize: Float,
    eraserMode: EraserMode,
    onSizeChange: (Float) -> Unit,
    onModeChange: (EraserMode) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Capsule Mode Toggle: Area / Line
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.12f))
                .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            EraserModeChip(
                label = stringResource(R.string.eraser_area),
                selected = eraserMode == EraserMode.AREA,
                onClick = { onModeChange(EraserMode.AREA) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("eraser_mode_area")
            )
            EraserModeChip(
                label = stringResource(R.string.eraser_line),
                selected = eraserMode == EraserMode.LINE,
                onClick = { onModeChange(EraserMode.LINE) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("eraser_mode_line")
            )
        }

        // Circular Eraser Cursor Preview
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(60.dp)) {
                val r = (eraserSize * 0.5f).coerceIn(4f, 28f)
                drawCircle(
                    color = Color.White.copy(alpha = 0.22f),
                    radius = r
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.90f),
                    radius = r,
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }
        }

        // Size Slider
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.label_size),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.85f)
                )
                Text(
                    text = "${eraserSize.roundToInt()} px",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )
            }
            GlassSlider(
                value = eraserSize,
                onValueChange = onSizeChange,
                valueRange = 8f..80f,
                testTag = "eraser_size_slider"
            )
        }
    }
}

@Composable
private fun EraserModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 40.dp)
            .clip(CircleShape)
            .background(if (selected) Color.White.copy(alpha = 0.30f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) Color.White else Color.White.copy(alpha = 0.72f)
        )
    }
}

/**
 * Text Tool Liquid Glass Popover:
 * - Basic font size slider & color dots + custom picker
 */
@Composable
fun TextSettingsGlassPopover(
    textColorArgb: Long,
    fontSize: Float,
    onColorChange: (Long) -> Unit,
    onSizeChange: (Float) -> Unit
) {
    var showCustom by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.label_size),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.85f)
            )
            Text(
                text = "${fontSize.roundToInt()} pt",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White
            )
        }
        GlassSlider(
            value = fontSize,
            onValueChange = onSizeChange,
            valueRange = 14f..56f,
            testTag = "text_size_slider"
        )

        ColorDotsRow(
            selectedColorArgb = textColorArgb,
            showCustom = showCustom,
            onSelectColor = onColorChange,
            onToggleCustom = { showCustom = !showCustom }
        )

        AnimatedVisibility(visible = showCustom) {
            CustomHueSpectrumBar(
                currentColorArgb = textColorArgb,
                onColorPicked = onColorChange
            )
        }
    }
}

/**
 * Import Image Glass Menu Popover:
 * - Choose from System Photo Picker
 * - Paste Image from Clipboard
 */
@Composable
fun ImportImageGlassPopover(
    onPickPhoto: () -> Unit,
    onPasteClipboard: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GlassPopoverActionRow(
            icon = SlateIconType.PHOTO,
            label = stringResource(R.string.action_pick_photo),
            testTag = "import_pick_photo_button",
            onClick = onPickPhoto
        )
        GlassPopoverActionRow(
            icon = SlateIconType.CLIPBOARD,
            label = stringResource(R.string.action_paste_clipboard),
            testTag = "import_paste_clipboard_button",
            onClick = onPasteClipboard
        )
    }
}

/**
 * Share PNG Glass Popover:
 * - Toggle between Solid Background and Transparent PNG
 * - Export & Share button
 */
@Composable
fun ShareExportGlassPopover(
    onExportShare: (solidBackground: Boolean) -> Unit
) {
    var solidBg by remember { mutableStateOf(true) }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            text = stringResource(R.string.share_title),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.12f))
                .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            EraserModeChip(
                label = stringResource(R.string.share_bg_solid),
                selected = solidBg,
                onClick = { solidBg = true },
                modifier = Modifier
                    .weight(1f)
                    .testTag("share_mode_solid")
            )
            EraserModeChip(
                label = stringResource(R.string.share_bg_transparent),
                selected = !solidBg,
                onClick = { solidBg = false },
                modifier = Modifier
                    .weight(1f)
                    .testTag("share_mode_transparent")
            )
        }

        GlassPillButton(
            onClick = { onExportShare(solidBg) },
            active = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("confirm_share_png_button")
        ) {
            Row(
                modifier = Modifier.padding(vertical = 12.dp, horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SlateVectorIcon(
                    icon = SlateIconType.SHARE,
                    contentDescription = null,
                    size = 18.dp,
                    tint = Color.White
                )
                Text(
                    text = stringResource(R.string.share_export_button),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = Color.White
                )
            }
        }
    }
}

@Composable
private fun GlassPopoverActionRow(
    icon: SlateIconType,
    label: String,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .testTag(testTag)
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.13f))
            .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SlateVectorIcon(
            icon = icon,
            contentDescription = null,
            size = 19.dp,
            tint = Color.White
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White
        )
    }
}

/**
 * Right-edge slim vertical Liquid Glass Favourites Capsule holding 3 preset slots.
 * - Shows a circle preview of saved Pen or Highlighter (color, scaled size, opacity)
 * - Tap to instantly switch to preset
 * - Long-press to save current Pen/Highlighter settings into that slot
 * - Small luminous ring around the active slot
 */
@Composable
fun FavouritesVerticalGlassCapsule(
    favourites: List<ToolPreset>,
    activeIndex: Int,
    onSelectSlot: (Int) -> Unit,
    onSaveSlot: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    GlassCapsule(
        modifier = modifier.testTag("favourites_capsule"),
        cornerRadius = 999.dp,
        elevation = 14.dp
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            favourites.take(3).forEachIndexed { index, preset ->
                val isSelected = index == activeIndex
                var pressed by remember { mutableStateOf(false) }
                val scale by animateFloatAsState(
                    targetValue = if (pressed) 0.85f else 1f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                    label = "favSlotScale"
                )

                Box(
                    modifier = Modifier
                        .testTag("favourite_slot_$index")
                        .size(44.dp)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        }
                        .pointerInput(index, preset) {
                            detectTapGestures(
                                onPress = {
                                    pressed = true
                                    tryAwaitRelease()
                                    pressed = false
                                },
                                onTap = { onSelectSlot(index) },
                                onLongPress = { onSaveSlot(index) }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.size(38.dp)) {
                        // Active luminous ring around slot
                        if (isSelected) {
                            drawCircle(
                                color = Color.White.copy(alpha = 0.92f),
                                radius = size.minDimension * 0.47f,
                                style = Stroke(width = 1.8.dp.toPx())
                            )
                        } else {
                            drawCircle(
                                color = Color.White.copy(alpha = 0.22f),
                                radius = size.minDimension * 0.44f,
                                style = Stroke(width = 1.dp.toPx())
                            )
                        }

                        // Subtle glass well
                        drawCircle(
                            color = Color.White.copy(alpha = 0.10f),
                            radius = size.minDimension * 0.36f
                        )

                        // Preview dot scaled by brush size & opacity
                        val normRadius = when (preset.tool) {
                            ToolType.HIGHLIGHTER -> (preset.size / 60f).coerceIn(0.35f, 0.82f)
                            else -> (preset.size / 36f).coerceIn(0.24f, 0.78f)
                        } * (size.minDimension * 0.36f)

                        val previewColor = Color(preset.colorArgb.toInt())
                            .copy(alpha = preset.opacity.coerceIn(0.32f, 1f))

                        drawCircle(
                            color = previewColor,
                            radius = normRadius
                        )

                        // Tiny chisel slash indicator if Highlighter preset
                        if (preset.tool == ToolType.HIGHLIGHTER) {
                            drawLine(
                                color = Color.White.copy(alpha = 0.75f),
                                start = Offset(size.width * 0.36f, size.height * 0.64f),
                                end = Offset(size.width * 0.64f, size.height * 0.36f),
                                strokeWidth = 1.3.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorDotsRow(
    selectedColorArgb: Long,
    showCustom: Boolean,
    onSelectColor: (Long) -> Unit,
    onToggleCustom: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        DefaultColorSwatches.forEachIndexed { idx, swatch ->
            val isSelected = !showCustom && (swatch and 0x00FFFFFFL) == (selectedColorArgb and 0x00FFFFFFL)
            Box(
                modifier = Modifier
                    .testTag("color_swatch_$idx")
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(swatch.toInt()))
                    .border(
                        width = if (isSelected) 2.2.dp else 1.dp,
                        color = if (isSelected) Color.White else Color.White.copy(alpha = 0.35f),
                        shape = CircleShape
                    )
                    .clickable { onSelectColor(swatch) }
            )
        }

        // Custom spectrum toggle dot
        Box(
            modifier = Modifier
                .testTag("custom_color_toggle")
                .size(28.dp)
                .clip(CircleShape)
                .background(
                    Brush.sweepGradient(
                        listOf(
                            Color(0xFFFF3B30),
                            Color(0xFFFFCC00),
                            Color(0xFF34C759),
                            Color(0xFF00C7BE),
                            Color(0xFF007AFF),
                            Color(0xFFAF52DE),
                            Color(0xFFFF3B30)
                        )
                    )
                )
                .border(
                    width = if (showCustom) 2.4.dp else 1.dp,
                    color = Color.White,
                    shape = CircleShape
                )
                .clickable(onClick = onToggleCustom)
        )
    }
}

@Composable
private fun CustomHueSpectrumBar(
    currentColorArgb: Long,
    onColorPicked: (Long) -> Unit
) {
    val hsv = remember(currentColorArgb) {
        FloatArray(3).also { AndroidColor.colorToHSV(currentColorArgb.toInt(), it) }
    }
    var hue by remember { mutableFloatStateOf(hsv[0]) }
    var saturation by remember { mutableFloatStateOf(hsv[1].coerceAtLeast(0.75f)) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .clip(CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        hue = frac * 360f
                        val c = AndroidColor.HSVToColor(floatArrayOf(hue, saturation, 0.96f))
                        onColorPicked(c.toLong() and 0xFFFFFFFFL)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val frac = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        hue = frac * 360f
                        val c = AndroidColor.HSVToColor(floatArrayOf(hue, saturation, 0.96f))
                        onColorPicked(c.toLong() and 0xFFFFFFFFL)
                    }
                }
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.hsv(0f, 0.9f, 0.96f),
                            Color.hsv(60f, 0.9f, 0.96f),
                            Color.hsv(120f, 0.9f, 0.96f),
                            Color.hsv(180f, 0.9f, 0.96f),
                            Color.hsv(240f, 0.9f, 0.96f),
                            Color.hsv(300f, 0.9f, 0.96f),
                            Color.hsv(360f, 0.9f, 0.96f)
                        )
                    )
                )
                val x = (hue / 360f).coerceIn(0f, 1f) * size.width
                drawCircle(
                    color = Color.White,
                    radius = size.height * 0.40f,
                    center = Offset(x, size.height / 2f),
                    style = Stroke(width = 2.2.dp.toPx())
                )
            }
        }
    }
}

@Composable
private fun GlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    testTag: String
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        colors = SliderDefaults.colors(
            thumbColor = Color.White,
            activeTrackColor = Color.White.copy(alpha = 0.88f),
            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .testTag(testTag)
    )
}
