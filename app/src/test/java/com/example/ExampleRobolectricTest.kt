package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolType
import com.savindu.slate.ui.canvas.StrokeRenderer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
    fun `slate repository saves and reloads strokes and text cleanly`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SlateRepository(context)
        val created = repo.createNewSlate("Design Notes")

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
            )
        )
        val note = TextBoxItem(
            id = "t1",
            text = "Liquid Glass UI",
            x = 120f,
            y = 140f,
            fontSize = 24f,
            scale = 1f,
            colorArgb = 0xFF181C24L
        )
        val updated = SlateDocument(
            id = created.id,
            title = "Design Notes",
            updatedAt = System.currentTimeMillis(),
            strokes = listOf(stroke),
            texts = listOf(note),
            images = emptyList()
        )
        repo.saveSlate(updated, isDarkCanvas = false)

        val reloaded = repo.loadSlate(created.id)
        assertNotNull(reloaded)
        assertEquals("Design Notes", reloaded!!.title)
        assertEquals(1, reloaded.strokes.size)
        assertEquals(3, reloaded.strokes[0].points.size)
        assertEquals("Liquid Glass UI", reloaded.texts[0].text)
        assertTrue(StrokeRenderer.hitTestStroke(stroke, 45f, 30f, 8f))
    }
}
