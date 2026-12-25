package app.televault

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.televault.data.AccountEntity
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.data.IndexDb
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Emulator screen walk (docs/EMULATOR_TESTS.md).
 *
 * Seeds a fake local index (no Telegram login, no real api keys),
 * enters through "View saved files offline", then opens every
 * screen one by one, asserting its key label is displayed and
 * saving a screenshot + semantics hierarchy per screen under
 * files/emulator-walk/ for the workflow to upload as artifacts.
 *
 * What this cannot prove: real Telegram login/upload/download,
 * HyperOS battery/autostart/overlay rules, fingerprint, TDLib
 * native behaviour (the x86_64 emulator APK has no libtdjni.so).
 */
@RunWith(AndroidJUnit4::class)
class ScreenWalkTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val context get() =
        InstrumentationRegistry.getInstrumentation().targetContext

    private fun outDir(): File =
        File(context.getExternalFilesDir(null), "emulator-walk")
            .apply { mkdirs() }

    private fun capture(name: String) {
        composeRule.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation()
            .uiAutomation.takeScreenshot()
        if (bitmap != null) {
            FileOutputStream(File(outDir(), "$name.png")).use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        val hierarchy = runCatching {
            composeRule.onNodeWithText("", substring = true)
                .printToString()
        }.getOrDefault("")
        File(outDir(), "$name.txt").writeText(
            composeRule.onAllNodesWithText("", substring = true)
                .fetchSemanticsNodes()
                .joinToString("\n") { it.config.toString() } +
                "\n---\n" + hierarchy,
        )
    }

    @Before
    fun seed() {
        val dao = IndexDb.get(context).dao()
        runBlocking {
            dao.upsertAccount(
                AccountEntity(
                    slotId = "slot1", userId = "default",
                    displayName = "Emulator Tester", addedAtMs = 1,
                ),
            )
            dao.upsertAccount(
                AccountEntity(
                    slotId = "slot2", userId = "default2",
                    displayName = "Second Tester", addedAtMs = 2,
                ),
            )
            val now = System.currentTimeMillis() / 1000
            dao.upsertFolder(
                FolderEntity(chatId = -1001, name = "Camera (Photos)"),
            )
            dao.upsertFolder(
                FolderEntity(chatId = -1002, name = "WhatsApp Video (Videos)"),
            )
            dao.upsertFiles(
                listOf(
                    FileEntity(
                        chatId = -1001, messageId = 11,
                        name = "seed-photo.jpg", sizeBytes = 2_000_000,
                        sha256 = "a".repeat(64), mimeType = "image/jpeg",
                        epochSeconds = now, tdFileId = 1,
                        offline = true,
                    ),
                    FileEntity(
                        chatId = -1002, messageId = 12,
                        name = "seed-video.mp4", sizeBytes = 5_000_000,
                        sha256 = "b".repeat(64), mimeType = "video/mp4",
                        epochSeconds = now, tdFileId = 2,
                        durationSeconds = 42, offline = true,
                    ),
                    FileEntity(
                        chatId = -1001, messageId = 13,
                        name = "seed-doc.pdf", sizeBytes = 300_000,
                        sha256 = "c".repeat(64),
                        mimeType = "application/pdf",
                        epochSeconds = now, tdFileId = 3,
                        offline = true,
                    ),
                    FileEntity(
                        chatId = -1001, messageId = 14,
                        name = "seed-trashed.jpg", sizeBytes = 100_000,
                        sha256 = "d".repeat(64), mimeType = "image/jpeg",
                        epochSeconds = now, tdFileId = 4,
                        trashedAtMs = System.currentTimeMillis(),
                    ),
                ),
            )
        }
    }

    private fun text(label: String) =
        composeRule.onNodeWithText(label, substring = true)

    private fun tapText(label: String) {
        text(label).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun walkEveryScreen() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // Setup screen (no credentials) + offline entry.
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithText(
                    "View saved files offline",
                ).fetchSemanticsNodes().isNotEmpty()
            }
            capture("00-setup")
            tapText("View saved files offline")

            // Home
            text("Library").assertIsDisplayed()
            capture("01-home")

            // Cloud
            composeRule.onNodeWithContentDescription("Cloud")
                .performClick()
            composeRule.waitForIdle()
            capture("02-cloud")

            // Folders + open folder + Back returns to Folders
            composeRule.onNodeWithContentDescription("Home")
                .performClick()
            composeRule.waitForIdle()
            tapText("Cloud folders")
            text("Camera (Photos)").assertIsDisplayed()
            capture("03-folders")
            tapText("Camera (Photos)")
            capture("04-folder-open")
            androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().sendKeyDownUpSync(
                    android.view.KeyEvent.KEYCODE_BACK,
                )
            composeRule.waitForIdle()
            // Back must land on Folders again, not All files.
            text("WhatsApp Video (Videos)").assertIsDisplayed()
            capture("05-folders-back")

            // Search + People entry
            composeRule.onNodeWithContentDescription("Search")
                .performClick()
            composeRule.waitForIdle()
            capture("06-search")

            // Files (phone browser; permission may be asked)
            composeRule.onNodeWithContentDescription("Files")
                .performClick()
            composeRule.waitForIdle()
            capture("07-files")

            // Home -> People
            composeRule.onNodeWithContentDescription("Home")
                .performClick()
            composeRule.waitForIdle()
            tapText("People")
            capture("08-people")
            androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().sendKeyDownUpSync(
                    android.view.KeyEvent.KEYCODE_BACK,
                )
            composeRule.waitForIdle()

            // Vault setup/lock screen
            tapText("Private Vault")
            capture("09-vault")
            androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().sendKeyDownUpSync(
                    android.view.KeyEvent.KEYCODE_BACK,
                )
            composeRule.waitForIdle()

            // Settings hub via avatar
            composeRule.onNodeWithContentDescription(
                "Account and settings",
            ).performClick()
            composeRule.waitForIdle()
            text("Settings").assertIsDisplayed()
            capture("10-settings")

            // Dashboard
            tapText("Storage dashboard")
            capture("11-dashboard")
            back()

            // Trash
            tapText("Trash")
            capture("12-trash")
            back()

            // Offline files: sections + long-press select
            tapText("Offline files")
            capture("13-offline")
            text("Images").assertIsDisplayed()
            back()

            // Auto Backup (per-account screen)
            tapText("Auto Backup")
            text("Backs up to:").assertIsDisplayed()
            capture("14-auto-backup")
            back()

            // Accounts
            tapText("Accounts")
            capture("15-accounts")
            back()

            // Restore: title + destination visible, and no stuck
            // "Restore download" banner over it (1.0.13 — the
            // banner once stayed after Restore complete and
            // covered the heading as an overlay).
            tapText("Restore All")
            text("Downloaded files go to:").assertIsDisplayed()
            text("Restore + download all").assertIsDisplayed()
            assert(
                composeRule.onAllNodesWithText("Restore download")
                    .fetchSemanticsNodes().isEmpty(),
            ) { "stuck Restore download banner on Restore screen" }
            capture("16-restore")
            back()
        }
    }

    private fun back() {
        InstrumentationRegistry.getInstrumentation()
            .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        composeRule.waitForIdle()
    }
}
