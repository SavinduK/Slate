package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import com.savindu.slate.MainActivity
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
    fun `creating opening editing toggling and reopening a text note works without crashing`() {
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }

        // 1. Tap New -> Text Note
        composeRule.onNodeWithTag("home_new_slate_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("home_new_note_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_new_note_button").performClick()

        // Blank note opens directly in Edit mode
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_body_input").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_title_input").performTextReplacement("Quick Grocery Note")
        composeRule.onNodeWithTag("note_title_input").performImeAction()
        composeRule.onNodeWithTag("note_body_input").performTextReplacement("# Groceries\n- [ ] Milk\n- Bread")

        // Switch to View mode
        composeRule.onNodeWithTag("note_view_mode_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_fab_edit").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_fab_edit").assertIsDisplayed()

        // Toggle checklist item directly in View mode
        composeRule.onNodeWithTag("note_checklist_row_1").performClick()

        // Toggle back to Edit mode via FAB
        composeRule.onNodeWithTag("note_fab_edit").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_edit_toolbar").fetchSemanticsNodes().isNotEmpty()
        }

        // Open Note Settings popover (and toggle Dark Mode inside Note too)
        composeRule.onNodeWithTag("note_settings_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("note_settings_popover").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_theme_toggle_button").performClick()
        composeRule.onNodeWithTag("note_settings_button").performClick()

        // Navigate back to Home
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("slates_grid").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Quick Grocery Note").fetchSemanticsNodes().isNotEmpty()
        }

        // 2. Reopen the existing Text Note by tapping its Home card
        composeRule.onNode(hasText("Quick Grocery Note")).performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_title_display").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_fab_edit").assertIsDisplayed()
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }

        // 3. Create a second Text Note right after closing the first (ensures zero stale state/crash)
        composeRule.onNodeWithTag("home_new_slate_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("home_new_note_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_new_note_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("note_body_input").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("note_title_input").assertIsDisplayed()
        composeRule.onNodeWithTag("note_back_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("home_new_slate_button").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
