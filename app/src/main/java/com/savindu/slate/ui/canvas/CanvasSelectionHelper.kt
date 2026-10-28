package com.savindu.slate.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolType
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry and canvas-item splitting/hit-testing helpers for the Select (Lasso) tool.
 *
 * Supports:
 * 1. Freeform lasso polygon hit-testing (even-odd ray casting + segment intersection).
 * 2. Splitting multi-word or continuous ink strokes cleanly at lasso boundaries so circling
 *    part of handwritten text moves ONLY the circled ink segments.
 * 3. Splitting typed [TextBoxItem] notes into selected vs unselected word/character parts when
 *    a lasso encloses only part of a text box, so users can detach and move individual words or
 *    phrases anywhere on the canvas.
 */
object CanvasSelectionHelper {

    data class SelectionPartitionResult(
        val updatedStrokes: List<StrokeItem>,
        val selectedStrokeIds: Set<String>,
        val updatedTexts: List<TextBoxItem>,
        val selectedTextIds: Set<String>,
        val selectedImageIds: Set<String>,
        val createdItemIds: Set<String>,
        val replacedItemIds: Set<String>,
        val selectionBoundsWorld: Rect?
    ) {
        val hasSelection: Boolean
            get() = selectedStrokeIds.isNotEmpty() ||
                selectedTextIds.isNotEmpty() ||
                selectedImageIds.isNotEmpty()
    }

    /**
     * Even-odd ray-casting point-in-polygon test for a closed lasso loop.
     */
    fun isPointInPolygon(pt: Offset, polygon: List<Offset>): Boolean {
        if (polygon.size < 3) return false
        var inside = false
        var j = polygon.size - 1
        for (i in polygon.indices) {
            val pi = polygon[i]
            val pj = polygon[j]
            val intersects = ((pi.y > pt.y) != (pj.y > pt.y)) &&
                (pt.x < (pj.x - pi.x) * (pt.y - pi.y) /
                    ((pj.y - pi.y).let { if (kotlin.math.abs(it) < 1e-6f) 1e-6f else it }) + pi.x)
            if (intersects) inside = !inside
            j = i
        }
        return inside
    }

