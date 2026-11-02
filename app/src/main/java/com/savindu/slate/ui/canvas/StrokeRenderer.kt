package com.savindu.slate.ui.canvas

import android.graphics.Bitmap
import android.graphics.BlendMode as AndroidBlendMode
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.os.Build
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.ShapeItem
import com.savindu.slate.model.ShapeKind
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.ToolType
import com.savindu.slate.ui.board.PageTemplateRenderer
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object StrokeRenderer {

    /**
     * Builds a smooth quadratic Bezier Compose Path from raw/pressure points.
     */
    fun buildComposePath(points: List<StrokePoint>): Path {
        val path = Path()
        if (points.isEmpty()) return path
        if (points.size == 1) {
            val p = points[0]
            path.moveTo(p.x, p.y)
            path.lineTo(p.x + 0.1f, p.y + 0.1f)
            return path
        }
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size - 1) {
            val curr = points[i]
            val next = points[i + 1]
            val midX = (curr.x + next.x) * 0.5f
            val midY = (curr.y + next.y) * 0.5f
            path.quadraticTo(curr.x, curr.y, midX, midY)
        }
        val last = points.last()
        path.lineTo(last.x, last.y)
        return path
    }

    /**
     * Builds an Android native Path with quadratic Bezier smoothing for bitmap caching & PNG export.
     */
    fun buildAndroidPath(points: List<StrokePoint>): AndroidPath {
        val path = AndroidPath()
        if (points.isEmpty()) return path
        if (points.size == 1) {
            val p = points[0]
            path.moveTo(p.x, p.y)
            path.lineTo(p.x + 0.1f, p.y + 0.1f)
            return path
        }
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size - 1) {
            val curr = points[i]
            val next = points[i + 1]
            val midX = (curr.x + next.x) * 0.5f
            val midY = (curr.y + next.y) * 0.5f
            path.quadTo(curr.x, curr.y, midX, midY)
        }
        val last = points.last()
        path.lineTo(last.x, last.y)
        return path
    }

    /**
     * Draws a single StrokeItem on a Compose DrawScope (used for active live stroke or fallback).
     * Supports stylus pressure modulation when points have varied pressure.
     */
    fun DrawScope.drawComposeStroke(stroke: StrokeItem, isDarkCanvas: Boolean) {
        if (stroke.points.isEmpty()) return

        when (stroke.tool) {
            ToolType.ERASER -> {
                val path = buildComposePath(stroke.points)
                drawPath(
                    path = path,
                    color = Color.Transparent,
                    style = Stroke(
                        width = stroke.size,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    ),
                    blendMode = BlendMode.Clear
                )
            }
            ToolType.HIGHLIGHTER -> {
                // Chisel / flat tip with multiply-style blending (or screen/plus on dark canvas if dark color,
                // using Multiply on light canvas and Screen/SrcOver hybrid so highlighter always glows naturally)
                val baseColor = Color(stroke.colorArgb.toInt()).copy(alpha = stroke.opacity.coerceIn(0.05f, 1f))
                val path = buildComposePath(stroke.points)
                drawPath(
                    path = path,
                    color = baseColor,
                    style = Stroke(
                        width = stroke.size,
                        cap = StrokeCap.Butt, // Flat / chisel tip
                        join = StrokeJoin.Bevel,
                        miter = 2f
                    ),
                    blendMode = if (isDarkCanvas) BlendMode.Plus else BlendMode.Multiply
                )
            }
            else -> {
                val baseColor = Color(stroke.colorArgb.toInt()).copy(alpha = stroke.opacity.coerceIn(0.05f, 1f))
                val hasPressureVariance = stroke.points.size > 3 &&
                    (stroke.points.maxOf { it.pressure } - stroke.points.minOf { it.pressure }) > 0.08f

                if (!hasPressureVariance) {
                    val path = buildComposePath(stroke.points)
                    drawPath(
                        path = path,
                        color = baseColor,
                        style = Stroke(
                            width = stroke.size,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                } else {
                    // Render smooth pressure-sensitive segments
                    var prevMid = Offset(stroke.points[0].x, stroke.points[0].y)
                    for (i in 1 until stroke.points.size) {
                        val curr = stroke.points[i - 1]
                        val next = stroke.points[i]
                        val mid = if (i < stroke.points.size - 1) {
                            Offset((curr.x + next.x) * 0.5f, (curr.y + next.y) * 0.5f)
                        } else {
                            Offset(next.x, next.y)
                        }
                        val segPath = Path().apply {
                            moveTo(prevMid.x, prevMid.y)
                            quadraticTo(curr.x, curr.y, mid.x, mid.y)
                        }
                        val pFactor = (0.45f + curr.pressure.coerceIn(0.1f, 1.5f) * 0.85f)
                        drawPath(
                            path = segPath,
                            color = baseColor,
                            style = Stroke(
                                width = max(1f, stroke.size * pFactor),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                        prevMid = mid
                    }
                }
            }
        }
    }

    /**
     * Draws a StrokeItem onto an Android native Canvas (used for offscreen bitmap layer cache,
     * thumbnails, and crisp PNG exports).
     */
    fun drawAndroidStroke(
        canvas: AndroidCanvas,
        stroke: StrokeItem,
        isDarkCanvas: Boolean,
        paint: AndroidPaint
    ) {
        if (stroke.points.isEmpty()) return
        paint.reset()
        paint.isAntiAlias = true
        paint.style = AndroidPaint.Style.STROKE

        when (stroke.tool) {
            ToolType.ERASER -> {
                paint.color = android.graphics.Color.TRANSPARENT
                paint.strokeWidth = stroke.size
                paint.strokeCap = AndroidPaint.Cap.ROUND
                paint.strokeJoin = AndroidPaint.Join.ROUND
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                canvas.drawPath(buildAndroidPath(stroke.points), paint)
                paint.xfermode = null
            }
            ToolType.HIGHLIGHTER -> {
                val raw = stroke.colorArgb.toInt()
                val alpha = (stroke.opacity.coerceIn(0.05f, 1f) * 255f).roundToInt().coerceIn(1, 255)
                paint.color = (raw and 0x00FFFFFF) or (alpha shl 24)
                paint.strokeWidth = stroke.size
                paint.strokeCap = AndroidPaint.Cap.SQUARE // Flat chisel tip
                paint.strokeJoin = AndroidPaint.Join.BEVEL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    paint.blendMode = if (isDarkCanvas) AndroidBlendMode.PLUS else AndroidBlendMode.MULTIPLY
                } else {
                    paint.xfermode = PorterDuffXfermode(
                        if (isDarkCanvas) PorterDuff.Mode.ADD else PorterDuff.Mode.MULTIPLY
                    )
                }
                canvas.drawPath(buildAndroidPath(stroke.points), paint)
                paint.xfermode = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    paint.blendMode = null
                }
            }
            else -> {
                val raw = stroke.colorArgb.toInt()
                val alpha = (stroke.opacity.coerceIn(0.05f, 1f) * 255f).roundToInt().coerceIn(1, 255)
                paint.color = (raw and 0x00FFFFFF) or (alpha shl 24)
                paint.strokeCap = AndroidPaint.Cap.ROUND
                paint.strokeJoin = AndroidPaint.Join.ROUND

                val hasPressureVariance = stroke.points.size > 3 &&
                    (stroke.points.maxOf { it.pressure } - stroke.points.minOf { it.pressure }) > 0.08f

                if (!hasPressureVariance) {
                    paint.strokeWidth = stroke.size
                    canvas.drawPath(buildAndroidPath(stroke.points), paint)
                } else {
                    var prevMidX = stroke.points[0].x
                    var prevMidY = stroke.points[0].y
                    val seg = AndroidPath()
                    for (i in 1 until stroke.points.size) {
                        val curr = stroke.points[i - 1]
                        val next = stroke.points[i]
                        val midX = if (i < stroke.points.size - 1) (curr.x + next.x) * 0.5f else next.x
                        val midY = if (i < stroke.points.size - 1) (curr.y + next.y) * 0.5f else next.y
                        seg.reset()
                        seg.moveTo(prevMidX, prevMidY)
                        seg.quadTo(curr.x, curr.y, midX, midY)
                        val pFactor = (0.45f + curr.pressure.coerceIn(0.1f, 1.5f) * 0.85f)
                        paint.strokeWidth = max(1f, stroke.size * pFactor)
                        canvas.drawPath(seg, paint)
                        prevMidX = midX
                        prevMidY = midY
                    }
                }
            }
        }
    }

    /**
     * Draws a geometric [ShapeItem] (fill + crisp stroke) on a Compose [DrawScope].
     */
    fun DrawScope.drawComposeShape(shape: ShapeItem, offsetShift: Offset = Offset.Zero) {
        val left = shape.x + offsetShift.x
        val top = shape.y + offsetShift.y
        val w = max(8f, shape.width)
        val h = max(8f, shape.height)
        val baseColor = Color(shape.strokeColorArgb.toInt())
        val fillAlpha = shape.fillAlpha.coerceIn(0f, 0.90f)
        val strokeStyle = Stroke(
            width = max(1.2f, shape.strokeWidth),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        when (shape.kind) {
            ShapeKind.RECTANGLE -> {
                val cr = CornerRadius(4f, 4f)
                if (fillAlpha > 0.005f) {
                    drawRoundRect(
                        color = baseColor.copy(alpha = fillAlpha),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = cr
                    )
                }
                drawRoundRect(
                    color = baseColor,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    cornerRadius = cr,
                    style = strokeStyle
                )
            }
            ShapeKind.ROUNDED_RECT -> {
                val r = min(w, h) * 0.22f
                val cr = CornerRadius(r, r)
                if (fillAlpha > 0.005f) {
                    drawRoundRect(
                        color = baseColor.copy(alpha = fillAlpha),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = cr
                    )
                }
                drawRoundRect(
                    color = baseColor,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    cornerRadius = cr,
                    style = strokeStyle
                )
            }
            ShapeKind.CIRCLE -> {
                if (fillAlpha > 0.005f) {
                    drawOval(
                        color = baseColor.copy(alpha = fillAlpha),
                        topLeft = Offset(left, top),
                        size = Size(w, h)
                    )
                }
                drawOval(
                    color = baseColor,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    style = strokeStyle
                )
            }
            ShapeKind.DIAMOND -> {
                val path = Path().apply {
                    moveTo(left + w * 0.5f, top)
                    lineTo(left + w, top + h * 0.5f)
                    lineTo(left + w * 0.5f, top + h)
                    lineTo(left, top + h * 0.5f)
                    close()
                }
                if (fillAlpha > 0.005f) {
                    drawPath(path = path, color = baseColor.copy(alpha = fillAlpha))
                }
                drawPath(path = path, color = baseColor, style = strokeStyle)
            }
            ShapeKind.TRIANGLE -> {
                val path = Path().apply {
                    moveTo(left + w * 0.5f, top)
                    lineTo(left + w, top + h)
                    lineTo(left, top + h)
                    close()
                }
                if (fillAlpha > 0.005f) {
                    drawPath(path = path, color = baseColor.copy(alpha = fillAlpha))
                }
                drawPath(path = path, color = baseColor, style = strokeStyle)
            }
        }
    }

    /**
     * Draws a geometric [ShapeItem] + its centered wrapped text onto an Android native Canvas
     * for thumbnails and PNG exports.
     */
    internal fun drawAndroidShapeWithText(
        canvas: AndroidCanvas,
        shape: ShapeItem,
        shapePaint: AndroidPaint,
        textPaint: AndroidPaint
    ) {
        val left = shape.x
        val top = shape.y
        val w = max(8f, shape.width)
        val h = max(8f, shape.height)
        val rectF = android.graphics.RectF(left, top, left + w, top + h)
        val rawRgb = shape.strokeColorArgb.toInt() and 0x00FFFFFF
        val fillAlphaInt = (shape.fillAlpha.coerceIn(0f, 0.90f) * 255f).roundToInt().coerceIn(0, 230)
        val fillColor = rawRgb or (fillAlphaInt shl 24)
        val strokeColor = rawRgb or (0xFF shl 24)

        val path: AndroidPath? = when (shape.kind) {
            ShapeKind.DIAMOND -> AndroidPath().apply {
                moveTo(left + w * 0.5f, top)
                lineTo(left + w, top + h * 0.5f)
                lineTo(left + w * 0.5f, top + h)
                lineTo(left, top + h * 0.5f)
                close()
            }
            ShapeKind.TRIANGLE -> AndroidPath().apply {
                moveTo(left + w * 0.5f, top)
                lineTo(left + w, top + h)
                lineTo(left, top + h)
                close()
            }
            else -> null
        }

        if (fillAlphaInt > 2) {
            shapePaint.reset()
            shapePaint.isAntiAlias = true
            shapePaint.style = AndroidPaint.Style.FILL
            shapePaint.color = fillColor
            when (shape.kind) {
                ShapeKind.RECTANGLE -> canvas.drawRoundRect(rectF, 4f, 4f, shapePaint)
                ShapeKind.ROUNDED_RECT -> {
                    val r = min(w, h) * 0.22f
                    canvas.drawRoundRect(rectF, r, r, shapePaint)
                }
                ShapeKind.CIRCLE -> canvas.drawOval(rectF, shapePaint)
                ShapeKind.DIAMOND, ShapeKind.TRIANGLE -> if (path != null) canvas.drawPath(path, shapePaint)
            }
        }

        shapePaint.reset()
        shapePaint.isAntiAlias = true
        shapePaint.style = AndroidPaint.Style.STROKE
        shapePaint.strokeWidth = max(1.2f, shape.strokeWidth)
        shapePaint.strokeCap = AndroidPaint.Cap.ROUND
        shapePaint.strokeJoin = AndroidPaint.Join.ROUND
        shapePaint.color = strokeColor
        when (shape.kind) {
            ShapeKind.RECTANGLE -> canvas.drawRoundRect(rectF, 4f, 4f, shapePaint)
            ShapeKind.ROUNDED_RECT -> {
                val r = min(w, h) * 0.22f
                canvas.drawRoundRect(rectF, r, r, shapePaint)
            }
            ShapeKind.CIRCLE -> canvas.drawOval(rectF, shapePaint)
            ShapeKind.DIAMOND, ShapeKind.TRIANGLE -> if (path != null) canvas.drawPath(path, shapePaint)
        }

        if (shape.text.isNotBlank()) {
            textPaint.color = shape.textColorArgb.toInt()
            textPaint.textSize = shape.fontSize.coerceIn(10f, 64f)
            textPaint.textAlign = AndroidPaint.Align.CENTER
            val maxTextW = max(32f, w * 0.78f)
            val wrappedLines = wrapAndroidTextLines(shape.text, textPaint, maxTextW)
            val lineHeight = textPaint.textSize * 1.30f
            val totalBlockH = wrappedLines.size * lineHeight
            val centerYOffset = if (shape.kind == ShapeKind.TRIANGLE) h * 0.62f else h * 0.50f
            var baselineY = top + centerYOffset - totalBlockH * 0.5f + textPaint.textSize * 0.85f
            val centerX = left + w * 0.5f
            for (line in wrappedLines) {
                canvas.drawText(line, centerX, baselineY, textPaint)
                baselineY += lineHeight
            }
            textPaint.textAlign = AndroidPaint.Align.LEFT
        }
    }

    private fun wrapAndroidTextLines(
        text: String,
        paint: AndroidPaint,
        maxWidth: Float
    ): List<String> {
        val out = ArrayList<String>()
        for (paragraph in text.split('\n')) {
            if (paragraph.isEmpty()) {
                out.add("")
                continue
            }
            val words = paragraph.split(' ')
            val current = StringBuilder()
            for (word in words) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (paint.measureText(candidate) <= maxWidth || current.isEmpty()) {
                    current.clear()
                    current.append(candidate)
                } else {
                    out.add(current.toString())
                    current.clear()
                    current.append(word)
                }
            }
            if (current.isNotEmpty()) {
                out.add(current.toString())
            }
        }
        return out
    }

    /**
     * Checks if a line eraser circle at (cx, cy) with radius hits a stroke.
     */
    fun hitTestStroke(stroke: StrokeItem, cx: Float, cy: Float, eraserRadius: Float): Boolean {
        if (stroke.tool == ToolType.ERASER || stroke.points.isEmpty()) return false
        val threshold = eraserRadius + stroke.size * 0.5f
        if (!stroke.bounds().inflate(eraserRadius).contains(Offset(cx, cy))) return false

        if (stroke.points.size == 1) {
            return hypot(stroke.points[0].x - cx, stroke.points[0].y - cy) <= threshold
        }
        for (i in 0 until stroke.points.size - 1) {
            val a = stroke.points[i]
            val b = stroke.points[i + 1]
            if (distancePointToSegment(cx, cy, a.x, a.y, b.x, b.y) <= threshold) {
                return true
            }
        }
        return false
    }

    private fun distancePointToSegment(
        px: Float, py: Float,
        x1: Float, y1: Float,
        x2: Float, y2: Float
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        if (dx == 0f && dy == 0f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / (dx * dx + dy * dy)).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot(px - projX, py - projY)
    }

    /**
     * Renders an entire SlateDocument (images, strokes with offscreen alpha/clear layer, and texts)
     * into a cropped Bitmap for thumbnail generation or PNG Share export.
     */
    fun renderDocumentToBitmap(
        document: SlateDocument,
        imageLookup: (String) -> Bitmap?,
        maxDimensionPx: Int,
        paddingWorld: Float,
        solidBackgroundColorArgb: Int?, // null = transparent PNG
        isDarkCanvas: Boolean,
        customTypeface: Typeface? = null
    ): Bitmap {
        val rawBounds = document.contentBounds() ?: Rect(0f, 0f, 800f, 600f)
        val padded = Rect(
            rawBounds.left - paddingWorld,
            rawBounds.top - paddingWorld,
            rawBounds.right + paddingWorld,
            rawBounds.bottom + paddingWorld
        )
        val worldW = max(120f, padded.width)
        val worldH = max(120f, padded.height)

        val scale = min(
            maxDimensionPx.toFloat() / max(worldW, worldH),
            2.5f
        ).coerceAtLeast(0.15f)

        val outW = max(64, (worldW * scale).roundToInt())
        val outH = max(64, (worldH * scale).roundToInt())

        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bitmap)

        if (solidBackgroundColorArgb != null) {
            canvas.drawColor(solidBackgroundColorArgb)
        }

        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(-padded.left, -padded.top)

        // 0. Page Template (rendered on solid-background PNG exports & thumbnails; omitted on transparent PNGs)
        if (solidBackgroundColorArgb != null) {
            PageTemplateRenderer.drawAndroidPageTemplate(
                canvas = canvas,
                template = document.pageTemplate,
                worldBounds = padded,
                isDarkCanvas = isDarkCanvas
            )
        }

        val imgPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG or AndroidPaint.FILTER_BITMAP_FLAG)

        // 1. Placed Images
        for (img in document.images) {
            val bmp = imageLookup(img.fileName) ?: continue
            canvas.save()
            val cx = img.x + img.width / 2f
            val cy = img.y + img.height / 2f
            canvas.translate(cx, cy)
            canvas.rotate(img.rotation)
            canvas.scale(img.scale, img.scale)
            val dst = android.graphics.RectF(
                -img.width / 2f,
                -img.height / 2f,
                img.width / 2f,
                img.height / 2f
            )
            canvas.drawBitmap(bmp, null, dst, imgPaint)
            canvas.restore()
        }

        // 1b. Geometric Shapes + Embedded Shape Text Fields
        val shapePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
        val textPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            if (customTypeface != null) typeface = customTypeface
        }
        for (shape in document.shapes) {
            drawAndroidShapeWithText(canvas, shape, shapePaint, textPaint)
        }

        // 2. Strokes on an isolated saveLayer so Area Eraser (CLEAR) only erases strokes, not background or images!
        val layerCount = canvas.saveLayer(
            padded.left - 100f,
            padded.top - 100f,
            padded.right + 100f,
            padded.bottom + 100f,
            null
        )
        val strokePaint = AndroidPaint()
        for (stroke in document.strokes) {
            drawAndroidStroke(canvas, stroke, isDarkCanvas, strokePaint)
        }
        canvas.restoreToCount(layerCount)

        // 3. Text boxes
        textPaint.textAlign = AndroidPaint.Align.LEFT
        for (txt in document.texts) {
            if (txt.text.isBlank()) continue
            textPaint.color = txt.colorArgb.toInt()
            textPaint.textSize = txt.fontSize * txt.scale
            val lineHeight = textPaint.textSize * 1.32f
            val lines = txt.text.split('\n')
            var currY = txt.y + textPaint.textSize + 4f
            for (line in lines) {
                canvas.drawText(line, txt.x + 8f, currY, textPaint)
                currY += lineHeight
            }
        }

        canvas.restore()
        return bitmap
    }
}

