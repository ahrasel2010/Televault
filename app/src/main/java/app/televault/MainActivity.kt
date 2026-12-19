package app.televault

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import app.televault.td.TransferPhase
import app.televault.ui.AppViewModel
import app.televault.ui.TeleVaultApp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private lateinit var viewModel: AppViewModel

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
        // Opening the app / coming back to it refreshes the folder
        // list and file index in the background (throttled, cached
        // list stays on screen meanwhile) — no manual Refresh /
        // rescan needed to see earlier files.
        if (::viewModel.isInitialized) {
            viewModel.repository.autoRefreshOnForeground()
        }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app locks the Vault (master key wiped), except
        // during a short grace window for the system file picker /
        // permission dialog / document viewer we just launched.
        // A transfer already running continues; its pending Vault
        // record makes it resumable after the next unlock.
        if (::viewModel.isInitialized) viewModel.vault.lockOnBackground()
    }
}
