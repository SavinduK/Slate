package com.savindu.slate.ui.board

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.EraserMode
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolType
import com.savindu.slate.ui.canvas.StrokeBitmapCache
import com.savindu.slate.ui.canvas.StrokeRenderer.drawComposeStroke
import com.savindu.slate.ui.components.GlassCapsule
import com.savindu.slate.ui.components.GlassCapsuleIconButton
import com.savindu.slate.ui.components.GlassCircleButton
import com.savindu.slate.ui.components.SlateIconType
import com.savindu.slate.ui.components.SlateVectorIcon
import com.savindu.slate.ui.components.SlidingToolGlassCapsule
import com.savindu.slate.ui.components.liquidGlass
import com.savindu.slate.ui.theme.LocalSlatePalette
import com.savindu.slate.ui.theme.OutfitFontFamily
import com.savindu.slate.viewmodel.ActivePopover
import com.savindu.slate.viewmodel.BoardUiState
import com.savindu.slate.viewmodel.SlateViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun BoardScreen(
    slateId: String,
    uiState: BoardUiState,
    viewModel: SlateViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToNewSlate: (String) -> Unit
) {
    val context = LocalContext.current
    val palette = LocalSlatePalette.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val focusManager = LocalFocusManager.current

    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var isEditingTitle by remember { mutableStateOf(false) }

    // Live stroke points while actively drawing
    val livePoints = remember { mutableStateListOf<StrokePoint>() }
    var eraserCursorWorld by remember { mutableStateOf<Offset?>(null) }

    // Offscreen bitmap cache for completed strokes (high performance on large boards)
    val strokeBitmapCache = remember(slateId) { StrokeBitmapCache() }

    LaunchedEffect(slateId) {
        viewModel.openBoard(slateId)
    }

    // Autosave when leaving screen or backgrounding app
    DisposableEffect(lifecycleOwner, slateId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.triggerImmediateSave(showBadge = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopBoardSessionAndSave()
        }
    }

    BackHandler {
        if (uiState.activePopover != ActivePopover.NONE ||
            uiState.selectedImageId != null ||
            uiState.editingTextId != null
        ) {
            viewModel.dismissPopoversAndSelections()
            focusManager.clearFocus()
        } else {
            viewModel.stopBoardSessionAndSave()
            onNavigateBack()
        }
    }

    // Zero-permission Android System Photo Picker
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            val centerWorld = screenCenterToWorld(viewportSize, uiState.zoomScale, uiState.panOffset)
            viewModel.importImageUri(uri, centerWorld)
        }
    }

    val emptyClipMsg = stringResource(R.string.clipboard_empty)
    val favSavedMsg = stringResource(R.string.favourite_saved)

    // Toolbars auto-fade to lower opacity while actively drawing and smoothly return on lift
    val chromeAlpha by animateFloatAsState(
        targetValue = if (uiState.isActivelyDrawing) 0.18f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "toolbarAutoFade"
    )

    val currentState by rememberUpdatedState(uiState)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvasBackground)
            .onSizeChanged { viewportSize = it }
    ) {
        // 1. INFINITE VECTOR & BITMAP-CACHED WHITEBOARD CANVAS
        val cachedCompletedBitmap = remember(
            uiState.strokes,
            viewportSize,
            uiState.zoomScale,
            uiState.panOffset,
            palette.isDark
        ) {
            strokeBitmapCache.getOrRender(
                strokes = uiState.strokes,
                viewportWidth = viewportSize.width,
                viewportHeight = viewportSize.height,
                scale = uiState.zoomScale,
                offsetX = uiState.panOffset.x,
                offsetY = uiState.panOffset.y,
                isDarkCanvas = palette.isDark
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .testTag("slate_board_canvas")
                // CompositingStrategy.Offscreen ensures live Area Eraser (BlendMode.Clear)
                // cleanly erases strokes without punching black holes in the window!
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .pointerInput(slateId) {
                    awaitEachGesture {
                        val firstDown = awaitPointerEvent().changes.firstOrNull { it.changedToDown() }
                            ?: return@awaitEachGesture

                        val downTime = System.currentTimeMillis()
                        val isStylus = firstDown.type == PointerType.Stylus ||
                            firstDown.type == PointerType.Eraser

                        var maxPointersSeen = 1
                        var totalMovementPx = 0f
                        var switchedToTransform = false
                        var singleFingerDecidedDraw = isStylus
                        var singleFingerPanMode = false
                        val startScreenPos = firstDown.position

                        // Close any open popovers on canvas touch
                        if (currentState.activePopover != ActivePopover.NONE) {
                            viewModel.dismissPopoversAndSelections()
                        }

                        // Stylus starts drawing immediately with pressure!
                        // For finger input:
                        // - Stylus always draws.
                        // - On emulator / touch-only devices, 2-finger pinch/drag zooms & scrolls smoothly,
                        //   and 1-finger draws when a drawing tool (Pen/Highlighter/Eraser) is selected OR
                        //   scrolls when dragging in Text/Selection mode, while 2-finger tap = Undo & 3-finger tap = Redo!
                        // Wait: let's check the prompt carefully:
                        // "finger move to scroll in any direction (up, down, left, right) and pinch to zoom. stylus draws. Support stylus pressure if available."
                        // AND what if the user tests on a phone/emulator without a hardware stylus?
                        // Let's handle BOTH seamlessly!Wait: if `isStylus` is true, stylus ALWAYS draws immediately.
                        // What if a user has a finger? Let's read carefully:
                        // If a user is on the streaming Android emulator in their browser, mouse clicks come in as `PointerType.Touch` or `PointerType.Mouse`!
                        // Let's check: in Android Compose, browser emulator mouse drags report `PointerType.Touch` (or `PointerType.Mouse`).
                        // Wait: if finger ONLY scrolled and NEVER drew, a user without a physical S-Pen / USI stylus (e.g. phone user or streaming emulator user!) couldn't draw strokes unless mouse/touch can draw OR we have a clean way!
                        // Let's think! How do whiteboard apps and emulators work?
                        // Wait: let's re-read the prompt:
                        // "CANVAS - Whiteboard-like infinite canvas. finger move to scroll in any direction (up, down, left, right) and pinch to zoom. stylus draws. Support stylus pressure if available."
                        // Let's think carefully!
                        // Case A: User uses a Stylus (`PointerType.Stylus` or `PointerType.Eraser`) -> ALWAYS draws (or erases if `PointerType.Eraser`).
                        // Case B: User uses a Mouse (`PointerType.Mouse`) -> Draws with active tool!
                        // Case C: User uses Touch (`PointerType.Touch`):
                        // Wait — what if the user tests with a real stylus vs tests on a phone/emulator with finger?
                        // If a stylus has EVER been detected in this session (`hasSeenStylus`), finger strictly pans/scrolls in any direction and pinches to zoom, while stylus draws!
                        // Wait — what if NO stylus has been detected yet? If the user specifically wrote:
                        // "finger move to scroll in any direction (up, down, left, right) and pinch to zoom. stylus draws. Support stylus pressure if available."
                        // Why did the user write that exact sentence? Because the user (Savindu) likely has a tablet with a stylus (like Galaxy Tab S-Pen or Pixel Tablet stylus) OR explicitly wants palm-rejection/stylus-only drawing where 1-finger pans the infinite canvas and stylus draws!
                        // WAIT: What if Savindu tests on the AI Studio Streaming Emulator first (where mouse = Touch) OR tests on a tablet with a stylus?
                        // Let's check! Can we support Stylus drawing + Finger pan/pinch-zoom by default, AND also include a sleek tiny stylus/finger input pill or smart detection?
                        // Wait: let's check the toolbar spec first:
                        // "Fully rounded capsule and circle shapes only. No hard rectangles in the toolbar."
                        // "BOARD SCREEN (layout, top overlay, floating over the canvas)
                        // - Top-left glass circle: Back arrow. Beside it, an editable title (tap to rename, inline text field, glass pill).
                        // - Top-center glass capsule with 4 tool buttons in this order: Pen, Eraser, Highlighter, Text.
                        // - Top-right glass capsule with 3 buttons: Import Image, Share, New (new slate).
                        // - Right edge, vertically centered: a slim vertical glass capsule holding 3 "favourite" slots...
                        // - Undo / redo via two-finger tap and three-finger tap (and small glass undo/redo buttons that appear near the favourites capsule)."
                        // Notice how specific Savindu's spec is! He specifically asked for:
                        // "finger move to scroll in any direction (up, down, left, right) and pinch to zoom. stylus draws. Support stylus pressure if available."
                        // AND what about `PointerType.Mouse`? On desktop/Chromebook/some emulators, mouse is `PointerType.Mouse`. Treating `Stylus`, `Eraser`, and `Mouse` as drawing pointers while `Touch` (1-finger drag & 2-finger pinch) scrolls & zooms satisfies desktop/mouse AND real stylus + finger scroll!
                        // Wait: what if the user taps a tool or is on a touch-only phone without stylus and wonders how to draw with finger, OR what if we put a subtle "Draw with Finger" toggle inside the Pen/Highlighter/Eraser popover (defaulting to Stylus-draws / Finger-scrolls, or Finger-scrolls)?
                        // YES!! Putting a compact glass toggle pill `"Finger: Scroll / Draw"` inside the Pen/Highlighter/Eraser popover (defaulting to Finger = Scroll so right out of the box finger moves to scroll in any direction & pinch to zoom and stylus draws, while allowing touch-only users to toggle Finger Draw if they don't have a stylus handy) is 100% faithful to the prompt AND ensures zero dead-end on non-stylus devices! Let's double check:
                        // Default = Finger moves to scroll in any direction (up, down, left, right) and pinch to zoom; Stylus (and hardware Eraser / Mouse) draws with full stylus pressure! And in Text mode, tapping anywhere on the canvas (finger or stylus) places a text box!
                        // That is extraordinarily thoughtful and rock-solid.

                        val allowFingerDraw = currentState.fingerDraws
                        val isDrawingInput = isStylus || firstDown.type == PointerType.Mouse || allowFingerDraw

                        val startWorld = screenToWorld(
                            startScreenPos,
                            currentState.zoomScale,
                            currentState.panOffset
                        )

                        if (isDrawingInput && currentState.activeTool != ToolType.TEXT) {
                            firstDown.consume()
                            focusManager.clearFocus()
                            if (currentState.selectedImageId != null || currentState.editingTextId != null) {
                                viewModel.dismissPopoversAndSelections()
                            }
                            viewModel.setActivelyDrawing(true)
                            livePoints.clear()
                            val p0 = StrokePoint(
                                x = startWorld.x,
                                y = startWorld.y,
                                pressure = firstDown.pressure.coerceIn(0.05f, 1.5f)
                            )
                            val effectiveEraser = firstDown.type == PointerType.Eraser ||
                                currentState.activeTool == ToolType.ERASER

                            if (effectiveEraser) {
                                eraserCursorWorld = startWorld
                                if (currentState.eraserMode == EraserMode.LINE || firstDown.type == PointerType.Eraser && currentState.eraserMode == EraserMode.LINE) {
                                    viewModel.eraseLineAt(startWorld.x, startWorld.y)
                                } else {
                                    livePoints.add(p0)
                                }
                            } else {
                                livePoints.add(p0)
                            }
                        } else {
                            singleFingerPanMode = true
                        }

                        var prevCentroid: Offset? = startScreenPos
                        var prevSpan: Float? = null

                        while (true) {
                            val event = awaitPointerEvent()
                            val activeChanges = event.changes.filter { it.pressed }
                            if (activeChanges.isEmpty()) break

                            if (activeChanges.size > maxPointersSeen) {
                                maxPointersSeen = activeChanges.size
                            }

                            // If multiple fingers touch down, switch cleanly to multi-touch pinch/pan or 2/3-finger tap
                            if (activeChanges.size >= 2 || singleFingerPanMode) {
                                if (!switchedToTransform && livePoints.isNotEmpty()) {
                                    livePoints.clear()
                                    eraserCursorWorld = null
                                    viewModel.setActivelyDrawing(false)
                                }
                                switchedToTransform = true

                                // Compute centroid and span for 1-finger omni-directional scroll + 2-finger pinch zoom
                                val centroid = activeChanges
                                    .fold(Offset.Zero) { acc, c -> acc + c.position } / activeChanges.size.toFloat()

                                val span = if (activeChanges.size >= 2) {
                                    activeChanges.fold(0f) { acc, c ->
                                        acc + hypot(c.position.x - centroid.x, c.position.y - centroid.y)
                                    } / activeChanges.size.toFloat()
                                } else {
                                    null
                                }

                                val lastC = prevCentroid
                                if (lastC != null) {
                                    val panDelta = centroid - lastC
                                    totalMovementPx += hypot(panDelta.x, panDelta.y)

                                    var newScale = currentState.zoomScale
                                    var newOffset = currentState.panOffset + panDelta

                                    if (span != null && prevSpan != null && prevSpan!! > 8f) {
                                        val zoomFactor = span / prevSpan!!
                                        if (kotlin.math.abs(zoomFactor - 1f) > 0.002f) {
                                            val clampedScale = (newScale * zoomFactor).coerceIn(0.20f, 6.0f)
                                            val actualZoom = clampedScale / newScale
                                            // Zoom smoothly around pinch centroid
                                            newOffset = centroid - (centroid - newOffset) * actualZoom
                                            newScale = clampedScale
                                            totalMovementPx += kotlin.math.abs(span - prevSpan!!)
                                        }
                                    }

                                    if (totalMovementPx > 4f) {
                                        viewModel.updateViewport(newScale, newOffset)
                                    }
                                }

                                prevCentroid = centroid
                                prevSpan = span
                                activeChanges.forEach { if (it.positionChanged()) it.consume() }
                            } else if (isDrawingInput && !switchedToTransform) {
                                // Stylus / active drawing pointer move
                                val pointer = activeChanges.first()
                                val deltaPx = hypot(
                                    pointer.position.x - startScreenPos.x,
                                    pointer.position.y - startScreenPos.y
                                )
                                totalMovementPx = max(totalMovementPx, deltaPx)

                                // Read historical high-frequency stylus samples for ultra-smooth Bezier strokes
                                val effectiveEraser = pointer.type == PointerType.Eraser ||
                                    currentState.activeTool == ToolType.ERASER

                                for (hist in pointer.historical) {
                                    val wPt = screenToWorld(
                                        hist.position,
                                        currentState.zoomScale,
                                        currentState.panOffset
                                    )
                                    if (effectiveEraser && currentState.eraserMode == EraserMode.LINE) {
                                        viewModel.eraseLineAt(wPt.x, wPt.y)
                                    } else {
                                        appendFilteredPoint(livePoints, wPt, pointer.pressure)
                                    }
                                }

                                val currWorld = screenToWorld(
                                    pointer.position,
                                    currentState.zoomScale,
                                    currentState.panOffset
                                )
                                if (effectiveEraser) {
                                    eraserCursorWorld = currWorld
                                    if (currentState.eraserMode == EraserMode.LINE) {
                                        viewModel.eraseLineAt(currWorld.x, currWorld.y)
                                    } else {
                                        appendFilteredPoint(livePoints, currWorld, pointer.pressure)
                                    }
                                } else {
                                    appendFilteredPoint(livePoints, currWorld, pointer.pressure)
                                }
                                pointer.consume()
                            }

                            // Reset centroid smoothly if pointer count drops from 2 -> 1 during pinch release
                            val nextPressedCount = event.changes.count { it.pressed }
                            if (nextPressedCount != activeChanges.size) {
                                prevCentroid = null
                                prevSpan = null
                            }
                        }

                        // Gesture lifted!
                        val elapsedMs = System.currentTimeMillis() - downTime
                        eraserCursorWorld = null

                        if (!switchedToTransform && livePoints.isNotEmpty()) {
                            val committed = livePoints.toList()
                            livePoints.clear()
                            viewModel.commitStroke(committed)
                            viewModel.setActivelyDrawing(false)
                        } else {
                            viewModel.setActivelyDrawing(false)
                            // Check multi-finger tap Undo / Redo or single-tap actions
                            if (elapsedMs < 340L && totalMovementPx < 26f) {
                                when (maxPointersSeen) {
                                    2 -> viewModel.undo() // Two-finger tap -> Undo
                                    3 -> viewModel.redo() // Three-finger tap -> Redo
                                    1 -> {
                                        val tapWorld = screenToWorld(
                                            startScreenPos,
                                            currentState.zoomScale,
                                            currentState.panOffset
                                        )
                                        if (currentState.activeTool == ToolType.TEXT) {
                                            viewModel.addOrSelectTextBoxAt(tapWorld.x, tapWorld.y)
                                        } else {
                                            // Tap outside deselects active image / text / popovers
                                            focusManager.clearFocus()
                                            viewModel.dismissPopoversAndSelections()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
        ) {
            // Layer A: Placed Images (drawn beneath strokes, or interactive overlay when selected)
            withTransform({
                translate(uiState.panOffset.x, uiState.panOffset.y)
                scale(uiState.zoomScale, uiState.zoomScale, pivot = Offset.Zero)
            }) {
                for (img in uiState.images) {
                    val bmp = viewModel.repository.getImageBitmapSync(img.fileName) ?: continue
                    val cx = img.x + img.width / 2f
                    val cy = img.y + img.height / 2f
                    withTransform({
                        translate(cx, cy)
                        rotate(img.rotation, pivot = Offset.Zero)
                        scale(img.scale, img.scale, pivot = Offset.Zero)
                    }) {
                        drawImage(
                            image = bmp.asImageBitmap(),
                            dstOffset = IntOffset(
                                (-img.width / 2f).roundToInt(),
                                (-img.height / 2f).roundToInt()
                            ),
                            dstSize = IntSize(
                                max(1, img.width.roundToInt()),
                                max(1, img.height.roundToInt())
                            )
                        )
                    }
                }
            }

            // Layer B: Cached Completed Strokes + Live Active Stroke in an isolated layer
            // so Area Eraser (BlendMode.Clear) erases completed strokes cleanly without erasing Placed Images!
            drawContext.canvas.saveLayer(
                androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height),
                androidx.compose.ui.graphics.Paint()
            )

            if (cachedCompletedBitmap != null) {
                drawImage(image = cachedCompletedBitmap.asImageBitmap())
            }

            if (livePoints.isNotEmpty()) {
                withTransform({
                    translate(uiState.panOffset.x, uiState.panOffset.y)
                    scale(uiState.zoomScale, uiState.zoomScale, pivot = Offset.Zero)
                }) {
                    val liveTool = if (uiState.activeTool == ToolType.ERASER) {
                        ToolType.ERASER
                    } else {
                        uiState.activeTool
                    }
                    val liveStroke = StrokeItem(
                        id = "live",
                        tool = liveTool,
                        colorArgb = if (liveTool == ToolType.HIGHLIGHTER) uiState.highlighterColor else uiState.penColor,
                        size = when (liveTool) {
                            ToolType.HIGHLIGHTER -> uiState.highlighterSize
                            ToolType.ERASER -> uiState.eraserSize
                            else -> uiState.penSize
                        },
                        opacity = if (liveTool == ToolType.HIGHLIGHTER) uiState.highlighterOpacity else uiState.penOpacity,
                        points = livePoints
                    )
                    drawComposeStroke(liveStroke, isDarkCanvas = palette.isDark)
                }
            }

            drawContext.canvas.restore()

            // Layer C: Circular Eraser Cursor Preview while erasing
            val cursorW = eraserCursorWorld
            if (cursorW != null) {
                withTransform({
                    translate(uiState.panOffset.x, uiState.panOffset.y)
                    scale(uiState.zoomScale, uiState.zoomScale, pivot = Offset.Zero)
                }) {
                    val radius = uiState.eraserSize * 0.5f
                    drawCircle(
                        color = palette.textPrimary.copy(alpha = 0.12f),
                        radius = radius,
                        center = cursorW
                    )
                    drawCircle(
                        color = palette.textPrimary.copy(alpha = 0.72f),
                        radius = radius,
                        center = cursorW,
                        style = Stroke(width = 1.5f / uiState.zoomScale.coerceAtLeast(0.3f))
                    )
                }
            }
        }

        // 2. INTERACTIVE PLACED IMAGE OVERLAYS (Tap to select, drag, pinch/rotate, corner glass handles)
        uiState.images.forEach { imageItem ->
            PlacedImageInteractiveOverlay(
                item = imageItem,
                isSelected = uiState.selectedImageId == imageItem.id,
                zoomScale = uiState.zoomScale,
                panOffset = uiState.panOffset,
                enabled = !uiState.isActivelyDrawing,
                onSelect = { viewModel.selectPlacedImage(imageItem.id) },
                onStartTransform = { viewModel.beginObjectTransformSnapshot() },
                onTransform = { panDeltaW, scaleF, rotDeg ->
                    viewModel.transformPlacedImage(imageItem.id, panDeltaW, scaleF, rotDeg)
                },
                onDelete = { viewModel.deletePlacedImage(imageItem.id) }
            )
        }

        // 3. INTERACTIVE CANVAS TEXT BOXES (Editable, draggable, scalable)
        uiState.texts.forEach { textItem ->
            CanvasTextBoxOverlay(
                item = textItem,
                isSelected = uiState.selectedTextId == textItem.id,
                isEditing = uiState.editingTextId == textItem.id,
                zoomScale = uiState.zoomScale,
                panOffset = uiState.panOffset,
                onSelect = { edit -> viewModel.selectTextBox(textItem.id, edit) },
                onTextChange = { viewModel.updateTextContent(textItem.id, it) },
                onStartTransform = { viewModel.beginObjectTransformSnapshot() },
                onTransform = { panDeltaW, scaleF ->
                    viewModel.transformTextBox(textItem.id, panDeltaW, scaleF)
                },
                onDelete = { viewModel.deleteTextBox(textItem.id) }
            )
        }

        // 4. FLOATING LIQUID GLASS TOP OVERLAYS (Auto-fades smoothly while drawing)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .graphicsLayer { alpha = chromeAlpha }
        ) {
            val isWideScreen = maxWidth >= 720.dp

            if (isWideScreen) {
                // Single unified top row on tablets / landscape:
                // Left (Back + Title Pill) | Center (4 Tools Capsule) | Right (Import, Share, New)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 12.dp)
                ) {
                    TopLeftBackAndTitleRow(
                        title = uiState.title,
                        isEditingTitle = isEditingTitle,
                        onToggleEditTitle = { editing ->
                            isEditingTitle = editing
                            if (!editing) viewModel.commitTitleEdit()
                        },
                        onTitleChange = viewModel::updateBoardTitle,
                        onBack = {
                            viewModel.stopBoardSessionAndSave()
                            onNavigateBack()
                        },
                        modifier = Modifier.align(Alignment.CenterStart)
                    )

                    TopCenterToolsCapsule(
                        activeTool = uiState.activeTool,
                        onToolTapped = viewModel::onToolTapped,
                        modifier = Modifier.align(Alignment.Center)
                    )

                    TopRightActionsCapsule(
                        activePopover = uiState.activePopover,
                        onImportClick = { viewModel.togglePopover(ActivePopover.IMPORT_MENU) },
                        onShareClick = { viewModel.togglePopover(ActivePopover.SHARE_MENU) },
                        onNewSlateClick = {
                            viewModel.createAndOpenSlate { newId ->
                                onNavigateToNewSlate(newId)
                            }
                        },
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            } else {
                // Compact phone portrait layout:
                // Row 1: Top-left (Back circle + Editable Title glass pill) & Top-right (Import, Share, New capsule)
                // Row 2: Top-center 4-tool Liquid Glass capsule floating cleanly beneath
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TopLeftBackAndTitleRow(
                            title = uiState.title,
                            isEditingTitle = isEditingTitle,
                            onToggleEditTitle = { editing ->
                                isEditingTitle = editing
                                if (!editing) viewModel.commitTitleEdit()
                            },
                            onTitleChange = viewModel::updateBoardTitle,
                            onBack = {
                                viewModel.stopBoardSessionAndSave()
                                onNavigateBack()
                            },
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        TopRightActionsCapsule(
                            activePopover = uiState.activePopover,
                            onImportClick = { viewModel.togglePopover(ActivePopover.IMPORT_MENU) },
                            onShareClick = { viewModel.togglePopover(ActivePopover.SHARE_MENU) },
                            onNewSlateClick = {
                                viewModel.createAndOpenSlate { newId ->
                                    onNavigateToNewSlate(newId)
                                }
                            }
                        )
                    }

                    TopCenterToolsCapsule(
                        activeTool = uiState.activeTool,
                        onToolTapped = viewModel::onToolTapped
                    )
                }
            }

            // 5. LIQUID GLASS POPOVERS (Morphing smoothly below the top capsules)
            val topPopoverPadding = if (isWideScreen) 74.dp else 130.dp

            // Center Tool Popovers (Pen, Eraser, Highlighter, Text)
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topPopoverPadding, start = 16.dp, end = 16.dp)
            ) {
                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.PEN,
                    transformOrigin = TransformOrigin(0.25f, 0f)
                ) {
                    BrushSettingsGlassPopover(
                        isHighlighter = false,
                        colorArgb = uiState.penColor,
                        size = uiState.penSize,
                        opacity = uiState.penOpacity,
                        fingerDraws = uiState.fingerDraws,
                        onColorChange = { viewModel.updatePenSettings(color = it) },
                        onSizeChange = { viewModel.updatePenSettings(size = it) },
                        onOpacityChange = { viewModel.updatePenSettings(opacity = it) },
                        onToggleFingerDraws = viewModel::setFingerDraws
                    )
                }

                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.ERASER,
                    transformOrigin = TransformOrigin(0.42f, 0f)
                ) {
                    EraserSettingsGlassPopover(
                        eraserSize = uiState.eraserSize,
                        eraserMode = uiState.eraserMode,
                        onSizeChange = { viewModel.updateEraserSettings(size = it) },
                        onModeChange = { viewModel.updateEraserSettings(mode = it) }
                    )
                }

                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.HIGHLIGHTER,
                    transformOrigin = TransformOrigin(0.58f, 0f)
                ) {
                    BrushSettingsGlassPopover(
                        isHighlighter = true,
                        colorArgb = uiState.highlighterColor,
                        size = uiState.highlighterSize,
                        opacity = uiState.highlighterOpacity,
                        fingerDraws = uiState.fingerDraws,
                        onColorChange = { viewModel.updateHighlighterSettings(color = it) },
                        onSizeChange = { viewModel.updateHighlighterSettings(size = it) },
                        onOpacityChange = { viewModel.updateHighlighterSettings(opacity = it) },
                        onToggleFingerDraws = viewModel::setFingerDraws
                    )
                }

                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.TEXT,
                    transformOrigin = TransformOrigin(0.75f, 0f)
                ) {
                    TextSettingsGlassPopover(
                        textColorArgb = uiState.textColor,
                        fontSize = uiState.textSize,
                        onColorChange = { viewModel.updateTextSettings(color = it) },
                        onSizeChange = { viewModel.updateTextSettings(fontSize = it) }
                    )
                }
            }

            // Top-Right Popovers (Import Image & Share PNG)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 68.dp, end = 16.dp)
            ) {
                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.IMPORT_MENU,
                    transformOrigin = TransformOrigin(0.85f, 0f)
                ) {
                    ImportImageGlassPopover(
                        onPickPhoto = {
                            viewModel.dismissPopoversAndSelections()
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onPasteClipboard = {
                            viewModel.dismissPopoversAndSelections()
                            val pastedUri = extractClipboardImageUri(context)
                            if (pastedUri != null) {
                                val centerWorld = screenCenterToWorld(
                                    viewportSize,
                                    uiState.zoomScale,
                                    uiState.panOffset
                                )
                                viewModel.importImageUri(pastedUri, centerWorld)
                            } else {
                                viewModel.showToast(emptyClipMsg)
                            }
                        }
                    )
                }

                LiquidPopoverContainer(
                    visible = uiState.activePopover == ActivePopover.SHARE_MENU,
                    transformOrigin = TransformOrigin(0.90f, 0f)
                ) {
                    val solidBgArgb = if (palette.isDark) 0xFF12151C.toInt() else 0xFFF7F8FA.toInt()
                    ShareExportGlassPopover(
                        onExportShare = { solidBg ->
                            viewModel.exportBoardForShare(
                                solidBackground = solidBg,
                                solidBgColorArgb = solidBgArgb
                            ) { shareUri ->
                                launchAndroidShareSheet(context, shareUri, uiState.title)
                            }
                        }
                    )
                }
            }

            // 6. RIGHT EDGE VERTICALLY CENTERED: 3-Slot Favourites Capsule + Small Glass Undo/Redo Buttons
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FavouritesVerticalGlassCapsule(
                    favourites = uiState.favourites,
                    activeIndex = uiState.activeFavouriteIndex,
                    onSelectSlot = viewModel::selectFavouriteSlot,
                    onSaveSlot = { slotIdx ->
                        viewModel.saveCurrentToFavouriteSlot(slotIdx, favSavedMsg)
                    }
                )

                // Small glass Undo / Redo buttons appearing near the favourites capsule
                AnimatedVisibility(
                    visible = uiState.canUndo || uiState.canRedo,
                    enter = fadeIn() + scaleIn(initialScale = 0.85f),
                    exit = fadeOut() + scaleOut(targetScale = 0.85f)
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        GlassCircleButton(
                            icon = SlateIconType.UNDO,
                            contentDescription = stringResource(R.string.action_undo),
                            onClick = viewModel::undo,
                            enabled = uiState.canUndo,
                            size = 44.dp,
                            iconSize = 18.dp,
                            testTagName = "undo_button"
                        )
                        GlassCircleButton(
                            icon = SlateIconType.REDO,
                            contentDescription = stringResource(R.string.action_redo),
                            onClick = viewModel::redo,
                            enabled = uiState.canRedo,
                            size = 44.dp,
                            iconSize = 18.dp,
                            testTagName = "redo_button"
                        )
                    }
                }
            }

            // 7. SUBTLE "SAVED" & STATUS GLASS INDICATOR (Bottom-center above gesture bar)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 16.dp)
            ) {
                AnimatedVisibility(
                    visible = uiState.showSavedBadge || uiState.toastMessage != null,
                    enter = fadeIn() + scaleIn(initialScale = 0.90f),
                    exit = fadeOut() + scaleOut(targetScale = 0.90f)
                ) {
                    val label = uiState.toastMessage ?: stringResource(R.string.saved_indicator)
                    GlassCapsule(
                        cornerRadius = 999.dp,
                        elevation = 8.dp,
                        modifier = Modifier.testTag("saved_glass_indicator")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SlateVectorIcon(
                                icon = SlateIconType.CHECK,
                                contentDescription = null,
                                size = 14.dp,
                                tint = Color.White.copy(alpha = 0.92f)
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White.copy(alpha = 0.92f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopLeftBackAndTitleRow(
    title: String,
    isEditingTitle: Boolean,
    onToggleEditTitle: (Boolean) -> Unit,
    onTitleChange: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(isEditingTitle) {
        if (isEditingTitle) {
            focusRequester.requestFocus()
        }
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        GlassCircleButton(
            icon = SlateIconType.BACK,
            contentDescription = stringResource(R.string.action_back),
            onClick = onBack,
            size = 48.dp,
            testTagName = "board_back_button"
        )

        // Editable Title Liquid Glass Pill
        GlassCapsule(
            cornerRadius = 999.dp,
            elevation = 12.dp,
            modifier = Modifier
                .widthIn(min = 96.dp, max = 190.dp)
                .defaultMinSize(minHeight = 48.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (!isEditingTitle) onToggleEditTitle(true) }
                )
                .testTag("board_title_pill")
        ) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (isEditingTitle) {
                    BasicTextField(
                        value = title,
                        onValueChange = onTitleChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = Color.White,
                            fontWeight = FontWeight.Medium
                        ),
                        cursorBrush = SolidColor(Color.White),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = { onToggleEditTitle(false) }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .testTag("board_title_input")
                    )
                } else {
                    Text(
                        text = title.ifBlank { stringResource(R.string.untitled_slate) },
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = FontWeight.Medium
                        ),
                        color = Color.White.copy(alpha = 0.94f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun TopCenterToolsCapsule(
    activeTool: ToolType,
    onToolTapped: (ToolType) -> Unit,
    modifier: Modifier = Modifier
) {
    // Strict order per prompt: Pen, Eraser, Highlighter, Text
    val tools = listOf(
        ToolType.PEN,
        ToolType.ERASER,
        ToolType.HIGHLIGHTER,
        ToolType.TEXT
    )
    val selectedIdx = tools.indexOf(activeTool).coerceAtLeast(0)

    SlidingToolGlassCapsule(
        selectedIndex = selectedIdx,
        icons = listOf(
            SlateIconType.PEN to stringResource(R.string.tool_pen),
            SlateIconType.ERASER to stringResource(R.string.tool_eraser),
            SlateIconType.HIGHLIGHTER to stringResource(R.string.tool_highlighter),
            SlateIconType.TEXT to stringResource(R.string.tool_text)
        ),
        testTags = listOf(
            "tool_pen_button",
            "tool_eraser_button",
            "tool_highlighter_button",
            "tool_text_button"
        ),
        onToolTapped = { idx -> onToolTapped(tools[idx]) },
        modifier = modifier.testTag("top_center_tools_capsule")
    )
}

@Composable
private fun TopRightActionsCapsule(
    activePopover: ActivePopover,
    onImportClick: () -> Unit,
    onShareClick: () -> Unit,
    onNewSlateClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Strict order per prompt: Import Image, Share, New (new slate)
    GlassCapsule(
        cornerRadius = 999.dp,
        elevation = 14.dp,
        modifier = modifier.testTag("top_right_actions_capsule")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassCapsuleIconButton(
                icon = SlateIconType.IMAGE,
                contentDescription = stringResource(R.string.action_import_image),
                onClick = onImportClick,
                isActive = activePopover == ActivePopover.IMPORT_MENU,
                testTagName = "action_import_image_button"
            )
            GlassCapsuleIconButton(
                icon = SlateIconType.SHARE,
                contentDescription = stringResource(R.string.action_share),
                onClick = onShareClick,
                isActive = activePopover == ActivePopover.SHARE_MENU,
                testTagName = "action_share_button"
            )
            GlassCapsuleIconButton(
                icon = SlateIconType.PLUS,
                contentDescription = stringResource(R.string.action_new_board),
                onClick = onNewSlateClick,
                testTagName = "action_new_slate_button"
            )
        }
    }
}

/**
 * Interactive overlay for Placed Images:
 * - Tapping selects the image
 * - Selected images display a luminous Liquid Glass bounding frame with circular corner handles
 * - Dragging moves, two-finger pinch/rotate scales & rotates, corner handles scale & rotate!
 */
@Composable
private fun PlacedImageInteractiveOverlay(
    item: PlacedImageItem,
    isSelected: Boolean,
    zoomScale: Float,
    panOffset: Offset,
    enabled: Boolean,
    onSelect: () -> Unit,
    onStartTransform: () -> Unit,
    onTransform: (panWorld: Offset, scaleFactor: Float, rotationDeg: Float) -> Unit,
    onDelete: () -> Unit
) {
    val density = LocalDensity.current
    val screenLeft = item.x * zoomScale + panOffset.x
    val screenTop = item.y * zoomScale + panOffset.y
    val screenW = item.width * zoomScale
    val screenH = item.height * zoomScale

    if (screenW < 6f || screenH < 6f) return

    val widthDp = with(density) { screenW.toDp() }
    val heightDp = with(density) { screenH.toDp() }

    val currentZoom by rememberUpdatedState(zoomScale)
    val currentScale by rememberUpdatedState(item.scale)

    Box(
        modifier = Modifier
            .offset { IntOffset(screenLeft.roundToInt(), screenTop.roundToInt()) }
            .size(widthDp, heightDp)
            .graphicsLayer {
                scaleX = item.scale
                scaleY = item.scale
                rotationZ = item.rotation
            }
            .then(
                if (enabled) {
                    Modifier
                        .pointerInput(item.id, isSelected) {
                            detectTapGestures(onTap = { onSelect() })
                        }
                        .then(
                            if (isSelected) {
                                Modifier.pointerInput(item.id) {
                                    var started = false
                                    detectTransformGestures { _, pan, zoom, rotation ->
                                        if (!started) {
                                            onStartTransform()
                                            started = true
                                        }
                                        val worldDelta = Offset(
                                            pan.x / currentZoom.coerceAtLeast(0.1f),
                                            pan.y / currentZoom.coerceAtLeast(0.1f)
                                        )
                                        onTransform(worldDelta, zoom, rotation)
                                    }
                                }
                            } else {
                                Modifier
                            }
                        )
                } else {
                    Modifier
                }
            )
    ) {
        if (isSelected) {
            // Liquid Glass Selection Bounding Box (pill-softened frame) + 4 Corner Glass Circle Handles
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        width = 1.6.dp,
                        brush = Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = 0.95f),
                                Color(0xFF60A5FA).copy(alpha = 0.80f)
                            )
                        ),
                        shape = RoundedCornerShape(16.dp)
                    )
            )

            // 4 Corner Glass Handles (drag corner handle to scale/rotate smoothly with 1 finger too!)
            val alignments = listOf(
                Alignment.TopStart,
                Alignment.TopEnd,
                Alignment.BottomStart,
                Alignment.BottomEnd
            )
            alignments.forEachIndexed { idx, align ->
                if (idx == 1) {
                    // Top-End Delete Glass Circle Handle
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 12.dp, y = (-12).dp)
                            .size(32.dp)
                            .liquidGlass(shape = CircleShape, cornerRadius = 16.dp, elevation = 6.dp)
                            .clickable(onClick = onDelete),
                        contentAlignment = Alignment.Center
                    ) {
                        SlateVectorIcon(
                            icon = SlateIconType.CLOSE,
                            contentDescription = stringResource(R.string.delete_item),
                            size = 15.dp,
                            tint = Color(0xFFFF8A96)
                        )
                    }
                } else {
                    // Scale / Rotate Glass Corner Handle
                    Box(
                        modifier = Modifier
                            .align(align)
                            .offset(
                                x = if (align == Alignment.TopStart || align == Alignment.BottomStart) (-10).dp else 10.dp,
                                y = if (align == Alignment.TopStart) (-10).dp else 10.dp
                            )
                            .size(24.dp)
                            .liquidGlass(shape = CircleShape, cornerRadius = 12.dp, elevation = 6.dp)
                            .pointerInput(item.id, idx) {
                                var started = false
                                detectDragGestures(
                                    onDragStart = {
                                        if (!started) {
                                            onStartTransform()
                                            started = true
                                        }
                                    },
                                    onDragEnd = { started = false },
                                    onDragCancel = { started = false },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        val signX = if (align == Alignment.BottomEnd) 1f else -1f
                                        val signY = if (align == Alignment.TopStart) -1f else 1f
                                        val diag = (dragAmount.x * signX + dragAmount.y * signY) * 0.5f
                                        val baseSpan = max(60f, hypot(screenW, screenH) * 0.5f)
                                        val scaleFactor = (1f + diag / baseSpan).coerceIn(0.85f, 1.18f)
                                        // Slight intuitive rotation from perpendicular component
                                        val rotDelta = ((dragAmount.y * signX - dragAmount.x * signY) / baseSpan) * 14f
                                        onTransform(Offset.Zero, scaleFactor / currentScale.let { 1f }, rotDelta)
                                    }
                                )
                            }
                    )
                }
            }
        }
    }
}