/**
 * Viewport-aware bitmap cache for completed strokes on large boards.
 * Keeps zooming sharp and panning at 60-120fps even with hundreds of strokes.
 */
class StrokeBitmapCache {
    var bitmap: Bitmap? = null
        private set
    var cachedStrokeCount: Int = 0
        private set
    var cachedLastStrokeId: String? = null
        private set
    var cachedScale: Float = 0f
        private set
    var cachedOffsetX: Float = 0f
        private set
    var cachedOffsetY: Float = 0f
        private set
    var cachedWidth: Int = 0
        private set
    var cachedHeight: Int = 0
        private set
    var cachedIsDark: Boolean = false
        private set

    private var cachedStrokesDigest: Int = 0
    private val paint = AndroidPaint()

    private fun computeStrokesDigest(strokes: List<StrokeItem>): Int {
        var h = strokes.size
        for (s in strokes) {
            h = 31 * h + s.id.hashCode()
            h = 31 * h + s.points.size
            val first = s.points.firstOrNull()
            val last = s.points.lastOrNull()
            if (first != null) {
                h = 31 * h + first.x.toRawBits()
                h = 31 * h + first.y.toRawBits()
            }
            if (last != null) {
                h = 31 * h + last.x.toRawBits()
                h = 31 * h + last.y.toRawBits()
            }
        }
        return h
    }

