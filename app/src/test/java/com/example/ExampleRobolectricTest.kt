package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolType
import com.savindu.slate.sync.SlateCrdtMerger
import com.savindu.slate.sync.SyncMetadataStore
import com.savindu.slate.ui.canvas.StrokeRenderer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

    @Test
    fun `app name string resource is Slate`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Slate", appName)
    }

    @Test
    fun `slate repository saves v2 format with version and tombstones and deduplicates images by hash`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SlateRepository(context)
        val created = repo.createNewSlate("Design Notes")

        assertTrue(repo.getSlateBinaryFile(created.id).name == "slate_${created.id}.slate")
        assertTrue(repo.getThumbnailFile(created.id).name == "slate_${created.id}.png")

        val stroke = StrokeItem(
            id = "s1",
            tool = ToolType.PEN,
            colorArgb = 0xFF2563EBL,
            size = 6f,
            opacity = 1f,
            points = listOf(
                StrokePoint(10f, 10f, 0.8f),
                StrokePoint(45f, 30f, 0.9f),
                StrokePoint(90f, 75f, 0.7f)
            ),
            updatedAt = 1_700_000_100L
        )
        val note = TextBoxItem(
            id = "t1",
            text = "Liquid Glass UI",
            x = 120f,
            y = 140f,
            fontSize = 24f,
            scale = 1f,
            colorArgb = 0xFF181C24L,
            updatedAt = 1_700_000_200L
        )
        val updated = SlateDocument(
            id = created.id,
            title = "Design Notes",
            updatedAt = 1_700_000_500L,
            strokes = listOf(stroke),
            texts = listOf(note),
            images = emptyList(),
            version = created.version,
            titleUpdatedAt = 1_700_000_400L,
            deletedItemIds = mapOf("erased_stroke_99" to 1_700_000_300L)
        )
        val saved = repo.saveSlate(updated, isDarkCanvas = false)
        assertTrue(saved.version > created.version)

        val reloaded = repo.loadSlate(created.id)
        assertNotNull(reloaded)
        assertEquals("Design Notes", reloaded!!.title)
        assertEquals(saved.version, reloaded.version)
        assertEquals(1, reloaded.strokes.size)
        assertEquals(1_700_000_100L, reloaded.strokes[0].updatedAt)
        assertEquals(3, reloaded.strokes[0].points.size)
        assertEquals("Liquid Glass UI", reloaded.texts[0].text)
        assertEquals(1_700_000_300L, reloaded.deletedItemIds["erased_stroke_99"])
        assertTrue(StrokeRenderer.hitTestStroke(stroke, 45f, 30f, 8f))

        // Verify SHA-256 content-addressed image storage deduplicates identical images
        val bmpA = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(32, 144, 250))
        }
        val bmpB = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(32, 144, 250))
        }
        val importedA = repo.importBitmapDirectly(bmpA)
        val importedB = repo.importBitmapDirectly(bmpB)
        assertNotNull(importedA)
        assertNotNull(importedB)
        assertEquals(importedA!!.first, importedB!!.first)
        assertTrue(importedA.first.startsWith("img_h_") && importedA.first.endsWith(".webp"))
    }

    @Test
    fun `crdt merger combines concurrent items honors tombstones and applies LWW on move and scale`() {
        val sharedStroke = StrokeItem(
            id = "stroke_shared",
            tool = ToolType.PEN,
            colorArgb = 0xFF000000L,
            size = 4f,
            opacity = 1f,
            points = listOf(StrokePoint(0f, 0f, 0.5f), StrokePoint(10f, 10f, 0.5f)),
            updatedAt = 1000L
        )
        val localStroke = sharedStroke.copy(id = "stroke_local_only", updatedAt = 1200L)
        val remoteStroke = sharedStroke.copy(id = "stroke_remote_only", updatedAt = 1300L)

        val imageLocal = PlacedImageItem(
            id = "img_1",
            fileName = "img_h_abc.webp",
            x = 50f,
            y = 60f,
            width = 200f,
            height = 150f,
            scale = 1.0f,
            rotation = 0f,
            updatedAt = 1500L
        )
        // Remote collaborator moved & scaled img_1 later at t=2200L
        val imageRemoteNewer = imageLocal.copy(
            x = 240f,
            y = 310f,
            scale = 1.75f,
            rotation = 15f,
            updatedAt = 2200L
        )

        val localDoc = SlateDocument(
            id = "board_1",
            title = "Local Title",
            updatedAt = 2000L,
            strokes = listOf(sharedStroke, localStroke),
            texts = listOf(
                TextBoxItem("txt_1", "Draft", 10f, 20f, 20f, 1f, 0xFF000000L, updatedAt = 2500L)
            ),
            images = listOf(imageLocal),
            version = 3L,
            titleUpdatedAt = 2600L,
            deletedItemIds = emptyMap()
        )

        val remoteDoc = SlateDocument(
            id = "board_1",
            title = "Older Remote Title",
            updatedAt = 2300L,
            strokes = listOf(remoteStroke),
            texts = listOf(
                TextBoxItem("txt_1", "Old", 10f, 20f, 20f, 1f, 0xFF000000L, updatedAt = 1800L)
            ),
            images = listOf(imageRemoteNewer),
            version = 4L,
            titleUpdatedAt = 1900L,
            // Remote erased stroke_shared at t=1900L (> 1000L)
            deletedItemIds = mapOf("stroke_shared" to 1900L)
        )

        val merged = SlateCrdtMerger.mergeDocuments(localDoc, remoteDoc)

        // Title uses LWW (local 2600L > remote 1900L)
        assertEquals("Local Title", merged.title)
        assertEquals(5L, merged.version) // max(3, 4) + 1

        // stroke_shared was tombstoned; stroke_local_only & stroke_remote_only both survive
        val strokeIds = merged.strokes.map { it.id }.toSet()
        assertFalse("stroke_shared" in strokeIds)
        assertTrue("stroke_local_only" in strokeIds)
        assertTrue("stroke_remote_only" in strokeIds)

        // txt_1 keeps local's newer edit ("Draft" at 2500L > "Old" at 1800L)
        assertEquals("Draft", merged.texts.single().text)

        // img_1 adopts remote's newer move/scale/rotation (2200L > 1500L)
        val mergedImg = merged.images.single()
        assertEquals(240f, mergedImg.x, 0.01f)
        assertEquals(310f, mergedImg.y, 0.01f)
        assertEquals(1.75f, mergedImg.scale, 0.01f)
        assertEquals(15f, mergedImg.rotation, 0.01f)
    }

    @Test
    fun `sync metadata store persists dirty queue tombstones and resets remote ids on account switch`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SyncMetadataStore(context)
        store.bindAuthorizedAccount(
            email = "first@example.com",
            displayName = "First User",
            accessToken = "tok_1",
            tokenExpiresAtMs = System.currentTimeMillis() + 60_000L
        )
        store.updateState {
            it.copy(
                slateFolderId = "folder_1",
                records = mapOf(
                    "slate_abc" to SyncMetadataStore.SlateSyncRecord(
                        slateId = "slate_abc",
                        driveFileId = "drive_file_1",
                        dirtyOffline = false
                    )
                )
            )
        }
        store.markSlateDirty("slate_abc")
        store.recordLocalSlateDeletion("slate_deleted_1", deletedAtMs = 99_000L)

        val reloadedStore = SyncMetadataStore(context)
        val state = reloadedStore.readState()
        assertEquals("first@example.com", state.signedInEmail)
        assertTrue(state.records["slate_abc"]?.dirtyOffline == true)
        assertEquals(99_000L, state.deletedSlates["slate_deleted_1"])

        // Switching to a second Google account clears previous account's remote IDs so local slates upload fresh
        reloadedStore.bindAuthorizedAccount(
            email = "second@example.com",
            displayName = "Second User",
            accessToken = "tok_2",
            tokenExpiresAtMs = System.currentTimeMillis() + 60_000L
        )
        val switched = reloadedStore.readState()
        assertEquals("second@example.com", switched.signedInEmail)
        assertEquals(null, switched.slateFolderId)
        assertTrue(switched.records.isEmpty())
    }

    @Test
    fun `drive auth manager handles non ok consent intent result without throwing error 8`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SyncMetadataStore(context)
        val authManager = com.savindu.slate.sync.DriveAuthManager(context, store)

        // Null data + RESULT_CANCELED should return Cancelled cleanly rather than Failed(8)
        val cancelledResult = authManager.handleConsentIntentResult(
            resultCode = android.app.Activity.RESULT_CANCELED,
            data = null,
            pendingEmail = null,
            pendingDisplayName = null
        )
        assertTrue(cancelledResult is com.savindu.slate.sync.DriveAuthManager.AuthStepResult.Cancelled)

        // Non-null empty intent + RESULT_CANCELED previously threw ApiException(8) in getAuthorizationResultFromIntent;
        // verify it no longer surfaces Failed("Drive permission failed (8)")
        val emptyIntentResult = authManager.handleConsentIntentResult(
            resultCode = android.app.Activity.RESULT_CANCELED,
            data = android.content.Intent(),
            pendingEmail = "user@example.com",
            pendingDisplayName = "User"
        )
        assertFalse(
            emptyIntentResult is com.savindu.slate.sync.DriveAuthManager.AuthStepResult.Failed &&
                emptyIntentResult.message.contains("Drive permission failed (8)")
        )
    }

    @Test
    fun `select tool splits partial text and partial strokes by lasso and moves selected parts`() {
        // Multi-word typed text box: "Hello World" at (100, 100)
        val note = TextBoxItem(
            id = "note_1",
            text = "Hello World",
            x = 100f,
            y = 100f,
            fontSize = 22f,
            scale = 1f,
            colorArgb = 0xFF181C24L
        )
        // Continuous horizontal handwritten stroke spanning from x=100 to x=300 at y=200
        val stroke = StrokeItem(
            id = "stroke_long",
            tool = ToolType.PEN,
            colorArgb = 0xFF2563EBL,
            size = 5f,
            opacity = 1f,
            points = listOf(
                StrokePoint(100f, 200f, 1f),
                StrokePoint(180f, 200f, 1f),
                StrokePoint(280f, 200f, 1f)
            )
        )

        // Lasso enclosing only "World" (approx x=170..260, y=90..150) and the right half of the stroke (x=190..300, y=180..220)
        val lassoForTextPart = listOf(
            androidx.compose.ui.geometry.Offset(168f, 90f),
            androidx.compose.ui.geometry.Offset(270f, 90f),
            androidx.compose.ui.geometry.Offset(270f, 150f),
            androidx.compose.ui.geometry.Offset(168f, 150f)
        )

        val textPartition = com.savindu.slate.ui.canvas.CanvasSelectionHelper.partitionSelectionByLasso(
            rawLassoPoints = lassoForTextPart,
            strokes = emptyList(),
            texts = listOf(note),
            images = emptyList()
        )
        assertTrue(textPartition.hasSelection)
        assertEquals(2, textPartition.updatedTexts.size)
        val selectedWord = textPartition.updatedTexts.single { it.id in textPartition.selectedTextIds }
        val remainingWord = textPartition.updatedTexts.single { it.id !in textPartition.selectedTextIds }
        assertEquals("World", selectedWord.text)
        assertEquals("Hello", remainingWord.text)
        assertTrue(selectedWord.x > remainingWord.x)

        // Partial stroke lasso enclosing right half of stroke (x=200..300, y=185..215)
        val lassoForStrokePart = listOf(
            androidx.compose.ui.geometry.Offset(200f, 185f),
            androidx.compose.ui.geometry.Offset(300f, 185f),
            androidx.compose.ui.geometry.Offset(300f, 215f),
            androidx.compose.ui.geometry.Offset(200f, 215f)
        )
        val strokePartition = com.savindu.slate.ui.canvas.CanvasSelectionHelper.partitionSelectionByLasso(
            rawLassoPoints = lassoForStrokePart,
            strokes = listOf(stroke),
            texts = emptyList(),
            images = emptyList()
        )
        assertTrue(strokePartition.hasSelection)
        assertTrue(strokePartition.updatedStrokes.size >= 2)
        assertEquals(1, strokePartition.selectedStrokeIds.size)
    }

    @Test
    fun `customizable favourites persist variable number of presets across sessions`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SlateRepository(context)
        val customPresets = listOf(
            com.savindu.slate.model.ToolPreset(ToolType.PEN, 0xFF181C24L, 4f, 1f),
            com.savindu.slate.model.ToolPreset(ToolType.PEN, 0xFF10B981L, 8f, 0.9f),
            com.savindu.slate.model.ToolPreset(ToolType.PEN, 0xFFF43F5EL, 12f, 0.85f),
            com.savindu.slate.model.ToolPreset(ToolType.HIGHLIGHTER, 0xFFF59E0BL, 28f, 0.4f),
            com.savindu.slate.model.ToolPreset(ToolType.PEN, 0xFF8B5CF6L, 6f, 1f)
        )
        repo.savePreferences(
            SlateRepository.AppPreferences(
                darkModeOverride = false,
                favourites = customPresets,
                activeFavouriteIndex = 4,
                handDrawEnabled = true
            )
        )

        val loaded = repo.loadPreferences()
        assertEquals(5, loaded.favourites.size)
        assertEquals(4, loaded.activeFavouriteIndex)
        assertTrue(loaded.favourites[4].matches(customPresets[4]))
        assertTrue(loaded.handDrawEnabled)
    }

    @Test
    fun `select tool supports toggling between freeform lasso and rectangle marquee modes`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = com.savindu.slate.viewmodel.SlateViewModel(app)

        // Select tool activates cleanly and defaults to FREEFORM
        vm.onToolTapped(ToolType.SELECT)
        assertEquals(ToolType.SELECT, vm.boardState.value.activeTool)
        assertEquals(com.savindu.slate.model.SelectionMode.FREEFORM, vm.boardState.value.selectionMode)

        // Tapping mode toggle switches to RECTANGLE and back to FREEFORM
        vm.setSelectionMode(com.savindu.slate.model.SelectionMode.RECTANGLE)
        assertEquals(com.savindu.slate.model.SelectionMode.RECTANGLE, vm.boardState.value.selectionMode)

        // Tapping active Select button also toggles mode cleanly
        vm.onToolTapped(ToolType.SELECT)
        assertEquals(com.savindu.slate.model.SelectionMode.FREEFORM, vm.boardState.value.selectionMode)

        // Verify Rectangle mode selects with just 2 corner points (start -> end) vs Freeform mode
        val leftNote = TextBoxItem("n_left", "Alpha", 40f, 50f, 22f, 1f, 0xFF181C24L)
        val rightNote = TextBoxItem("n_right", "Beta", 320f, 50f, 22f, 1f, 0xFF181C24L)

        val rectSelection = com.savindu.slate.ui.canvas.CanvasSelectionHelper.partitionSelectionByLasso(
            rawLassoPoints = listOf(
                androidx.compose.ui.geometry.Offset(30f, 40f),
                androidx.compose.ui.geometry.Offset(180f, 120f)
            ),
            strokes = emptyList(),
            texts = listOf(leftNote, rightNote),
            images = emptyList(),
            selectionMode = com.savindu.slate.model.SelectionMode.RECTANGLE
        )
        assertTrue(rectSelection.hasSelection)
        assertEquals(setOf("n_left"), rectSelection.selectedTextIds)

        // Verify measured TextWorldLayout splits high-DPI rendered multi-word text accurately
        val measuredText = "Design System"
        val charRects = measuredText.indices.map { idx ->
            val left = 100f + 28f + idx * 30f
            androidx.compose.ui.geometry.Rect(left, 118f, left + 28f, 174f)
        }
        val measuredLayout = com.savindu.slate.model.TextWorldLayout(
            text = measuredText,
            x = 100f,
            y = 100f,
            fontSize = 22f,
            scale = 1f,
            boxBoundsWorld = androidx.compose.ui.geometry.Rect(100f, 100f, 540f, 192f),
            padLeftWorld = 28f,
            padTopWorld = 18f,
            charBoundsWorld = charRects
        )
        val highDpiNote = TextBoxItem("n_dpi", measuredText, 100f, 100f, 22f, 1f, 0xFF181C24L)
        // Rectangle around "System" (indices 7..12 => x ~ 338..518)
        val dpiSplit = com.savindu.slate.ui.canvas.CanvasSelectionHelper.partitionSelectionByLasso(
            rawLassoPoints = listOf(
                androidx.compose.ui.geometry.Offset(330f, 95f),
                androidx.compose.ui.geometry.Offset(535f, 195f)
            ),
            strokes = emptyList(),
            texts = listOf(highDpiNote),
            images = emptyList(),
            selectionMode = com.savindu.slate.model.SelectionMode.RECTANGLE,
            textLayouts = mapOf("n_dpi" to measuredLayout)
        )
        assertTrue(dpiSplit.hasSelection)
        val detachedWord = dpiSplit.updatedTexts.single { it.id in dpiSplit.selectedTextIds }
        val keptWord = dpiSplit.updatedTexts.single { it.id !in dpiSplit.selectedTextIds }
        assertEquals("System", detachedWord.text)
        assertEquals("Design", keptWord.text)
    }
}