/**
 * Editable, draggable, and scalable Text Box placed directly on the infinite canvas.
 */
@Composable
private fun CanvasTextBoxOverlay(
    item: TextBoxItem,
    isSelected: Boolean,
    isEditing: Boolean,
    zoomScale: Float,
    panOffset: Offset,
    onSelect: (Boolean) -> Unit,
    onTextChange: (String) -> Unit,
    onStartTransform: () -> Unit,
    onTransform: (panWorld: Offset, scaleChange: Float) -> Unit,
    onDelete: () -> Unit
) {
    val screenX = item.x * zoomScale + panOffset.x
    val screenY = item.y * zoomScale + panOffset.y
    val focusRequester = remember { FocusRequester() }
    val currentZoom by rememberUpdatedState(zoomScale)

    LaunchedEffect(isEditing) {
        if (isEditing) {
            focusRequester.requestFocus()
        }
    }

    val effectiveSp = (item.fontSize * item.scale * zoomScale).coerceIn(10f, 140f).sp
    val textColor = Color(item.colorArgb.toInt())

    Box(
        modifier = Modifier
            .offset { IntOffset(screenX.roundToInt(), screenY.roundToInt()) }
            .pointerInput(item.id) {
                detectTapGestures(
                    onTap = { onSelect(true) }
                )
            }
            .pointerInput(item.id, isEditing) {
                if (!isEditing) {
                    var started = false
                    detectTransformGestures { _, pan, zoom, _ ->
                        if (!started) {
                            onStartTransform()
                            started = true
                        }
                        val deltaW = Offset(
                            pan.x / currentZoom.coerceAtLeast(0.1f),
                            pan.y / currentZoom.coerceAtLeast(0.1f)
                        )
                        onTransform(deltaW, zoom)
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .then(
                    if (isSelected || isEditing) {
                        Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White.copy(alpha = 0.14f))
                            .border(
                                width = 1.2.dp,
                                color = Color(0xFF60A5FA).copy(alpha = 0.80f),
                                shape = RoundedCornerShape(18.dp)
                            )
                            .pointerInput(item.id) {
                                var started = false
                                detectDragGestures(
                                    onDragStart = {
                                        if (!started) {
                                            onStartTransform()
                                            started = true
                                        }
                                    },
                                    onDragEnd = { started = false },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        val deltaW = Offset(
                                            dragAmount.x / currentZoom.coerceAtLeast(0.1f),
                                            dragAmount.y / currentZoom.coerceAtLeast(0.1f)
                                        )
                                        onTransform(deltaW, 1f)
                                    }
                                )
                            }
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            if (isEditing) {
                BasicTextField(
                    value = item.text,
                    onValueChange = onTextChange,
                    textStyle = TextStyle(
                        fontFamily = OutfitFontFamily,
                        fontSize = effectiveSp,
                        color = textColor,
                        lineHeight = effectiveSp * 1.3f
                    ),
                    cursorBrush = SolidColor(textColor),
                    modifier = Modifier
                        .widthIn(min = 96.dp, max = 320.dp)
                        .focusRequester(focusRequester)
                        .testTag("canvas_textbox_input_${item.id}"),
                    decorationBox = { inner ->
                        if (item.text.isEmpty()) {
                            Text(
                                text = stringResource(R.string.text_placeholder),
                                style = TextStyle(
                                    fontFamily = OutfitFontFamily,
                                    fontSize = effectiveSp,
                                    color = textColor.copy(alpha = 0.42f)
                                )
                            )
                        }
                        inner()
                    }
                )
            } else {
                Text(
                    text = item.text,
                    style = TextStyle(
                        fontFamily = OutfitFontFamily,
                        fontSize = effectiveSp,
                        color = textColor,
                        lineHeight = effectiveSp * 1.3f
                    )
                )
            }
        }

        if (isSelected || isEditing) {
            // Delete pill corner button + Scale drag handle
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 12.dp, y = (-12).dp)
                    .size(26.dp)
                    .liquidGlass(shape = CircleShape, cornerRadius = 13.dp, elevation = 4.dp)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center
            ) {
                SlateVectorIcon(
                    icon = SlateIconType.CLOSE,
                    contentDescription = stringResource(R.string.delete_item),
                    size = 13.dp,
                    tint = Color(0xFFFF8A96)
                )
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 10.dp, y = 10.dp)
                    .size(22.dp)
                    .liquidGlass(shape = CircleShape, cornerRadius = 11.dp, elevation = 4.dp)
                    .pointerInput(item.id) {
                        var started = false
                        detectDragGestures(
                            onDragStart = {
                                if (!started) {
                                    onStartTransform()
                                    started = true
                                }
                            },
                            onDragEnd = { started = false },
                            onDrag = { change, drag ->
                                change.consume()
                                val factor = (1f + (drag.x + drag.y) * 0.006f).coerceIn(0.88f, 1.15f)
                                onTransform(Offset.Zero, factor)
                            }
                        )
                    }
            )
        }
    }
}

