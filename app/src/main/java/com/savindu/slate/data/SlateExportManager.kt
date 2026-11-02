package com.savindu.slate.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.compose.ui.geometry.Rect
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.ui.board.PageTemplateRenderer
import com.savindu.slate.ui.canvas.StrokeRenderer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max

/**
 * Handles multi-format export & import for Slate:
 * 1. Original `.slate` binary format (with backward-compatible `SAST` embedded image trailer).
 * 2. Multi-page ISO A4 PDF (`595 x 842` pt) with vector page templates, shapes, text, and high-DPI strokes.
 * 3. Google Drive shared file link parsing (`https://drive.google.com/file/d/<fileId>/...`).
 */
object SlateExportManager {

    const val A4_WIDTH_PT = 595
    const val A4_HEIGHT_PT = 842
    private const val A4_ASPECT_H_OVER_W = 842f / 595f
    private const val DEFAULT_A4_WORLD_WIDTH = 792f
    private const val PAGE_MARGIN_WORLD = 36f
    private const val MAX_PDF_PAGES = 50

    // 2x A4 resolution (144 DPI) transparent stroke layer so Area Eraser (CLEAR) & Highlighter blends
    // render with 100% accuracy in every PDF viewer without black boxes.
    private const val PDF_STROKE_BITMAP_W = 1190
    private const val PDF_STROKE_BITMAP_H = 1684

    private const val ASSET_TRAILER_MAGIC = 0x53415354 // "SAST"
    private const val ASSET_TRAILER_VERSION = 1

    data class DecodedSlateBundle(
        val document: SlateDocument,
        val embeddedImages: Map<String, ByteArray>
    )

    fun sanitizeExportFileStem(title: String, fallback: String = "slate_export"): String {
        return title
            .replace(Regex("[^a-zA-Z0-9_\\- ]"), "")
            .trim()
            .replace(Regex("\\s+"), "_")
            .take(64)
            .ifEmpty { fallback }
    }

    /**
     * Serializes [document] in Slate's native V5 `.slate` binary format and appends any referenced
     * content-addressed image files (`img_h_*.webp`) in an optional `SAST` trailer so recipients
     * receive placed images seamlessly while standard V5 readers remain 100% compatible.
     */
    fun encodeSlateWithEmbeddedAssets(
        document: SlateDocument,
        imageBytesLookup: (fileName: String) -> ByteArray?
    ): ByteArray {
        val coreBytes = SlateRepository.serializeDocumentToBytes(document)
        val distinctFileNames = document.images
            .asSequence()
            .map { it.fileName }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

        val availableAssets = ArrayList<Pair<String, ByteArray>>(distinctFileNames.size)
        for (name in distinctFileNames) {
            val bytes = imageBytesLookup(name)
            if (bytes != null && bytes.isNotEmpty()) {
                availableAssets.add(name to bytes)
            }
        }
        if (availableAssets.isEmpty()) return coreBytes

        val outBuffer = ByteArrayOutputStream(coreBytes.size + availableAssets.sumOf { it.second.size + 32 })
        outBuffer.write(coreBytes)
        DataOutputStream(outBuffer).use { out ->
            out.writeInt(ASSET_TRAILER_MAGIC)
            out.writeInt(ASSET_TRAILER_VERSION)
            out.writeInt(availableAssets.size)
            for ((fileName, rawBytes) in availableAssets) {
                out.writeUTF(fileName)
                out.writeInt(rawBytes.size)
                out.write(rawBytes)
            }
        }
        return outBuffer.toByteArray()
    }