    fun getOrRender(
        strokes: List<StrokeItem>,
        viewportWidth: Int,
        viewportHeight: Int,
        scale: Float,
        offsetX: Float,
        offsetY: Float,
        isDarkCanvas: Boolean
    ): Bitmap? {
        if (viewportWidth <= 0 || viewportHeight <= 0 || strokes.isEmpty()) {
            return null
        }

        val lastId = strokes.lastOrNull()?.id
        val prefixDigest = if (strokes.size > 1) computeStrokesDigest(strokes.subList(0, strokes.size - 1)) else 0
        val fullDigest = computeStrokesDigest(strokes)
        val canAppendIncrementally = bitmap != null &&
            cachedWidth == viewportWidth &&
            cachedHeight == viewportHeight &&
            cachedScale == scale &&
            cachedOffsetX == offsetX &&
            cachedOffsetY == offsetY &&
            cachedIsDark == isDarkCanvas &&
            strokes.size == cachedStrokeCount + 1 &&
            cachedStrokesDigest == prefixDigest

        if (bitmap != null &&
            cachedWidth == viewportWidth &&
            cachedHeight == viewportHeight &&
            cachedScale == scale &&
            cachedOffsetX == offsetX &&
            cachedOffsetY == offsetY &&
            cachedIsDark == isDarkCanvas &&
            cachedStrokeCount == strokes.size &&
            cachedLastStrokeId == lastId &&
            cachedStrokesDigest == fullDigest
        ) {
            return bitmap
        }

        val targetBitmap = if (bitmap != null && cachedWidth == viewportWidth && cachedHeight == viewportHeight) {
            bitmap!!
        } else {
            bitmap?.recycle()
            Bitmap.createBitmap(viewportWidth, viewportHeight, Bitmap.Config.ARGB_8888).also {
                bitmap = it
            }
        }

        val canvas = AndroidCanvas(targetBitmap)
        if (canAppendIncrementally) {
            canvas.save()
            canvas.translate(offsetX, offsetY)
            canvas.scale(scale, scale)
            StrokeRenderer.drawAndroidStroke(canvas, strokes.last(), isDarkCanvas, paint)
            canvas.restore()
        } else {
            targetBitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            canvas.save()
            canvas.translate(offsetX, offsetY)
            canvas.scale(scale, scale)
            for (s in strokes) {
                StrokeRenderer.drawAndroidStroke(canvas, s, isDarkCanvas, paint)
            }
            canvas.restore()
        }

        cachedStrokeCount = strokes.size
        cachedLastStrokeId = lastId
        cachedStrokesDigest = fullDigest
        cachedScale = scale
        cachedOffsetX = offsetX
        cachedOffsetY = offsetY
        cachedWidth = viewportWidth
        cachedHeight = viewportHeight
        cachedIsDark = isDarkCanvas
        return targetBitmap
    }
}
