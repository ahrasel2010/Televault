package app.televault

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import app.televault.td.TransferPhase
import app.televault.ui.AppViewModel
import app.televault.ui.TeleVaultApp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel = ViewModelProvider(this)[AppViewModel::class.java]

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

        setContent { TeleVaultApp(viewModel) }
    }
}
