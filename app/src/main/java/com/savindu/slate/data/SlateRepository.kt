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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Ultra-compact binary & plain-file storage in internal storage (no Room, zero heavy libraries).
 *
 * Directory structure under context.filesDir:
 * - slates/slate_<uuid>.slate  (Compact binary v2 format with CRDT timestamps, tombstones & version counter)
 * - thumbnails/slate_<uuid>.png (Small preview thumbnail for Home grid & Drive sync)
 * - images/img_<sha256>.webp    (Content-addressed images by SHA-256 hash so each is stored & uploaded once)
 * - slate_prefs.bin             (Theme mode + 3 Favourite tool slots + Hand Draw preference)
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
        private const val FORMAT_VERSION_V1 = 1
        private const val FORMAT_VERSION_V2 = 2
        private const val PREFS_MAGIC = 0x53505246 // "SPRF"

        fun slateDriveFileName(slateId: String): String = "slate_$slateId.slate"
        fun thumbDriveFileName(slateId: String): String = "slate_$slateId.png"

        fun extractSlateIdFromFileName(name: String): String? {
            if (!name.endsWith(".slate")) return null
            val stem = name.removeSuffix(".slate")
            return stem.removePrefix("slate_").takeIf { it.isNotBlank() }
        }

        fun serializeDocumentToBytes(doc: SlateDocument): ByteArray {
            val baos = ByteArrayOutputStream(2048)
            DataOutputStream(baos).use { out ->
                writeDocumentStream(out, doc)
            }
            return baos.toByteArray()
        }

        fun deserializeDocumentFromBytes(bytes: ByteArray): SlateDocument? {
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
                    readDocumentStream(inp)
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun writeDocumentStream(out: DataOutputStream, doc: SlateDocument) {
            out.writeInt(MAGIC)
            out.writeInt(FORMAT_VERSION_V2)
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

            // V2 CRDT Trailer: monotonic version, title timestamp, item timestamps, deletion tombstones
            out.writeLong(doc.version)
            out.writeLong(doc.titleUpdatedAt)
            for (s in doc.strokes) {
                out.writeLong(s.updatedAt)
            }
            for (t in doc.texts) {
                out.writeLong(t.updatedAt)
            }
            for (img in doc.images) {
                out.writeLong(img.updatedAt)
            }
            out.writeInt(doc.deletedItemIds.size)
            for ((delId, delTs) in doc.deletedItemIds) {
                out.writeUTF(delId)
                out.writeLong(delTs)
            }
        }

        private fun readDocumentStream(inp: DataInputStream): SlateDocument? {
            if (inp.readInt() != MAGIC) return null
            val formatVersion = inp.readInt()
            if (formatVersion !in FORMAT_VERSION_V1..FORMAT_VERSION_V2) return null

            val docId = inp.readUTF()
            val title = inp.readUTF()
            val updatedAt = inp.readLong()

            val strokeCount = inp.readInt().coerceAtLeast(0)
            val rawStrokes = ArrayList<StrokeItem>(strokeCount)
            repeat(strokeCount) {
                val sId = inp.readUTF()
                val toolOrd = inp.readInt()
                val tool = ToolType.entries.getOrElse(toolOrd) { ToolType.PEN }
                val color = inp.readLong()
                val size = inp.readFloat()
                val opacity = inp.readFloat()
                val ptCount = inp.readInt().coerceAtLeast(0)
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
                rawStrokes.add(
                    StrokeItem(
                        id = sId,
                        tool = tool,
                        colorArgb = color,
                        size = size,
                        opacity = opacity,
                        points = pts,
                        updatedAt = updatedAt
                    )
                )
            }

            val textCount = inp.readInt().coerceAtLeast(0)
            val rawTexts = ArrayList<TextBoxItem>(textCount)
            repeat(textCount) {
                rawTexts.add(
                    TextBoxItem(
                        id = inp.readUTF(),
                        text = inp.readUTF(),
                        x = inp.readFloat(),
                        y = inp.readFloat(),
                        fontSize = inp.readFloat(),
                        scale = inp.readFloat(),
                        colorArgb = inp.readLong(),
                        updatedAt = updatedAt
                    )
                )
            }

            val imgCount = inp.readInt().coerceAtLeast(0)
            val rawImages = ArrayList<PlacedImageItem>(imgCount)
            repeat(imgCount) {
                rawImages.add(
                    PlacedImageItem(
                        id = inp.readUTF(),
                        fileName = inp.readUTF(),
                        x = inp.readFloat(),
                        y = inp.readFloat(),
                        width = inp.readFloat(),
                        height = inp.readFloat(),
                        scale = inp.readFloat(),
                        rotation = inp.readFloat(),
                        updatedAt = updatedAt
                    )
                )
            }

            if (formatVersion == FORMAT_VERSION_V1) {
                return SlateDocument(
                    id = docId,
                    title = title,
                    updatedAt = updatedAt,
                    strokes = rawStrokes,
                    texts = rawTexts,
                    images = rawImages,
                    version = 1L,
                    titleUpdatedAt = updatedAt,
                    deletedItemIds = emptyMap()
                )
            }

            // Read V2 CRDT Trailer safely
            val docVersion = inp.readLong()
            val titleUpdatedAt = inp.readLong()
            val strokes = rawStrokes.map { it.copy(updatedAt = inp.readLong()) }
            val texts = rawTexts.map { it.copy(updatedAt = inp.readLong()) }
            val images = rawImages.map { it.copy(updatedAt = inp.readLong()) }
            val tombCount = inp.readInt().coerceIn(0, 5000)
            val tombstones = LinkedHashMap<String, Long>(tombCount)
            repeat(tombCount) {
                val delId = inp.readUTF()
                val delTs = inp.readLong()
                tombstones[delId] = delTs
            }

            return SlateDocument(
                id = docId,
                title = title,
                updatedAt = updatedAt,
                strokes = strokes,
                texts = texts,
                images = images,
                version = docVersion,
                titleUpdatedAt = titleUpdatedAt,
                deletedItemIds = tombstones
            )
        }

        fun sha256HexPrefix(bytes: ByteArray, hexChars: Int = 32): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b))
            }
            return sb.substring(0, hexChars.coerceAtMost(sb.length))
        }
    }

    data class AppPreferences(
        val darkModeOverride: Boolean?, // null = follow system, true = dark, false = light
        val favourites: List<ToolPreset>,
        val activeFavouriteIndex: Int,
        val handDrawEnabled: Boolean = false
    )

    private fun resolveExistingSlateFileUnlocked(slateId: String): File? {
        val canonical = File(slatesDir, slateDriveFileName(slateId))
        if (canonical.exists()) return canonical
        val legacy = File(slatesDir, "$slateId.slate")
        if (legacy.exists()) return legacy
        return null
    }

    private fun resolveExistingThumbFileUnlocked(slateId: String): File? {
        val canonical = File(thumbsDir, thumbDriveFileName(slateId))
        if (canonical.exists()) return canonical
        val legacy = File(thumbsDir, "$slateId.png")
        if (legacy.exists()) return legacy
        return null
    }

    fun getSlateBinaryFile(slateId: String): File {
        val canonical = File(slatesDir, slateDriveFileName(slateId))
        if (canonical.exists()) return canonical
        val legacy = File(slatesDir, "$slateId.slate")
        return if (legacy.exists()) legacy else canonical
    }

    fun getThumbnailFile(slateId: String): File {
        val canonical = File(thumbsDir, thumbDriveFileName(slateId))
        if (canonical.exists()) return canonical
        val legacy = File(thumbsDir, "$slateId.png")
        return if (legacy.exists()) legacy else canonical
    }

    fun getImageFile(fileName: String): File = File(imagesDir, fileName)

    suspend fun saveDownloadedImageBytes(fileName: String, bytes: ByteArray) =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val target = File(imagesDir, fileName)
                if (!target.exists() || target.length() == 0L) {
                    val tmp = File(imagesDir, "$fileName.tmp")
                    FileOutputStream(tmp).use { it.write(bytes) }
                    tmp.renameTo(target)
                }
            }
        }

    suspend fun saveDownloadedThumbnailBytes(slateId: String, bytes: ByteArray) =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val target = File(thumbsDir, thumbDriveFileName(slateId))
                val tmp = File(thumbsDir, "slate_$slateId.png.tmp")
                FileOutputStream(tmp).use { it.write(bytes) }
                tmp.renameTo(target)
            }
        }

    suspend fun loadPreferences(): AppPreferences = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            if (!prefsFile.exists()) {
                return@withLock AppPreferences(
                    darkModeOverride = false,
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
                    val rawCount = inp.readInt()
                    val count = rawCount.coerceIn(0, 12)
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
                    val validFavs = if (rawCount in 0..12) favs else DefaultFavourites
                    val safeIdx = if (validFavs.isEmpty()) {
                        -1
                    } else {
                        activeIdx.coerceIn(-1, validFavs.lastIndex)
                    }
                    AppPreferences(
                        darkModeOverride = darkOverride,
                        favourites = validFavs,
                        activeFavouriteIndex = safeIdx,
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
            val byId = LinkedHashMap<String, SlateSummary>(files.size)
            for (file in files) {
                val summary = readSummaryQuick(file) ?: continue
                val existing = byId[summary.id]
                if (existing == null || summary.updatedAt >= existing.updatedAt) {
                    byId[summary.id] = summary
                }
            }
            byId.values.sortedByDescending { it.updatedAt }
        }
    }

    private fun readSummaryQuick(file: File): SlateSummary? {
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                val magic = inp.readInt()
                if (magic != MAGIC) return null
                inp.readInt() // formatVersion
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
            val now = System.currentTimeMillis()
            val doc = SlateDocument(
                id = UUID.randomUUID().toString(),
                title = defaultTitle,
                updatedAt = now,
                version = 1L,
                titleUpdatedAt = now
            )
            saveSlate(doc, isDarkCanvas = false)
            doc
        }

    suspend fun loadSlate(id: String): SlateDocument? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            loadSlateUnlocked(id)
        }
    }

    private fun loadSlateUnlocked(id: String): SlateDocument? {
        val file = resolveExistingSlateFileUnlocked(id) ?: return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                readDocumentStream(inp)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Saves [doc] to internal storage as `slate_<uuid>.slate` and updates `slate_<uuid>.png`.
     * When [preserveExactVersion] is false (local edits), automatically diffs against the prior saved
     * document to record CRDT item deletion tombstones and increments the monotonic `version` counter.
     */
    suspend fun saveSlate(
        doc: SlateDocument,
        isDarkCanvas: Boolean,
        preserveExactVersion: Boolean = false
    ): SlateDocument = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val hashedDoc = ensureContentAddressedImagesUnlocked(doc)
            val prevDoc = loadSlateUnlocked(hashedDoc.id)

            val docToWrite = if (preserveExactVersion) {
                hashedDoc
            } else {
                val now = max(hashedDoc.updatedAt, System.currentTimeMillis())
                val mergedTombstones = LinkedHashMap<String, Long>()
                prevDoc?.deletedItemIds?.let { mergedTombstones.putAll(it) }
                hashedDoc.deletedItemIds.forEach { (k, v) ->
                    val existing = mergedTombstones[k]
                    if (existing == null || v > existing) mergedTombstones[k] = v
                }

                // Record tombstones for any items present in prevDoc that were removed locally
                if (prevDoc != null) {
                    val curStrokeIds = hashedDoc.strokes.asSequence().map { it.id }.toHashSet()
                    val curTextIds = hashedDoc.texts.asSequence().map { it.id }.toHashSet()
                    val curImgIds = hashedDoc.images.asSequence().map { it.id }.toHashSet()

                    for (s in prevDoc.strokes) {
                        if (s.id !in curStrokeIds) mergedTombstones[s.id] = now
                    }
                    for (t in prevDoc.texts) {
                        if (t.id !in curTextIds) mergedTombstones[t.id] = now
                    }
                    for (img in prevDoc.images) {
                        if (img.id !in curImgIds) mergedTombstones[img.id] = now
                    }
                }

                // If an item was restored (e.g., via Redo), ensure its timestamp beats any old tombstone
                val activeStrokes = hashedDoc.strokes.map { s ->
                    val tomb = mergedTombstones[s.id]
                    if (tomb != null && s.updatedAt <= tomb) {
                        mergedTombstones.remove(s.id)
                        s.copy(updatedAt = now)
                    } else {
                        mergedTombstones.remove(s.id)
                        s
                    }
                }
                val activeTexts = hashedDoc.texts.map { t ->
                    val tomb = mergedTombstones[t.id]
                    if (tomb != null && t.updatedAt <= tomb) {
                        mergedTombstones.remove(t.id)
                        t.copy(updatedAt = now)
                    } else {
                        mergedTombstones.remove(t.id)
                        t
                    }
                }
                val activeImages = hashedDoc.images.map { img ->
                    val tomb = mergedTombstones[img.id]
                    if (tomb != null && img.updatedAt <= tomb) {
                        mergedTombstones.remove(img.id)
                        img.copy(updatedAt = now)
                    } else {
                        mergedTombstones.remove(img.id)
                        img
                    }
                }

                val titleChanged = prevDoc != null && prevDoc.title != hashedDoc.title
                val nextTitleTs = when {
                    prevDoc == null -> hashedDoc.titleUpdatedAt
                    titleChanged -> now
                    else -> max(prevDoc.titleUpdatedAt, hashedDoc.titleUpdatedAt)
                }
                val nextVersion = if (prevDoc == null) {
                    max(1L, hashedDoc.version)
                } else {
                    max(prevDoc.version + 1L, hashedDoc.version)
                }

                hashedDoc.copy(
                    updatedAt = now,
                    strokes = activeStrokes,
                    texts = activeTexts,
                    images = activeImages,
                    version = nextVersion,
                    titleUpdatedAt = nextTitleTs,
                    deletedItemIds = mergedTombstones
                )
            }

            val canonicalTarget = File(slatesDir, slateDriveFileName(docToWrite.id))
            val temp = File(slatesDir, "${docToWrite.id}.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { out ->
                writeDocumentStream(out, docToWrite)
            }
            temp.renameTo(canonicalTarget)

            // Clean up legacy <id>.slate filename if migrated to slate_<id>.slate
            val legacyFile = File(slatesDir, "${docToWrite.id}.slate")
            if (legacyFile.exists() && legacyFile.absolutePath != canonicalTarget.absolutePath) {
                legacyFile.delete()
            }

            // Generate compact thumbnail slate_<uuid>.png for Home screen & Drive sync
            generateThumbnailInternal(docToWrite, isDarkCanvas)
            docToWrite
        }
    }

    private fun ensureContentAddressedImagesUnlocked(doc: SlateDocument): SlateDocument {
        if (doc.images.isEmpty()) return doc
        var changed = false
        val updatedImages = doc.images.map { item ->
            val currentFile = File(imagesDir, item.fileName)
            if (!item.fileName.startsWith("img_h_") && currentFile.exists()) {
                try {
                    val bytes = currentFile.readBytes()
                    val hash = sha256HexPrefix(bytes, 32)
                    val hashedName = "img_h_$hash.webp"
                    val hashedFile = File(imagesDir, hashedName)
                    if (!hashedFile.exists()) {
                        currentFile.copyTo(hashedFile, overwrite = false)
                    }
                    if (currentFile.absolutePath != hashedFile.absolutePath) {
                        currentFile.delete()
                    }
                    changed = true
                    item.copy(fileName = hashedName)
                } catch (_: Exception) {
                    item
                }
            } else {
                item
            }
        }
        return if (changed) doc.copy(images = updatedImages) else doc
    }

    private fun generateThumbnailInternal(doc: SlateDocument, isDarkCanvas: Boolean) {
        val canonicalThumb = File(thumbsDir, thumbDriveFileName(doc.id))
        val legacyThumb = File(thumbsDir, "${doc.id}.png")
        if (legacyThumb.exists() && legacyThumb.absolutePath != canonicalThumb.absolutePath) {
            legacyThumb.delete()
        }

        if (doc.strokes.isEmpty() && doc.texts.isEmpty() && doc.images.isEmpty()) {
            if (canonicalThumb.exists()) canonicalThumb.delete()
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
            FileOutputStream(canonicalThumb).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 85, fos)
            }
        } catch (_: Exception) {
        }
    }

    fun getThumbnailBitmapSync(slateId: String): Bitmap? {
        val file = resolveExistingThumbFileUnlocked(slateId) ?: return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun renameSlate(id: String, newTitle: String) {
        val doc = loadSlate(id) ?: return
        val prefs = loadPreferences()
        val now = System.currentTimeMillis()
        saveSlate(
            doc.copy(
                title = newTitle.trim().ifEmpty { "Untitled Slate" },
                updatedAt = now,
                titleUpdatedAt = now
            ),
            isDarkCanvas = prefs.darkModeOverride == true
        )
    }

    suspend fun deleteSlate(id: String) = withContext(Dispatchers.IO) {
        val doc = loadSlate(id)
        ioMutex.withLock {
            File(slatesDir, slateDriveFileName(id)).delete()
            File(slatesDir, "$id.slate").delete()
            File(thumbsDir, thumbDriveFileName(id)).delete()
            File(thumbsDir, "$id.png").delete()

            // Reference-count content-addressed images before removing from disk
            if (doc != null && doc.images.isNotEmpty()) {
                val otherSlateFiles = slatesDir.listFiles { f -> f.isFile && f.name.endsWith(".slate") }
                    .orEmpty()
                val stillReferenced = HashSet<String>()
                for (otherFile in otherSlateFiles) {
                    val otherId = extractSlateIdFromFileName(otherFile.name) ?: continue
                    if (otherId == id) continue
                    val otherDoc = loadSlateUnlocked(otherId) ?: continue
                    otherDoc.images.forEach { stillReferenced.add(it.fileName) }
                }

                doc.images.forEach { img ->
                    if (img.fileName !in stillReferenced) {
                        synchronized(bitmapCache) {
                            bitmapCache.remove(img.fileName)
                        }
                        File(imagesDir, img.fileName).delete()
                    }
                }
            }
        }
    }

    /**
     * Imports an image from a content Uri into content-addressed storage (`img_h_<sha256>.webp`)
     * so identical images are stored on disk and uploaded to Google Drive only once.
     */
    suspend fun importImageFromUri(uri: Uri): Pair<String, Pair<Int, Int>>? =
        withContext(Dispatchers.IO) {
            try {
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

        val baos = ByteArrayOutputStream(32 * 1024)
        @Suppress("DEPRECATION")
        val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        finalBmp.compress(format, 86, baos)
        val encodedBytes = baos.toByteArray()
        val contentHash = sha256HexPrefix(encodedBytes, 32)

        val fileName = "img_h_$contentHash.webp"
        val outFile = File(imagesDir, fileName)
        if (!outFile.exists() || outFile.length() == 0L) {
            val tmpFile = File(imagesDir, "$fileName.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(encodedBytes)
            }
            tmpFile.renameTo(outFile)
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