    /**
     * Decodes a `.slate` byte payload along with any optional `SAST` embedded image assets.
     */
    fun decodeSlateWithEmbeddedAssets(bytes: ByteArray): DecodedSlateBundle? {
        if (bytes.isEmpty()) return null
        return try {
            val bais = ByteArrayInputStream(bytes)
            DataInputStream(bais).use { inp ->
                val doc = SlateRepository.readDocumentFromDataInput(inp) ?: return null
                val assets = LinkedHashMap<String, ByteArray>()
                if (inp.available() >= 12) {
                    try {
                        val magic = inp.readInt()
                        val ver = inp.readInt()
                        if (magic == ASSET_TRAILER_MAGIC && ver == ASSET_TRAILER_VERSION) {
                            val count = inp.readInt().coerceIn(0, 200)
                            repeat(count) {
                                val fileName = inp.readUTF()
                                val len = inp.readInt()
                                if (fileName.isNotBlank() && len in 1..(20 * 1024 * 1024) && inp.available() >= len) {
                                    val buf = ByteArray(len)
                                    inp.readFully(buf)
                                    // Sanitize filename to simple basename
                                    val cleanName = File(fileName).name
                                    if (cleanName.isNotBlank()) {
                                        assets[cleanName] = buf
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Ignore optional trailer truncation; core SlateDocument is already parsed
                    }
                }
                DecodedSlateBundle(doc, assets)
            }
        } catch (_: Exception) {
            val fallbackDoc = SlateRepository.deserializeDocumentFromBytes(bytes) ?: return null
            DecodedSlateBundle(fallbackDoc, emptyMap())
        }
    }

    /**
     * Computes vertical A4 world-space page slices (`Rect`) covering all content in [document].
     */
    fun computeA4PageWorldRects(document: SlateDocument): List<Rect> {
        val rawBounds = document.contentBounds()
        if (rawBounds == null) {
            val defaultH = DEFAULT_A4_WORLD_WIDTH * A4_ASPECT_H_OVER_W
            return listOf(Rect(0f, 0f, DEFAULT_A4_WORLD_WIDTH, defaultH))
        }

        val fitsStandardPortraitWidth = rawBounds.left >= -24f &&
            rawBounds.right <= (DEFAULT_A4_WORLD_WIDTH + 24f)

        val leftWorld: Float
        val widthWorld: Float
        if (fitsStandardPortraitWidth) {
            leftWorld = 0f
            widthWorld = DEFAULT_A4_WORLD_WIDTH
        } else {
            leftWorld = rawBounds.left - PAGE_MARGIN_WORLD
            widthWorld = max(DEFAULT_A4_WORLD_WIDTH, rawBounds.width + PAGE_MARGIN_WORLD * 2f)
        }

        val heightWorld = widthWorld * A4_ASPECT_H_OVER_W
        val startTopWorld = if (rawBounds.top >= -24f && rawBounds.top < heightWorld) {
            0f
        } else {
            rawBounds.top - PAGE_MARGIN_WORLD
        }
        val endBottomWorld = max(startTopWorld + heightWorld, rawBounds.bottom + PAGE_MARGIN_WORLD)
        val totalSpanH = (endBottomWorld - startTopWorld).coerceAtLeast(heightWorld)
        val pageCount = ceil(totalSpanH / heightWorld).toInt().coerceIn(1, MAX_PDF_PAGES)

        return (0 until pageCount).map { pageIdx ->
            val top = startTopWorld + pageIdx * heightWorld
            Rect(
                left = leftWorld,
                top = top,
                right = leftWorld + widthWorld,
                bottom = top + heightWorld
            )
        }
    }

    /**
     * Renders [document] into a multi-page ISO A4 PDF (`595 x 842` pt per page) at [outFile].
     * Returns the number of pages written (always >= 1).
     */
    fun renderDocumentToA4PdfFile(
        context: Context,
        document: SlateDocument,
        imageLookup: (String) -> Bitmap?,
        isDarkCanvas: Boolean,
        solidBackgroundArgb: Int,
        outFile: File
    ): Int {
        val typeface: Typeface? = try {
            ResourcesCompat.getFont(context, R.font.outfit)
        } catch (_: Exception) {
            null
        }

        val pageRects = computeA4PageWorldRects(document)
        val imgPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG or AndroidPaint.FILTER_BITMAP_FLAG)
        val shapePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
        val textPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            if (typeface != null) this.typeface = typeface
        }
        val strokePaint = AndroidPaint()

        var strokeBitmap: Bitmap? = if (document.strokes.isNotEmpty()) {
            Bitmap.createBitmap(PDF_STROKE_BITMAP_W, PDF_STROKE_BITMAP_H, Bitmap.Config.ARGB_8888)
        } else {
            null
        }
        val strokeCanvas = strokeBitmap?.let { AndroidCanvas(it) }

        var useSoftwarePdfWriter = false
        val pdfDocument = PdfDocument()
        try {
            for ((index, pageWorld) in pageRects.withIndex()) {
                val pageInfo = PdfDocument.PageInfo.Builder(
                    A4_WIDTH_PT,
                    A4_HEIGHT_PT,
                    index + 1
                ).create()
                val page = try {
                    pdfDocument.startPage(pageInfo)
                } catch (_: IllegalStateException) {
                    // JVM / headless environments without native Skia PdfDocument JNI
                    useSoftwarePdfWriter = true
                    break
                }
                drawSingleA4PageContent(
                    canvas = page.canvas,
                    targetWidthUnits = A4_WIDTH_PT.toFloat(),
                    document = document,
                    pageWorld = pageWorld,
                    imageLookup = imageLookup,
                    isDarkCanvas = isDarkCanvas,
                    solidBackgroundArgb = solidBackgroundArgb,
                    imgPaint = imgPaint,
                    shapePaint = shapePaint,
                    textPaint = textPaint,
                    strokePaint = strokePaint,
                    strokeBitmap = strokeBitmap,
                    strokeCanvas = strokeCanvas
                )
                pdfDocument.finishPage(page)
            }

            if (!useSoftwarePdfWriter) {
                FileOutputStream(outFile).use { fos ->
                    pdfDocument.writeTo(fos)
                }
                return pageRects.size
            }
        } finally {
            try {
                pdfDocument.close()
            } catch (_: Exception) {
            }
            if (!useSoftwarePdfWriter) {
                strokeBitmap?.recycle()
                strokeBitmap = null
            }
        }

        // Pure-Kotlin ISO A4 (`[0 0 595 842]`) PDF-1.4 fallback when native PdfDocument JNI is unavailable
        try {
            writeIsoA4PdfFallback(
                pageRects = pageRects,
                outFile = outFile
            ) { pageWorld, pageCanvas, pageWidthPx ->
                drawSingleA4PageContent(
                    canvas = pageCanvas,
                    targetWidthUnits = pageWidthPx.toFloat(),
                    document = document,
                    pageWorld = pageWorld,
                    imageLookup = imageLookup,
                    isDarkCanvas = isDarkCanvas,
                    solidBackgroundArgb = solidBackgroundArgb,
                    imgPaint = imgPaint,
                    shapePaint = shapePaint,
                    textPaint = textPaint,
                    strokePaint = strokePaint,
                    strokeBitmap = strokeBitmap,
                    strokeCanvas = strokeCanvas
                )
            }
            return pageRects.size
        } finally {
            strokeBitmap?.recycle()
            strokeBitmap = null
        }
    }

    private fun drawSingleA4PageContent(
        canvas: AndroidCanvas,
        targetWidthUnits: Float,
        document: SlateDocument,
        pageWorld: Rect,
        imageLookup: (String) -> Bitmap?,
        isDarkCanvas: Boolean,
        solidBackgroundArgb: Int,
        imgPaint: AndroidPaint,
        shapePaint: AndroidPaint,
        textPaint: AndroidPaint,
        strokePaint: AndroidPaint,
        strokeBitmap: Bitmap?,
        strokeCanvas: AndroidCanvas?
    ) {
        // 0. Solid canvas paper background
        canvas.drawColor(solidBackgroundArgb)

        val scaleToTarget = targetWidthUnits / pageWorld.width.coerceAtLeast(1f)
        canvas.save()
        canvas.scale(scaleToTarget, scaleToTarget)
        canvas.translate(-pageWorld.left, -pageWorld.top)
        canvas.clipRect(pageWorld.left, pageWorld.top, pageWorld.right, pageWorld.bottom)

        // 1. Vector Page Template (Normal Ruled, Square Grid, Dots, Cornell, Two-Column, Checklist)
        PageTemplateRenderer.drawAndroidPageTemplate(
            canvas = canvas,
            template = document.pageTemplate,
            worldBounds = pageWorld,
            isDarkCanvas = isDarkCanvas
        )

        // 2. Placed Images overlapping this A4 page
        for (img in document.images) {
            if (!img.bounds().overlaps(pageWorld.inflate(64f))) continue
            val bmp = imageLookup(img.fileName) ?: continue
            canvas.save()
            val cx = img.x + img.width / 2f
            val cy = img.y + img.height / 2f
            canvas.translate(cx, cy)
            canvas.rotate(img.rotation)
            canvas.scale(img.scale, img.scale)
            val dst = RectF(
                -img.width / 2f,
                -img.height / 2f,
                img.width / 2f,
                img.height / 2f
            )
            canvas.drawBitmap(bmp, null, dst, imgPaint)
            canvas.restore()
        }

        // 3. Vector Geometric Shapes + Centered Shape Text
        for (shape in document.shapes) {
            if (!shape.bounds().overlaps(pageWorld.inflate(24f))) continue
            StrokeRenderer.drawAndroidShapeWithText(canvas, shape, shapePaint, textPaint)
        }

        // 4. High-DPI Isolated Stroke Layer (handles Area Eraser CLEAR & Highlighter cleanly)
        if (strokeBitmap != null && strokeCanvas != null && document.strokes.isNotEmpty()) {
            strokeBitmap.eraseColor(AndroidColor.TRANSPARENT)
            val bmpScaleX = PDF_STROKE_BITMAP_W.toFloat() / pageWorld.width.coerceAtLeast(1f)
            val bmpScaleY = PDF_STROKE_BITMAP_H.toFloat() / pageWorld.height.coerceAtLeast(1f)
            strokeCanvas.save()
            strokeCanvas.scale(bmpScaleX, bmpScaleY)
            strokeCanvas.translate(-pageWorld.left, -pageWorld.top)
            for (stroke in document.strokes) {
                StrokeRenderer.drawAndroidStroke(strokeCanvas, stroke, isDarkCanvas, strokePaint)
            }
            strokeCanvas.restore()

            val dstWorld = RectF(
                pageWorld.left,
                pageWorld.top,
                pageWorld.right,
                pageWorld.bottom
            )
            canvas.drawBitmap(strokeBitmap, null, dstWorld, imgPaint)
        }

        // 5. Crisp Vector Text Boxes
        textPaint.textAlign = AndroidPaint.Align.LEFT
        for (txt in document.texts) {
            if (txt.text.isBlank()) continue
            if (!txt.approximateBounds().overlaps(pageWorld.inflate(120f))) continue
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
    }

    /**
     * Standards-compliant multi-page ISO A4 (`595 x 842` pt) PDF-1.4 writer used if native
     * Skia `PdfDocument` JNI is unavailable.
     */
    private fun writeIsoA4PdfFallback(
        pageRects: List<Rect>,
        outFile: File,
        renderPage: (pageWorld: Rect, canvas: AndroidCanvas, widthPx: Int) -> Unit
    ) {
        val bmpW = A4_WIDTH_PT
        val bmpH = A4_HEIGHT_PT
        val pageBmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val pageCanvas = AndroidCanvas(pageBmp)
        val pixels = IntArray(bmpW * bmpH)
        val rgbBytes = ByteArray(bmpW * bmpH * 3)

        // Object numbering:
        // 1 = Catalog, 2 = Pages, then per page i (0..N-1):
        //   3 + i*3 = Page object
        //   4 + i*3 = Content stream
        //   5 + i*3 = Image XObject (FlateDecode RGB)
        val pageCount = pageRects.size
        val totalObjects = 2 + pageCount * 3
        val offsets = LongArray(totalObjects + 1)

        try {
            FileOutputStream(outFile).use { rawFos ->
                var bytesWritten = 0L
                fun writeAscii(str: String) {
                    val b = str.toByteArray(Charsets.US_ASCII)
                    rawFos.write(b)
                    bytesWritten += b.size
                }
                fun writeRaw(b: ByteArray) {
                    rawFos.write(b)
                    bytesWritten += b.size
                }

                writeAscii("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")

                // Obj 1: Catalog
                offsets[1] = bytesWritten
                writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

                // Obj 2: Pages
                val kidsRefs = (0 until pageCount).joinToString(" ") { "${3 + it * 3} 0 R" }
                offsets[2] = bytesWritten
                writeAscii("2 0 obj\n<< /Type /Pages /Kids [ $kidsRefs ] /Count $pageCount >>\nendobj\n")

                pageRects.forEachIndexed { idx, pageWorld ->
                    val pageObjId = 3 + idx * 3
                    val contentObjId = 4 + idx * 3
                    val imgObjId = 5 + idx * 3

                    renderPage(pageWorld, pageCanvas, bmpW)
                    pageBmp.getPixels(pixels, 0, bmpW, 0, 0, bmpW, bmpH)
                    var outIdx = 0
                    for (px in pixels) {
                        rgbBytes[outIdx++] = ((px shr 16) and 0xFF).toByte()
                        rgbBytes[outIdx++] = ((px shr 8) and 0xFF).toByte()
                        rgbBytes[outIdx++] = (px and 0xFF).toByte()
                    }
                    val compressed = ByteArrayOutputStream().use { baos ->
                        java.util.zip.DeflaterOutputStream(baos).use { def ->
                            def.write(rgbBytes)
                        }
                        baos.toByteArray()
                    }

                    // Page object (`[0 0 595 842]` ISO A4 MediaBox)
                    offsets[pageObjId] = bytesWritten
                    writeAscii(
                        "$pageObjId 0 obj\n" +
                            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $A4_WIDTH_PT $A4_HEIGHT_PT] " +
                            "/Resources << /XObject << /Im0 $imgObjId 0 R >> >> " +
                            "/Contents $contentObjId 0 R >>\nendobj\n"
                    )

                    // Content stream scaling XObject onto full A4 page
                    val contentCmd = "q $A4_WIDTH_PT 0 0 $A4_HEIGHT_PT 0 0 cm /Im0 Do Q\n"
                    val contentBytes = contentCmd.toByteArray(Charsets.US_ASCII)
                    offsets[contentObjId] = bytesWritten
                    writeAscii("$contentObjId 0 obj\n<< /Length ${contentBytes.size} >>\nstream\n")
                    writeRaw(contentBytes)
                    writeAscii("endstream\nendobj\n")

                    // Image XObject
                    offsets[imgObjId] = bytesWritten
                    writeAscii(
                        "$imgObjId 0 obj\n" +
                            "<< /Type /XObject /Subtype /Image /Width $bmpW /Height $bmpH " +
                            "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode " +
                            "/Length ${compressed.size} >>\nstream\n"
                    )
                    writeRaw(compressed)
                    writeAscii("\nendstream\nendobj\n")
                }

                val xrefOffset = bytesWritten
                writeAscii("xref\n0 ${totalObjects + 1}\n")
                writeAscii("0000000000 65535 f \n")
                for (objId in 1..totalObjects) {
                    writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", offsets[objId]))
                }
                writeAscii(
                    "trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R >>\n" +
                        "startxref\n$xrefOffset\n%%EOF\n"
                )
            }
        } finally {
            pageBmp.recycle()
        }
    }

    fun exportBytesToShareUri(
        context: Context,
        bytes: ByteArray,
        fileNameWithExt: String
    ): Uri? {
        return try {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            exportDir.listFiles()?.forEach { it.delete() }
            val outFile = File(exportDir, fileNameWithExt)
            FileOutputStream(outFile).use { it.write(bytes) }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Extracts a Google Drive `fileId` from a shared Drive URL or raw file ID.
     * Supports:
     * - `https://drive.google.com/file/d/<fileId>/view?usp=sharing`
     * - `https://drive.google.com/open?id=<fileId>`
     * - `https://drive.google.com/uc?id=<fileId>`
     * - `slate://drive/<fileId>`
     * - Raw Drive file ID (`[a-zA-Z0-9_-]{18,120}`)
     */
    fun extractDriveFileId(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // Extract first URL if pasted with surrounding message text
        val urlCandidate = Regex("https?://\\S+|slate://drive/\\S+")
            .find(trimmed)
            ?.value
            ?.trimEnd('.', ',', ')', ']', '>', '"', '\'')
            ?: trimmed

        // 1. /file/d/{id} or /d/{id}
        val pathMatch = Regex("/d/([a-zA-Z0-9_-]{15,120})").find(urlCandidate)
        if (pathMatch != null) {
            return pathMatch.groupValues[1]
        }

        // 2. slate://drive/{id}
        val customSchemeMatch = Regex("^slate://drive/([a-zA-Z0-9_-]{15,120})").find(urlCandidate)
        if (customSchemeMatch != null) {
            return customSchemeMatch.groupValues[1]
        }

        // 3. ?id={id} or &id={id}
        val queryMatch = Regex("[?&]id=([a-zA-Z0-9_-]{15,120})").find(urlCandidate)
        if (queryMatch != null) {
            return queryMatch.groupValues[1]
        }

        // 4. Raw Drive file ID
        if (Regex("^[a-zA-Z0-9_-]{18,120}$").matches(urlCandidate)) {
            return urlCandidate
        }
        return null
    }
}
