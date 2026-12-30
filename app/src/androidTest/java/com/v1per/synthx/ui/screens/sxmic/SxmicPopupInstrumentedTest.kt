package com.v1per.synthx.ui.screens.sxmic

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.ui.components.LocalOpenDialogs
import com.v1per.synthx.ui.components.OpenDialogs
import com.v1per.synthx.ui.components.SynthXAlertDialog
import com.v1per.synthx.ui.testing.TestTimeouts
import com.v1per.synthx.ui.theme.SynthXTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The request popup's texts and buttons, and the count of open dialogs that it waits for. */
@RunWith(AndroidJUnit4::class)
class SxmicPopupInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
    private val tapped = mutableListOf<String>()
    private var busy by mutableStateOf(false)
    private var error by mutableStateOf<Int?>(null)

    private fun button(text: Int) = composeRule.onNode(hasText(resources.getString(text)) and hasClickAction())

    @Composable
    private fun Popup(kind: SxmicRequestKind) = SynthXTheme {
        SxmicTransferDialog(
            prompt = SxmicTransferPrompt(
                requestId = "r_Tz5bK0wq9EfA",
                kind = kind,
                mode = null,
                songs = 3,
                bytes = 9_000_000,
                vectors = 3,
                ownSongs = 1_500,
                computer = "Example PC",
            ),
            busy = busy,
            alwaysAllow = false,
            error = error,
            actions = SxmicPromptActions({ tapped += "accept" }, { tapped += "decline" }, { tapped += "always" }),
            onLater = { tapped += "later" },
        )
    }

    /** The long library text scrolls, so both buttons and the checkbox can still be reached. */
    @Test fun aLibraryRequestNamesTheComputerAndCanBeAlwaysAllowed() {
        composeRule.setContent { Popup(SxmicRequestKind.METADATA) }
        composeRule.onNodeWithText(resources.getString(R.string.sxmic_prompt_metadata_title, "Example PC"))
            .assertExists()
        composeRule.onNodeWithText(resources.getString(R.string.sxmic_prompt_always_allow)).performClick()
        button(R.string.sxmic_action_accept).performClick()
        button(R.string.sxmic_action_decline).performClick()
        assertEquals(listOf("always", "accept", "decline"), tapped)
    }

    @Test fun aTransferHasNoAlwaysAllowAndItsButtonsRestWhileTheAnswerIsOnItsWay() {
        composeRule.setContent { Popup(SxmicRequestKind.TRANSFER) }
        composeRule.onNodeWithText(resources.getString(R.string.sxmic_prompt_always_allow)).assertDoesNotExist()
        busy = true
        button(R.string.sxmic_action_accept).assertIsNotEnabled()
        button(R.string.sxmic_action_decline).assertIsNotEnabled()
        busy = false
        error = R.string.sxmic_error_unreachable
        composeRule.onNodeWithText(resources.getString(R.string.sxmic_error_unreachable)).assertExists()
    }

    @Test fun everyOpenDialogOfTheAppIsCountedUntilItCloses() {
        val dialogs = OpenDialogs()
        var first by mutableStateOf(true)
        var second by mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalOpenDialogs provides dialogs) {
                if (first) SynthXAlertDialog(onDismissRequest = {}, confirmButton = { Text("one") })
                if (second) SynthXAlertDialog(onDismissRequest = {}, confirmButton = { Text("two") })
            }
        }
        composeRule.runOnIdle { assertTrue(dialogs.any) }
        first = false
        composeRule.runOnIdle { assertTrue(dialogs.any) }
        second = false
        composeRule.runOnIdle { assertFalse(dialogs.any) }
    }
}