    fun polygonBounds(polygon: List<Offset>): Rect {
        if (polygon.isEmpty()) return Rect.Zero
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in polygon) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        return Rect(minX, minY, maxX, maxY)
    }

    /**
     * Evaluates a freeform lasso path (or converts a short linear drag into a selection rectangle)
     * and partitions strokes, typed text parts, and placed images into selected vs unselected items.
     */
    fun partitionSelectionByLasso(
        rawLassoPoints: List<Offset>,
        strokes: List<StrokeItem>,
        texts: List<TextBoxItem>,
        images: List<PlacedImageItem>,
        nowMs: Long = System.currentTimeMillis()
    ): SelectionPartitionResult {
        val polygon = normalizeLassoPolygon(rawLassoPoints)
        if (polygon.size < 3) {
            return SelectionPartitionResult(
                updatedStrokes = strokes,
                selectedStrokeIds = emptySet(),
                updatedTexts = texts,
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                createdItemIds = emptySet(),
                replacedItemIds = emptySet(),
                selectionBoundsWorld = null
            )
        }

        val lassoBounds = polygonBounds(polygon)
        if (lassoBounds.width < 3f && lassoBounds.height < 3f) {
            return SelectionPartitionResult(
                updatedStrokes = strokes,
                selectedStrokeIds = emptySet(),
                updatedTexts = texts,
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                createdItemIds = emptySet(),
                replacedItemIds = emptySet(),
                selectionBoundsWorld = null
            )
        }

        val outStrokes = ArrayList<StrokeItem>(strokes.size + 4)
        val selectedStrokeIds = LinkedHashSet<String>()
        val createdIds = LinkedHashSet<String>()
        val replacedIds = LinkedHashSet<String>()

        // 1. Partition ink strokes (supports partial stroke splitting at lasso boundary!)
        for (stroke in strokes) {
            if (stroke.tool == ToolType.ERASER || stroke.points.isEmpty()) {
                outStrokes.add(stroke)
                continue
            }
            val sb = stroke.bounds()
            if (!sb.overlaps(lassoBounds)) {
                outStrokes.add(stroke)
                continue
            }

            val densePoints = densifyStrokePoints(stroke.points, maxStep = 6f)
            val flags = BooleanArray(densePoints.size) { idx ->
                val pt = densePoints[idx]
                isPointInPolygon(Offset(pt.x, pt.y), polygon)
            }

            val anyInside = flags.any { it }
            val allInside = flags.all { it }

            if (!anyInside) {
                // Also check if a single-segment fast stroke crossed directly through the polygon
                val midpointHit = checkMidpointCrossings(densePoints, polygon)
                if (midpointHit) {
                    outStrokes.add(stroke)
                    selectedStrokeIds.add(stroke.id)
                } else {
                    outStrokes.add(stroke)
                }
            } else if (allInside) {
                outStrokes.add(stroke)
                selectedStrokeIds.add(stroke.id)
            } else {
                // Partial stroke selection: split into contiguous inside/outside sub-strokes
                replacedIds.add(stroke.id)
                var runStart = 0
                while (runStart < densePoints.size) {
                    val runInside = flags[runStart]
                    var runEnd = runStart
                    while (runEnd + 1 < densePoints.size && flags[runEnd + 1] == runInside) {
                        runEnd++
                    }
                    // Include boundary anchor point so split strokes join seamlessly with zero gap
                    val sliceStart = if (runStart > 0) runStart - 1 else runStart
                    val sliceEndExclusive = (runEnd + 1).coerceAtMost(densePoints.size)
                    val subPoints = densePoints.subList(sliceStart, sliceEndExclusive)
                    if (subPoints.isNotEmpty()) {
                        val subId = UUID.randomUUID().toString()
                        val subStroke = stroke.copy(
                            id = subId,
                            points = subPoints.toList(),
                            updatedAt = nowMs
                        )
                        outStrokes.add(subStroke)
                        createdIds.add(subId)
                        if (runInside) {
                            selectedStrokeIds.add(subId)
                        }
                    }
                    runStart = runEnd + 1
                }
            }
        }

        // 2. Partition typed TextBoxItems (whole text box OR partial word/substring selection!)
        val outTexts = ArrayList<TextBoxItem>(texts.size + 4)
        val selectedTextIds = LinkedHashSet<String>()

        for (textItem in texts) {
            if (textItem.text.isBlank()) {
                outTexts.add(textItem)
                continue
            }
            val tb = textItem.approximateBounds()
            if (!tb.overlaps(lassoBounds)) {
                outTexts.add(textItem)
                continue
            }

            val splitResult = splitTextBoxByPolygon(textItem, polygon, nowMs)
            when (splitResult) {
                is TextSplitOutcome.NoneSelected -> {
                    outTexts.add(textItem)
                }
                is TextSplitOutcome.WholeSelected -> {
                    outTexts.add(textItem)
                    selectedTextIds.add(textItem.id)
                }
                is TextSplitOutcome.PartialSplit -> {
                    replacedIds.add(textItem.id)
                    for (unselectedPart in splitResult.unselectedBoxes) {
                        outTexts.add(unselectedPart)
                        createdIds.add(unselectedPart.id)
                    }
                    for (selectedPart in splitResult.selectedBoxes) {
                        outTexts.add(selectedPart)
                        createdIds.add(selectedPart.id)
                        selectedTextIds.add(selectedPart.id)
                    }
                }
            }
        }

        // 3. Select PlacedImageItems whose center or majority of corners fall inside the lasso
        val selectedImageIds = LinkedHashSet<String>()
        for (img in images) {
            val ib = img.bounds()
            if (!ib.overlaps(lassoBounds)) continue
            val center = ib.center
            if (isPointInPolygon(center, polygon)) {
                selectedImageIds.add(img.id)
            }
        }

        val combinedBounds = computeSelectionBounds(
            strokes = outStrokes,
            selectedStrokeIds = selectedStrokeIds,
            texts = outTexts,
            selectedTextIds = selectedTextIds,
            images = images,
            selectedImageIds = selectedImageIds
        )

        return SelectionPartitionResult(
            updatedStrokes = outStrokes,
            selectedStrokeIds = selectedStrokeIds,
            updatedTexts = outTexts,
            selectedTextIds = selectedTextIds,
            selectedImageIds = selectedImageIds,
            createdItemIds = createdIds,
            replacedItemIds = replacedIds,
            selectionBoundsWorld = combinedBounds
        )
    }

    /**
     * Computes the world-space bounding rectangle around all currently selected strokes, texts, and images.
     */
    fun computeSelectionBounds(
        strokes: List<StrokeItem>,
        selectedStrokeIds: Set<String>,
        texts: List<TextBoxItem>,
        selectedTextIds: Set<String>,
        images: List<PlacedImageItem>,
        selectedImageIds: Set<String>
    ): Rect? {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var any = false

        if (selectedStrokeIds.isNotEmpty()) {
            for (s in strokes) {
                if (s.id in selectedStrokeIds && s.points.isNotEmpty()) {
                    val b = s.bounds()
                    minX = min(minX, b.left)
                    minY = min(minY, b.top)
                    maxX = max(maxX, b.right)
                    maxY = max(maxY, b.bottom)
                    any = true
                }
            }
        }
        if (selectedTextIds.isNotEmpty()) {
            for (t in texts) {
                if (t.id in selectedTextIds && t.text.isNotBlank()) {
                    val b = t.approximateBounds()
                    minX = min(minX, b.left)
                    minY = min(minY, b.top)
                    maxX = max(maxX, b.right)
                    maxY = max(maxY, b.bottom)
                    any = true
                }
            }
        }
        if (selectedImageIds.isNotEmpty()) {
            for (img in images) {
                if (img.id in selectedImageIds) {
                    val b = img.bounds()
                    minX = min(minX, b.left)
                    minY = min(minY, b.top)
                    maxX = max(maxX, b.right)
                    maxY = max(maxY, b.bottom)
                    any = true
                }
            }
        }

        return if (any) Rect(minX - 6f, minY - 6f, maxX + 6f, maxY + 6f) else null
    }

    private sealed interface TextSplitOutcome {
        data object NoneSelected : TextSplitOutcome
        data object WholeSelected : TextSplitOutcome
        data class PartialSplit(
            val unselectedBoxes: List<TextBoxItem>,
            val selectedBoxes: List<TextBoxItem>
        ) : TextSplitOutcome
    }

    private data class WordSpan(
        val text: String,
        val x: Float,
        val y: Float,
        val centerX: Float,
        val centerY: Float,
        val inside: Boolean
    )

    /**
     * Breaks a [TextBoxItem] into line/word spans and checks each word's visual center against
     * the lasso polygon.
     * - If all words are inside -> selects the whole [TextBoxItem] intact.
     * - If no words are inside -> leaves it untouched.
     * - If a subset of words/characters are inside -> splits contiguous runs on each line into
     *   independent [TextBoxItem] nodes at their exact world coordinates so the selected words
     *   can be dragged away cleanly!
     */
    private fun splitTextBoxByPolygon(
        item: TextBoxItem,
        polygon: List<Offset>,
        nowMs: Long
    ): TextSplitOutcome {
        val charW = item.fontSize * item.scale * 0.56f
        val lineH = item.fontSize * item.scale * 1.32f
        val padLeft = 10f
        val padTop = 6f

        val lines = item.text.split('\n')
        val lineSpans = ArrayList<List<WordSpan>>(lines.size)
        var anyInside = false
        var anyOutside = false

        val tokenRegex = Regex("\\S+\\s*|\\s+")

        for ((lineIdx, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val lineY = item.y + lineIdx * lineH
            val spansForLine = ArrayList<WordSpan>()
            val tokens = tokenRegex.findAll(line).toList()

            // If a single long unbroken token is circled partially, fall back to character-level slicing
            if (tokens.size == 1 && line.trim().length >= 3) {
                val trimmed = line
                val charInside = BooleanArray(trimmed.length) { cIdx ->
                    val cx = item.x + padLeft + (cIdx + 0.5f) * charW
                    val cy = lineY + padTop + lineH * 0.45f
                    isPointInPolygon(Offset(cx, cy), polygon)
                }
                val cAnyIn = charInside.any { it }
                val cAnyOut = charInside.any { !it }
                if (cAnyIn && cAnyOut) {
                    var start = 0
                    while (start < trimmed.length) {
                        val flag = charInside[start]
                        var end = start
                        while (end + 1 < trimmed.length && charInside[end + 1] == flag) {
                            end++
                        }
                        val sub = trimmed.substring(start, end + 1)
                        if (sub.isNotBlank()) {
                            val spanX = item.x + start * charW
                            val cx = item.x + padLeft + ((start + end + 1) * 0.5f) * charW
                            val cy = lineY + padTop + lineH * 0.45f
                            spansForLine.add(WordSpan(sub, spanX, lineY, cx, cy, flag))
                            if (flag) anyInside = true else anyOutside = true
                        }
                        start = end + 1
                    }
                    if (spansForLine.isNotEmpty()) {
                        lineSpans.add(spansForLine)
                    }
                    continue
                }
            }

            for (match in tokens) {
                val rawToken = match.value
                if (rawToken.isBlank()) continue
                val startCol = match.range.first
                val visibleLen = rawToken.trimEnd().length.coerceAtLeast(1)
                val tokenX = item.x + startCol * charW
                val cx = item.x + padLeft + (startCol + visibleLen * 0.5f) * charW
                val cy = lineY + padTop + lineH * 0.45f
                val inside = isPointInPolygon(Offset(cx, cy), polygon)
                if (inside) anyInside = true else anyOutside = true
                spansForLine.add(
                    WordSpan(
                        text = rawToken,
                        x = tokenX,
                        y = lineY,
                        centerX = cx,
                        centerY = cy,
                        inside = inside
                    )
                )
            }
            if (spansForLine.isNotEmpty()) {
                lineSpans.add(spansForLine)
            }
        }

        if (!anyInside) {
            // Check if box center is inside polygon (e.g., tiny note)
            return if (isPointInPolygon(item.approximateBounds().center, polygon)) {
                TextSplitOutcome.WholeSelected
            } else {
                TextSplitOutcome.NoneSelected
            }
        }
        if (!anyOutside) {
            return TextSplitOutcome.WholeSelected
        }

        // Group contiguous spans with the same `inside` flag on each line into clean TextBoxItems
        val unselectedBoxes = ArrayList<TextBoxItem>()
        val selectedBoxes = ArrayList<TextBoxItem>()

        for (spans in lineSpans) {
            var i = 0
            while (i < spans.size) {
                val flag = spans[i].inside
                val startSpan = spans[i]
                val sb = StringBuilder(startSpan.text)
                var j = i + 1
                while (j < spans.size && spans[j].inside == flag) {
                    sb.append(spans[j].text)
                    j++
                }
                val combinedText = sb.toString().trimEnd()
                if (combinedText.isNotBlank()) {
                    val partBox = item.copy(
                        id = UUID.randomUUID().toString(),
                        text = combinedText,
                        x = startSpan.x,
                        y = startSpan.y,
                        updatedAt = nowMs
                    )
                    if (flag) {
                        selectedBoxes.add(partBox)
                    } else {
                        unselectedBoxes.add(partBox)
                    }
                }
                i = j
            }
        }

        if (selectedBoxes.isEmpty()) return TextSplitOutcome.NoneSelected
        if (unselectedBoxes.isEmpty()) return TextSplitOutcome.WholeSelected
        return TextSplitOutcome.PartialSplit(
            unselectedBoxes = unselectedBoxes,
            selectedBoxes = selectedBoxes
        )
    }

    private fun normalizeLassoPolygon(raw: List<Offset>): List<Offset> {
        if (raw.size < 2) return emptyList()
        if (raw.size == 2) {
            val a = raw[0]
            val b = raw[1]
            return listOf(
                Offset(min(a.x, b.x), min(a.y, b.y)),
                Offset(max(a.x, b.x), min(a.y, b.y)),
                Offset(max(a.x, b.x), max(a.y, b.y)),
                Offset(min(a.x, b.x), max(a.y, b.y))
            )
        }
        // If user dragged nearly a straight diagonal line (like a rectangle marquee), expand into a box;
        // otherwise treat as a closed freeform lasso loop.
        val first = raw.first()
        val last = raw.last()
        val chordLen = hypot(last.x - first.x, last.y - first.y)
        var pathLen = 0f
        for (i in 1 until raw.size) {
            pathLen += hypot(raw[i].x - raw[i - 1].x, raw[i].y - raw[i - 1].y)
        }
        if (pathLen > 8f && chordLen / pathLen > 0.92f) {
            val b = polygonBounds(raw)
            return listOf(
                Offset(b.left, b.top),
                Offset(b.right, b.top),
                Offset(b.right, b.bottom),
                Offset(b.left, b.bottom)
            )
        }
        return raw
    }

    private fun densifyStrokePoints(points: List<StrokePoint>, maxStep: Float): List<StrokePoint> {
        if (points.size <= 1) return points
        val out = ArrayList<StrokePoint>(points.size * 2)
        out.add(points[0])
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val dist = hypot(b.x - a.x, b.y - a.y)
            if (dist > maxStep) {
                val steps = (dist / maxStep).toInt().coerceIn(1, 64)
                for (s in 1..steps) {
                    val t = s.toFloat() / (steps + 1).toFloat()
                    out.add(
                        StrokePoint(
                            x = a.x + (b.x - a.x) * t,
                            y = a.y + (b.y - a.y) * t,
                            pressure = a.pressure + (b.pressure - a.pressure) * t
                        )
                    )
                }
            }
            out.add(b)
        }
        return out
    }

    private fun checkMidpointCrossings(points: List<StrokePoint>, polygon: List<Offset>): Boolean {
        for (i in 0 until points.size - 1) {
            val mid = Offset(
                (points[i].x + points[i + 1].x) * 0.5f,
                (points[i].y + points[i + 1].y) * 0.5f
            )
            if (isPointInPolygon(mid, polygon)) return true
        }
        return false
    }
}
