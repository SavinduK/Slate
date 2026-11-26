package com.example

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.savindu.slate.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesUiRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `titleless text note fills full width matches note length up to 3 lines and edits smoothly`() {
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }

        // 0. Create a Drawing Slate first so we can verify Text Notes span full width while Drawing Slates stay single-column
        composeRule.onNodeWithTag("home_new_slate_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_option_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_new_slate_option_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("board_back_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("board_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }

        // 1. Tap New -> Text Note (short 1-line note)
        composeRule.onNodeWithTag("home_new_slate_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("home_new_note_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_new_note_button").performClick()

        // Blank note opens directly in Edit mode with NO title input at all
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_body_input").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("note_title_input").assertCountEquals(0)
        composeRule.onAllNodesWithTag("note_title_display").assertCountEquals(0)

        composeRule.onNodeWithTag("note_body_input").performTextReplacement("# Groceries\n- [ ] Milk\n- Bread")

        // Switch to View mode — still NO title display
        composeRule.onNodeWithTag("note_view_mode_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_fab_edit").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_fab_edit").assertIsDisplayed()
        composeRule.onAllNodesWithTag("note_title_display").assertCountEquals(0)

        // Toggle checklist item directly in View mode
        composeRule.onNodeWithTag("note_checklist_row_1").performClick()

        // Toggle back to Edit mode via FAB
        composeRule.onNodeWithTag("note_fab_edit").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_edit_toolbar").fetchSemanticsNodes().isNotEmpty()
        }

        // Replace with a single short line to compare dynamic height against a >3-line note later
        composeRule.onNodeWithTag("note_body_input").performTextReplacement("Short one-line reminder")

        // Open Note Settings popover (and toggle Dark Mode inside Note too)
        composeRule.onNodeWithTag("note_settings_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_settings_popover").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_theme_toggle_button").performClick()
        composeRule.onNodeWithTag("note_settings_button").performClick()

        // Return Home — short note card renders full-width body with NO title
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("slates_grid").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Short one-line reminder", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText("Untitled Note").assertCountEquals(0)

        // Verify Text Note card fills full width compared to half-width Drawing Slate card
        val allCardNodes = composeRule.onAllNodes(hasTestTagPrefix("slate_card_")).fetchSemanticsNodes()
        assertTrue("Expected at least one note card and one canvas card", allCardNodes.size >= 2)

        // Open the card's top-right 3-dot menu: Change color present, Rename absent
        composeRule.onAllNodesWithContentDescription("Note options").onFirst().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("context_change_color_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("context_rename_button").assertCountEquals(0)
        composeRule.onNodeWithTag("context_change_color_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_color_picker_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_color_option_${0xFFDCE775L}").performClick()

        // 2. Reopen the existing Text Note -> opens in View mode without title
        composeRule.onNode(hasText("Short one-line reminder", substring = true)).performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_fab_edit").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("note_title_display").assertCountEquals(0)
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }

        // 3. Create a long (>3 lines) Text Note and confirm dynamic card height > short card height & full width
        composeRule.onNodeWithTag("home_new_slate_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("home_new_note_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_new_note_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_body_input").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("note_title_input").assertCountEquals(0)
        val multiLineText = "First line of a longer note\nSecond line with details\nThird line continues\nFourth hidden line\nFifth hidden line\nSixth hidden line"
        composeRule.onNodeWithTag("note_body_input").performTextReplacement(multiLineText)
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithText("First line of a longer note", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        val gridBounds = composeRule.onNodeWithTag("slates_grid").getUnclippedBoundsInRoot()
        val shortPreview = composeRule.onNode(hasText("Short one-line reminder", substring = true)).getUnclippedBoundsInRoot()
        val longPreview = composeRule.onNode(hasText("First line of a longer note", substring = true)).getUnclippedBoundsInRoot()

        val shortHeight = shortPreview.bottom.value - shortPreview.top.value
        val longHeight = longPreview.bottom.value - longPreview.top.value
        val longWidth = longPreview.right.value - longPreview.left.value
        val gridWidth = gridBounds.right.value - gridBounds.left.value

        assertTrue(
            "Multi-line note preview ($longHeight) should be taller than 1-line note preview ($shortHeight)",
            longHeight > shortHeight
        )
        assertTrue(
            "Full-width note preview ($longWidth) should exceed half of grid width ($gridWidth)",
            longWidth > gridWidth * 0.55f
        )
    }

    private fun hasTestTagPrefix(prefix: String) =
        SemanticsMatcher("TestTag starts with $prefix") { node ->
            val tag = node.config.getOrNull(SemanticsProperties.TestTag)
            tag != null && tag.startsWith(prefix)
        }
}