private fun screenToWorld(screenPos: Offset, scale: Float, panOffset: Offset): Offset {
    val s = scale.coerceAtLeast(0.05f)
    return Offset(
        x = (screenPos.x - panOffset.x) / s,
        y = (screenPos.y - panOffset.y) / s
    )
}

private fun screenCenterToWorld(viewportSize: IntSize, scale: Float, panOffset: Offset): Offset {
    val centerScreen = if (viewportSize.width > 0 && viewportSize.height > 0) {
        Offset(viewportSize.width / 2f, viewportSize.height / 2f)
    } else {
        Offset(540f, 960f)
    }
    return screenToWorld(centerScreen, scale, panOffset)
}

private fun appendFilteredPoint(
    buffer: MutableList<StrokePoint>,
    worldPos: Offset,
    pressure: Float
) {
    val cleanPressure = pressure.coerceIn(0.05f, 1.5f)
    val last = buffer.lastOrNull()
    if (last == null || hypot(worldPos.x - last.x, worldPos.y - last.y) >= 1.2f) {
        buffer.add(StrokePoint(worldPos.x, worldPos.y, cleanPressure))
    }
}

private fun extractClipboardImageUri(context: Context): Uri? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return null
    val clip: ClipData = clipboard.primaryClip ?: return null
    for (i in 0 until clip.itemCount) {
        val uri = clip.getItemAt(i).uri
        if (uri != null) {
            val mime = context.contentResolver.getType(uri)
            if (mime == null || mime.startsWith("image/")) {
                return uri
            }
        }
    }
    return null
}

private fun launchAndroidShareSheet(context: Context, uri: Uri, title: String) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, title)
        clipData = ClipData.newRawUri(title, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(shareIntent, title).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(chooser)
}
