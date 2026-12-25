package app.televault

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import app.televault.backup.BackupScheduler
import app.televault.core.AppForeground
import app.televault.core.Diagnostics
import app.televault.td.TransferPhase
import app.televault.ui.AppViewModel
import app.televault.ui.TeleVaultApp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private lateinit var viewModel: AppViewModel
    // When the app last went to the background (0 = cold start).
    private var stoppedAtMs = 0L
    private var firstResume = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this)[AppViewModel::class.java]

        // Phase 0 has no background service yet; keep the screen on during transfers
        // so HyperOS does not kill the upload mid-test.
        lifecycleScope.launch {
            viewModel.repository.transfer.collectLatest { state ->
                val active = state.phase in setOf(
                    TransferPhase.Uploading, TransferPhase.Sending, TransferPhase.RateLimited,
                    TransferPhase.Downloading, TransferPhase.Verifying,
                )
                if (active) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        // Screenshot/recents blocking follows the Vault tab:
        // VaultScreen drives secureScreen so the window is secure
        // whenever the Vault tab is visible, except while a Vault
        // is unlocked with its own "Allow screenshots" setting on
        // (setup/unlock/recovery stay secure regardless). Leaving
        // the Vault tab clears it for the other screens.
        lifecycleScope.launch {
            viewModel.secureScreen.collectLatest { secure ->
                if (secure) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }

        setContent { TeleVaultApp(viewModel) }
    }

    override fun onResume() {
        super.onResume()
        AppForeground.set(true)
        // Opening the app / coming back to it refreshes the folder
        // list and file index in the background — no manual
        // Refresh / rescan needed to see earlier files. A cold
        // start or a real return from the background (>= 10s
        // away) FORCES the scan (0.5.7): the old 60s throttle
        // silently skipped app opens, with no indicator, which
        // is why auto refresh "never worked" for the user. A
        // quick resume (permission dialog) stays throttled but
        // still shows its state.
        if (::viewModel.isInitialized) {
            val stoppedAt = stoppedAtMs
            // Consume it: a later pause-only resume (permission /
            // biometric dialog, no onStop) must not reuse this
            // timestamp and force a full scan every time.
            stoppedAtMs = 0L
            val awayMs = if (stoppedAt == 0L) {
                // Cold start, or a pause-only resume after the
                // timestamp was consumed. Distinguish by whether
                // this is the first resume of the process.
                if (firstResume) Long.MAX_VALUE else 0L
            } else {
                System.currentTimeMillis() - stoppedAt
            }
            val wasFirstResume = firstResume
            firstResume = false
            // Overdue Auto Backup gets a chance on every foreground
            // return, not only at the daily periodic window (1.0.6).
            runCatching { BackupScheduler.checkDue(this, source = "foreground") }
                .onFailure {
                    Diagnostics.log("backup", "foreground due-check failed: ${it.message}")
                }
            viewModel.repository.autoRefreshOnForeground(
                force = awayMs >= 10_000L,
                source = when {
                    wasFirstResume -> "cold-start"
                    awayMs >= 10_000L -> "foreground-away-${awayMs / 1000}s"
                    else -> "quick-resume"
                },
            )
        }
    }

    override fun onStop() {
        super.onStop()
        AppForeground.set(false)
        stoppedAtMs = System.currentTimeMillis()
        // Leaving the app locks the Vault (master key wiped), except
        // during a short grace window for the system file picker /
        // permission dialog / document viewer we just launched.
        // A transfer already running continues; its pending Vault
        // record makes it resumable after the next unlock.
        if (::viewModel.isInitialized) viewModel.vault.lockOnBackground()
    }
}
