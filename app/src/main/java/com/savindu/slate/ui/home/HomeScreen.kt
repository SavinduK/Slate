package com.savindu.slate.ui.home

import android.graphics.Bitmap
import android.text.format.DateUtils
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.SlateSummary
import com.savindu.slate.ui.components.GlassCircleButton
import com.savindu.slate.ui.components.GlassPillButton
import com.savindu.slate.ui.components.ProvideLiquidGlassBackdrop
import com.savindu.slate.ui.components.SlateIconType
import com.savindu.slate.ui.components.SlateVectorIcon
import com.savindu.slate.ui.components.liquidGlass
import com.savindu.slate.ui.components.liquidGlassBackdropSource
import com.savindu.slate.ui.components.rememberLiquidGlassBackdrop
import com.savindu.slate.ui.theme.LocalSlatePalette
import com.savindu.slate.viewmodel.HomeUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    uiState: HomeUiState,
    repository: SlateRepository,
    onCreateNew: () -> Unit,
    onOpenSlate: (String) -> Unit,
    onRenameSlate: (String, String) -> Unit,
    onDeleteSlate: (String) -> Unit,
    onToggleDarkMode: () -> Unit,
    onToggleHandDraw: () -> Unit
) {
    val palette = LocalSlatePalette.current
    val backdropState = rememberLiquidGlassBackdrop()

    var showSettingsDropdown by remember { mutableStateOf(false) }
    var contextMenuSlate by remember { mutableStateOf<SlateSummary?>(null) }
    var renameDialogSlate by remember { mutableStateOf<SlateSummary?>(null) }

    ProvideLiquidGlassBackdrop(backdropState = backdropState) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 1. Live Backdrop Layer: Gradient + Atmospheric Light Orbs so Liquid Glass cards,
            // buttons, and dropdowns genuinely blur & saturate the vivid background behind them!
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .liquidGlassBackdropSource(backdropState)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(palette.homeBackgroundTop, palette.homeBackgroundBottom)
                        )
                    )
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                palette.accentGlow.copy(alpha = if (palette.isDark) 0.22f else 0.16f),
                                Color.Transparent
                            ),
                            center = Offset(size.width * 0.85f, size.height * 0.14f),
                            radius = size.minDimension * 0.68f
                        ),
                        center = Offset(size.width * 0.85f, size.height * 0.14f),
                        radius = size.minDimension * 0.68f
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF8B5CF6).copy(alpha = if (palette.isDark) 0.16f else 0.11f),
                                Color.Transparent
                            ),
                            center = Offset(size.width * 0.14f, size.height * 0.78f),
                            radius = size.minDimension * 0.58f
                        ),
                        center = Offset(size.width * 0.14f, size.height * 0.78f),
                        radius = size.minDimension * 0.58f
                    )
                }
            }

            // 2. Foreground Content (Header, 2-Column Glass Cards Grid, Floating "New" Pill)
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val columns = if (maxWidth >= 840.dp) 3 else 2

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                ) {
                    // Header: Large light-weight "Slates" title + Top-Right Settings Glass Circle Button
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.home_title),
                            style = MaterialTheme.typography.displayLarge.copy(
                                fontWeight = FontWeight.Light,
                                fontSize = 44.sp
                            ),
                            color = palette.textPrimary,
                            modifier = Modifier.testTag("home_title_text")
                        )

                        GlassCircleButton(
                            icon = SlateIconType.SETTINGS,
                            contentDescription = stringResource(R.string.action_settings),
                            onClick = { showSettingsDropdown = !showSettingsDropdown },
                            size = 48.dp,
                            iconSize = 24.dp,
                            active = showSettingsDropdown,
                            testTagName = "home_settings_button"
                        )
                    }

                    if (!uiState.isLoading && uiState.slates.isEmpty()) {
                        EmptySlatesView(
                            onCreateFirst = onCreateNew,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columns),
                            contentPadding = PaddingValues(
                                start = 20.dp,
                                end = 20.dp,
                                top = 4.dp,
                                bottom = 120.dp
                            ),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .testTag("slates_grid")
                        ) {
                            items(
                                items = uiState.slates,
                                key = { it.id }
                            ) { slate ->
                                SlateGridGlassCard(
                                    slate = slate,
                                    repository = repository,
                                    onClick = { onOpenSlate(slate.id) },
                                    onLongPress = { contextMenuSlate = slate }
                                )
                            }
                        }
                    }
                }

                // Floating Liquid Glass "New" capsule button
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(end = 24.dp, bottom = 24.dp)
                ) {
                    GlassPillButton(
                        onClick = onCreateNew,
                        modifier = Modifier.testTag("home_new_slate_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SlateVectorIcon(
                                icon = SlateIconType.PLUS,
                                contentDescription = null,
                                size = 23.dp,
                                tint = palette.iconTint
                            )
                            Text(
                                text = stringResource(R.string.new_slate),
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.3.sp
                                ),
                                color = palette.textPrimary
                            )
                        }
                    }
                }
            }

            // 3. Top-Right Liquid Glass Settings Dropdown
            if (showSettingsDropdown) {
                // Invisible outside-tap catcher
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { showSettingsDropdown = false }
                        )
                )
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(top = 74.dp, end = 24.dp)
            ) {
                AnimatedVisibility(
                    visible = showSettingsDropdown,
                    enter = fadeIn(spring(stiffness = Spring.StiffnessMedium)) +
                        scaleIn(
                            initialScale = 0.88f,
                            transformOrigin = TransformOrigin(0.9f, 0f),
                            animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow)
                        ) +
                        expandVertically(expandFrom = Alignment.Top),
                    exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) +
                        scaleOut(
                            targetScale = 0.90f,
                            transformOrigin = TransformOrigin(0.9f, 0f)
                        ) +
                        shrinkVertically(shrinkTowards = Alignment.Top)
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(min = 236.dp, max = 280.dp)
                            .liquidGlass(shape = RoundedCornerShape(28.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {}
                            )
                            .padding(14.dp)
                            .testTag("home_settings_dropdown"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val handDrawLabel = if (uiState.handDrawEnabled) {
                            stringResource(R.string.turn_off_hand_draw)
                        } else {
                            stringResource(R.string.turn_on_hand_draw)
                        }

                        GlassContextActionPill(
                            icon = SlateIconType.HAND,
                            label = handDrawLabel,
                            tint = palette.textPrimary,
                            isActive = uiState.handDrawEnabled,
                            testTag = "settings_hand_draw_toggle",
                            onClick = {
                                onToggleHandDraw()
                                showSettingsDropdown = false
                            }
                        )

                        GlassContextActionPill(
                            icon = if (uiState.darkMode) SlateIconType.SUN else SlateIconType.MOON,
                            label = if (uiState.darkMode) {
                                stringResource(R.string.switch_to_light_mode)
                            } else {
                                stringResource(R.string.switch_to_dark_mode)
                            },
                            tint = palette.textPrimary,
                            testTag = "theme_toggle_button",
                            onClick = {
                                onToggleDarkMode()
                                showSettingsDropdown = false
                            }
                        )
                    }
                }
            }

            // 4. Long-press Liquid Glass Context Menu (Rename / Delete)
            AnimatedVisibility(
                visible = contextMenuSlate != null,
                enter = fadeIn() + scaleIn(
                    initialScale = 0.90f,
                    animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium)
                ),
                exit = fadeOut() + scaleOut(targetScale = 0.92f)
            ) {
                val targetSlate = contextMenuSlate
                if (targetSlate != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.08f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { contextMenuSlate = null }
                            )
                            .windowInsetsPadding(WindowInsets.safeDrawing),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 250.dp, max = 310.dp)
                                .liquidGlass(shape = RoundedCornerShape(32.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {}
                                )
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = targetSlate.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )

                            GlassContextActionPill(
                                icon = SlateIconType.EDIT,
                                label = stringResource(R.string.rename_slate),
                                tint = palette.textPrimary,
                                testTag = "context_rename_button",
                                onClick = {
                                    contextMenuSlate = null
                                    renameDialogSlate = targetSlate
                                }
                            )

                            GlassContextActionPill(
                                icon = SlateIconType.TRASH,
                                label = stringResource(R.string.delete_slate),
                                tint = Color(0xFFE11D48),
                                testTag = "context_delete_button",
                                onClick = {
                                    val idToDelete = targetSlate.id
                                    contextMenuSlate = null
                                    onDeleteSlate(idToDelete)
                                }
                            )
                        }
                    }
                }
            }

            // 5. Rename Glass Popover Dialog
            AnimatedVisibility(
                visible = renameDialogSlate != null,
                enter = fadeIn() + scaleIn(initialScale = 0.92f),
                exit = fadeOut() + scaleOut(targetScale = 0.92f)
            ) {
                val targetSlate = renameDialogSlate
                if (targetSlate != null) {
                    var draftName by remember(targetSlate.id) { mutableStateOf(targetSlate.title) }
                    val focusRequester = remember { FocusRequester() }

                    LaunchedEffect(targetSlate.id) {
                        focusRequester.requestFocus()
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.08f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { renameDialogSlate = null }
                            )
                            .windowInsetsPadding(WindowInsets.safeDrawing),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 280.dp, max = 340.dp)
                                .liquidGlass(shape = RoundedCornerShape(32.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {}
                                )
                                .padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.rename_slate),
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.textPrimary
                            )

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = if (palette.isDark) 0.10f else 0.22f))
                                    .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape)
                                    .padding(horizontal = 18.dp, vertical = 12.dp)
                            ) {
                                BasicTextField(
                                    value = draftName,
                                    onValueChange = { draftName = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.textPrimary),
                                    cursorBrush = SolidColor(palette.textPrimary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            onRenameSlate(targetSlate.id, draftName)
                                            renameDialogSlate = null
                                        }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(focusRequester)
                                        .testTag("rename_dialog_input")
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                            ) {
                                GlassPillButton(
                                    onClick = { renameDialogSlate = null },
                                    modifier = Modifier.testTag("rename_cancel_button")
                                ) {
                                    Text(
                                        text = stringResource(R.string.cancel),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textSecondary,
                                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                                    )
                                }
                                GlassPillButton(
                                    onClick = {
                                        onRenameSlate(targetSlate.id, draftName)
                                        renameDialogSlate = null
                                    },
                                    active = true,
                                    modifier = Modifier.testTag("rename_save_button")
                                ) {
                                    Text(
                                        text = stringResource(R.string.save),
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = palette.textPrimary,
                                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassContextActionPill(
    icon: SlateIconType,
    label: String,
    tint: Color,
    testTag: String,
    isActive: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalSlatePalette.current
    Row(
        modifier = Modifier
            .testTag(testTag)
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(
                if (isActive) {
                    palette.glassBubbleActive
                } else {
                    Color.White.copy(alpha = if (palette.isDark) 0.08f else 0.16f)
                }
            )
            .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SlateVectorIcon(
            icon = icon,
            contentDescription = null,
            size = 22.dp,
            tint = tint
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint
        )
    }
}

@Composable
private fun SlateGridGlassCard(
    slate: SlateSummary,
    repository: SlateRepository,
    onClick: () -> Unit,
    onLongPress: () -> Unit
) {
    val palette = LocalSlatePalette.current
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "slateCardScale"
    )
    val pressBrighten by animateFloatAsState(
        targetValue = if (pressed) palette.glassPressedBrightenAlpha else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "slateCardBrighten"
    )

    val thumbnail by produceState<Bitmap?>(initialValue = null, slate.id, slate.updatedAt) {
        value = withContext(Dispatchers.IO) {
            repository.getThumbnailBitmapSync(slate.id)
        }
    }

    val relativeTime = remember(slate.updatedAt) {
        DateUtils.getRelativeTimeSpanString(
            slate.updatedAt,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_RELATIVE
        ).toString()
    }

    val cardShape = RoundedCornerShape(28.dp)

    Column(
        modifier = Modifier
            .testTag("slate_card_${slate.id}")
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            // Same unified Modifier.liquidGlass(shape) used everywhere!
            .liquidGlass(
                shape = cardShape,
                brightenAlpha = pressBrighten
            )
            .pointerInput(slate.id) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        tryAwaitRelease()
                        pressed = false
                    },
                    onTap = { onClick() },
                    onLongPress = { onLongPress() }
                )
            }
            .padding(12.dp)
    ) {
        // Preview Canvas Window inside the glass card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1.22f)
                .clip(RoundedCornerShape(20.dp))
                .background(palette.canvasBackground.copy(alpha = 0.85f))
                .border(
                    width = 1.dp,
                    color = Color.White.copy(alpha = if (palette.isDark) 0.14f else 0.45f),
                    shape = RoundedCornerShape(20.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            val bmp = thumbnail
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = slate.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(6.dp)
                )
            } else {
                Canvas(modifier = Modifier.size(44.dp)) {
                    val c = palette.iconTint.copy(alpha = 0.25f)
                    val path = Path().apply {
                        moveTo(size.width * 0.15f, size.height * 0.70f)
                        quadraticTo(
                            size.width * 0.45f,
                            size.height * 0.20f,
                            size.width * 0.85f,
                            size.height * 0.50f
                        )
                    }
                    drawPath(
                        path = path,
                        color = c,
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = slate.title,
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = relativeTime,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

@Composable
private fun EmptySlatesView(
    onCreateFirst: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalSlatePalette.current

    Column(
        modifier = modifier
            .padding(horizontal = 32.dp)
            .testTag("empty_state_container"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(164.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onCreateFirst
                ),
            contentAlignment = Alignment.Center
        ) {
            // Back tilted liquid glass sheet
            Box(
                modifier = Modifier
                    .size(116.dp, 92.dp)
                    .offset(x = (-12).dp, y = (-8).dp)
                    .graphicsLayer { rotationZ = -8f }
                    .liquidGlass(shape = RoundedCornerShape(26.dp))
            )

            // Front frosted liquid glass slate with flowing vector curve
            Box(
                modifier = Modifier
                    .size(124.dp, 98.dp)
                    .offset(x = 8.dp, y = 8.dp)
                    .graphicsLayer { rotationZ = 4f }
                    .liquidGlass(shape = RoundedCornerShape(28.dp)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(72.dp, 52.dp)) {
                    val curve = Path().apply {
                        moveTo(size.width * 0.10f, size.height * 0.76f)
                        quadraticTo(
                            size.width * 0.35f,
                            size.height * 0.12f,
                            size.width * 0.58f,
                            size.height * 0.55f
                        )
                        quadraticTo(
                            size.width * 0.76f,
                            size.height * 0.88f,
                            size.width * 0.92f,
                            size.height * 0.24f
                        )
                    }
                    drawPath(
                        path = curve,
                        color = palette.iconTint,
                        style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)
                    )
                    drawCircle(
                        color = palette.accentGlow,
                        radius = 4.2.dp.toPx(),
                        center = Offset(size.width * 0.92f, size.height * 0.24f)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = stringResource(R.string.empty_state_title),
            style = MaterialTheme.typography.headlineMedium,
            color = palette.textPrimary,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(R.string.empty_state_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = palette.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp)
        )
    }
}
