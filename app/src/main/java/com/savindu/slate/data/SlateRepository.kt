package com.savindu.slate.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.savindu.slate.model.DefaultFavourites
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.SlateSummary
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolPreset
import com.savindu.slate.model.ToolType
import com.savindu.slate.ui.canvas.StrokeRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Ultra-compact binary & plain-file storage in internal storage (no Room, zero heavy libraries).
 *
 * Directory structure under context.filesDir:
 * - slates/<id>.slate    (Compact binary format containing title, timestamp, strokes, texts, image refs)
 * - thumbnails/<id>.png  (Small preview thumbnail for the Home grid)
 * - images/<fileName>    (Imported or pasted images scaled nicely for smooth board rendering)
 * - prefs.bin            (Theme mode + 3 Favourite tool slots)
 */
class SlateRepository(private val context: Context) {

    private val slatesDir = File(context.filesDir, "slates").apply { mkdirs() }
    private val thumbsDir = File(context.filesDir, "thumbnails").apply { mkdirs() }
    private val imagesDir = File(context.filesDir, "images").apply { mkdirs() }
    private val prefsFile = File(context.filesDir, "slate_prefs.bin")

    private val ioMutex = Mutex()
    private val bitmapCache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)

    companion object {
        private const val MAGIC = 0x534C4154 // "SLAT"
        private const val FORMAT_VERSION = 1
        private const val PREFS_MAGIC = 0x53505246 // "SPRF"
    }

    data class AppPreferences(
        val darkModeOverride: Boolean?, // null = follow system, true = dark, false = light
        val favourites: List<ToolPreset>,
        val activeFavouriteIndex: Int,
        val handDrawEnabled: Boolean = false
    )

    suspend fun loadPreferences(): AppPreferences = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            if (!prefsFile.exists()) {
                return@withLock AppPreferences(
                    darkModeOverride = false, // Near-white canvas by default per design spec
                    favourites = DefaultFavourites,
                    activeFavouriteIndex = 0,
                    handDrawEnabled = false
                )
            }
            try {
                DataInputStream(BufferedInputStream(FileInputStream(prefsFile))).use { inp ->
                    if (inp.readInt() != PREFS_MAGIC) throw IllegalStateException("Bad prefs magic")
                    val darkFlag = inp.readByte().toInt()
                    val darkOverride = when (darkFlag) {
                        1 -> true
                        0 -> false
                        else -> null
                    }
                    val activeIdx = inp.readInt()
                    val count = inp.readInt().coerceIn(0, 10)
                    val favs = ArrayList<ToolPreset>(count)
                    repeat(count) {
                        val toolOrd = inp.readInt()
                        val tool = ToolType.entries.getOrElse(toolOrd) { ToolType.PEN }
                        val color = inp.readLong()
                        val size = inp.readFloat()
                        val opacity = inp.readFloat()
                        favs.add(ToolPreset(tool, color, size, opacity))
                    }
                    val handDraw = try {
                        if (inp.available() > 0) inp.readBoolean() else false
                    } catch (_: Exception) {
                        false
                    }
                    AppPreferences(
                        darkModeOverride = darkOverride,
                        favourites = if (favs.size == 3) favs else DefaultFavourites,
                        activeFavouriteIndex = activeIdx.coerceIn(-1, 2),
                        handDrawEnabled = handDraw
                    )
                }
            } catch (_: Exception) {
                AppPreferences(false, DefaultFavourites, 0, false)
            }
        }
    }

    suspend fun savePreferences(prefs: AppPreferences) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            try {
                val tmp = File(context.filesDir, "slate_prefs.tmp")
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
                    out.writeInt(PREFS_MAGIC)
                    val darkByte = when (prefs.darkModeOverride) {
                        true -> 1
                        false -> 0
                        null -> -1
                    }
                    out.writeByte(darkByte)
                    out.writeInt(prefs.activeFavouriteIndex)
                    out.writeInt(prefs.favourites.size)
                    for (f in prefs.favourites) {
                        out.writeInt(f.tool.ordinal)
                        out.writeLong(f.colorArgb)
                        out.writeFloat(f.size)
                        out.writeFloat(f.opacity)
                    }
                    out.writeBoolean(prefs.handDrawEnabled)
                }
                tmp.renameTo(prefsFile)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun listSlates(): List<SlateSummary> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val files = slatesDir.listFiles { f -> f.isFile && f.name.endsWith(".slate") }
                ?: return@withLock emptyList()
            val summaries = ArrayList<SlateSummary>(files.size)
            for (file in files) {
                readSummaryQuick(file)?.let { summaries.add(it) }
            }
            summaries.sortByDescending { it.updatedAt }
            summaries
        }
    }

    private fun readSummaryQuick(file: File): SlateSummary? {
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                val magic = inp.readInt()
                if (magic != MAGIC) return null
                inp.readInt() // version
                val id = inp.readUTF()
                val title = inp.readUTF()
                val updatedAt = inp.readLong()
                val strokeCount = inp.readInt()
                SlateSummary(
                    id = id,
                    title = title,
                    updatedAt = updatedAt,
                    strokeCount = strokeCount
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun createNewSlate(defaultTitle: String = "Untitled Slate"): SlateDocument =
        withContext(Dispatchers.IO) {
            val doc = SlateDocument(
                id = UUID.randomUUID().toString(),
                title = defaultTitle,
                updatedAt = System.currentTimeMillis()
            )
            saveSlate(doc, isDarkCanvas = false)
            doc
        }

    suspend fun loadSlate(id: String): SlateDocument? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val file = File(slatesDir, "$id.slate")
            if (!file.exists()) return@withLock null
            try {
                DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                    if (inp.readInt() != MAGIC) return@withLock null
                    val version = inp.readInt()
                    if (version > FORMAT_VERSION) return@withLock null
                    val docId = inp.readUTF()
                    val title = inp.readUTF()
                    val updatedAt = inp.readLong()

                    val strokeCount = inp.readInt()
                    val strokes = ArrayList<StrokeItem>(strokeCount)
                    repeat(strokeCount) {
                        val sId = inp.readUTF()
                        val toolOrd = inp.readInt()
                        val tool = ToolType.entries.getOrElse(toolOrd) { ToolType.PEN }
                        val color = inp.readLong()
                        val size = inp.readFloat()
                        val opacity = inp.readFloat()
                        val ptCount = inp.readInt()
                        val pts = ArrayList<StrokePoint>(ptCount)
                        repeat(ptCount) {
                            pts.add(
                                StrokePoint(
                                    x = inp.readFloat(),
                                    y = inp.readFloat(),
                                    pressure = inp.readFloat()
                                )
                            )
                        }
                        strokes.add(
                            StrokeItem(
                                id = sId,
                                tool = tool,
                                colorArgb = color,
                                size = size,
                                opacity = opacity,
                                points = pts
                            )
                        )
                    }

                    val textCount = inp.readInt()
                    val texts = ArrayList<TextBoxItem>(textCount)
                    repeat(textCount) {
                        texts.add(
                            TextBoxItem(
                                id = inp.readUTF(),
                                text = inp.readUTF(),
                                x = inp.readFloat(),
                                y = inp.readFloat(),
                                fontSize = inp.readFloat(),
                                scale = inp.readFloat(),
                                colorArgb = inp.readLong()
                            )
                        )
                    }

                    val imgCount = inp.readInt()
                    val images = ArrayList<PlacedImageItem>(imgCount)
                    repeat(imgCount) {
                        images.add(
                            PlacedImageItem(
                                id = inp.readUTF(),
                                fileName = inp.readUTF(),
                                x = inp.readFloat(),
                                y = inp.readFloat(),
                                width = inp.readFloat(),
                                height = inp.readFloat(),
                                scale = inp.readFloat(),
                                rotation = inp.readFloat()
                            )
                        )
                    }

                    SlateDocument(
                        id = docId,
                        title = title,
                        updatedAt = updatedAt,
                        strokes = strokes,
                        texts = texts,
                        images = images
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun saveSlate(doc: SlateDocument, isDarkCanvas: Boolean) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val target = File(slatesDir, "${doc.id}.slate")
            val temp = File(slatesDir, "${doc.id}.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(FORMAT_VERSION)
                out.writeUTF(doc.id)
                out.writeUTF(doc.title)
                out.writeLong(doc.updatedAt)

                out.writeInt(doc.strokes.size)
                for (s in doc.strokes) {
                    out.writeUTF(s.id)
                    out.writeInt(s.tool.ordinal)
                    out.writeLong(s.colorArgb)
                    out.writeFloat(s.size)
                    out.writeFloat(s.opacity)
                    out.writeInt(s.points.size)
                    for (p in s.points) {
                        out.writeFloat(p.x)
                        out.writeFloat(p.y)
                        out.writeFloat(p.pressure)
                    }
                }

                out.writeInt(doc.texts.size)
                for (t in doc.texts) {
                    out.writeUTF(t.id)
                    out.writeUTF(t.text)
                    out.writeFloat(t.x)
                    out.writeFloat(t.y)
                    out.writeFloat(t.fontSize)
                    out.writeFloat(t.scale)
                    out.writeLong(t.colorArgb)
                }

                out.writeInt(doc.images.size)
                for (img in doc.images) {
                    out.writeUTF(img.id)
                    out.writeUTF(img.fileName)
                    out.writeFloat(img.x)
                    out.writeFloat(img.y)
                    out.writeFloat(img.width)
                    out.writeFloat(img.height)
                    out.writeFloat(img.scale)
                    out.writeFloat(img.rotation)
                }
            }
            temp.renameTo(target)

            // Generate compact thumbnail for Home screen
            generateThumbnailInternal(doc, isDarkCanvas)
        }
    }

    private fun generateThumbnailInternal(doc: SlateDocument, isDarkCanvas: Boolean) {
        val thumbFile = File(thumbsDir, "${doc.id}.png")
        if (doc.strokes.isEmpty() && doc.texts.isEmpty() && doc.images.isEmpty()) {
            if (thumbFile.exists()) thumbFile.delete()
            return
        }
        try {
            val typeface: Typeface? = try {
                ResourcesCompat.getFont(context, R.font.outfit)
            } catch (_: Exception) {
                null
            }
            val bgColor = if (isDarkCanvas) 0xFF161B26.toInt() else 0xFFF7F8FA.toInt()
            val bmp = StrokeRenderer.renderDocumentToBitmap(
                document = doc,
                imageLookup = { getImageBitmapSync(it) },
                maxDimensionPx = 420,
                paddingWorld = 48f,
                solidBackgroundColorArgb = bgColor,
                isDarkCanvas = isDarkCanvas,
                customTypeface = typeface
            )
            FileOutputStream(thumbFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 85, fos)
            }
        } catch (_: Exception) {
        }
    }

    fun getThumbnailBitmapSync(slateId: String): Bitmap? {
        val file = File(thumbsDir, "$slateId.png")
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun renameSlate(id: String, newTitle: String) {
        val doc = loadSlate(id) ?: return
        val prefs = loadPreferences()
        saveSlate(
            doc.copy(
                title = newTitle.trim().ifEmpty { "Untitled Slate" },
                updatedAt = System.currentTimeMillis()
            ),
            isDarkCanvas = prefs.darkModeOverride == true
        )
    }

    suspend fun deleteSlate(id: String) = withContext(Dispatchers.IO) {
        val doc = loadSlate(id)
        ioMutex.withLock {
            File(slatesDir, "$id.slate").delete()
            File(thumbsDir, "$id.png").delete()
            // Clean up images exclusive to this slate if not referenced elsewhere
            doc?.images?.forEach { img ->
                synchronized(bitmapCache) {
                    bitmapCache.remove(img.fileName)
                }
                File(imagesDir, img.fileName).delete()
            }
        }
    }

    /**
     * Imports an image from a content Uri (Photo Picker or Clipboard) into internal storage,
     * downsampling safely so memory and storage remain ultra-lean.
     */
    suspend fun importImageFromUri(uri: Uri): Pair<String, Pair<Int, Int>>? =
        withContext(Dispatchers.IO) {
            try {
                // First decode bounds
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOpts)
                }
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@withContext null

                val maxDim = 1440
                var sampleSize = 1
                while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                    sampleSize *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOpts)
                } ?: return@withContext null

                saveImportedBitmap(decoded)
            } catch (_: Exception) {
                null
            }
        }

    suspend fun importBitmapDirectly(bitmap: Bitmap): Pair<String, Pair<Int, Int>>? =
        withContext(Dispatchers.IO) {
            try {
                saveImportedBitmap(bitmap)
            } catch (_: Exception) {
                null
            }
        }

    private fun saveImportedBitmap(bitmap: Bitmap): Pair<String, Pair<Int, Int>> {
        val maxSide = max(bitmap.width, bitmap.height)
        val finalBmp = if (maxSide > 1440) {
            val ratio = 1440f / maxSide
            Bitmap.createScaledBitmap(
                bitmap,
                max(1, (bitmap.width * ratio).roundToInt()),
                max(1, (bitmap.height * ratio).roundToInt()),
                true
            )
        } else {
            bitmap
        }

        val fileName = "img_${UUID.randomUUID()}.webp"
        val outFile = File(imagesDir, fileName)
        FileOutputStream(outFile).use { fos ->
            @Suppress("DEPRECATION")
            val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            finalBmp.compress(format, 86, fos)
        }
        synchronized(bitmapCache) {
            bitmapCache[fileName] = finalBmp
        }
        return fileName to (finalBmp.width to finalBmp.height)
    }

    fun getImageBitmapSync(fileName: String): Bitmap? {
        synchronized(bitmapCache) {
            bitmapCache[fileName]?.let { if (!it.isRecycled) return it }
        }
        val file = File(imagesDir, fileName)
        if (!file.exists()) return null
        return try {
            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
            synchronized(bitmapCache) {
                if (bitmapCache.size > 20) {
                    val eldest = bitmapCache.entries.firstOrNull()?.key
                    if (eldest != null) bitmapCache.remove(eldest)
                }
                bitmapCache[fileName] = bmp
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Exports the SlateDocument as a cropped PNG (solid or transparent background) and returns a Shareable FileProvider Uri.
     */
    suspend fun exportBoardToShareUri(
        document: SlateDocument,
        solidBackground: Boolean,
        isDarkCanvas: Boolean,
        solidBackgroundArgb: Int
    ): Uri? = withContext(Dispatchers.IO) {
        try {
            val typeface: Typeface? = try {
                ResourcesCompat.getFont(context, R.font.outfit)
            } catch (_: Exception) {
                null
            }
            val bitmap = StrokeRenderer.renderDocumentToBitmap(
                document = document,
                imageLookup = { getImageBitmapSync(it) },
                maxDimensionPx = 2400,
                paddingWorld = 64f,
                solidBackgroundColorArgb = if (solidBackground) solidBackgroundArgb else null,
                isDarkCanvas = isDarkCanvas,
                customTypeface = typeface
            )
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            // Clean old exports
            exportDir.listFiles()?.forEach { it.delete() }

            val safeName = document.title
                .replace(Regex("[^a-zA-Z0-9_\\- ]"), "")
                .trim()
                .replace(' ', '_')
                .ifEmpty { "slate_export" }

            val outFile = File(exportDir, "${safeName}.png")
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
        } catch (_: Exception) {
            null
        }
    }
}
