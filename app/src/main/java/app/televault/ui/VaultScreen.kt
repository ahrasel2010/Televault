package app.televault.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import app.televault.backup.BackupPermissions
import app.televault.backup.MediaAccess
import app.televault.core.Diagnostics
import app.televault.core.documentPickerMimeTypes
import app.televault.core.MediaKind
import app.televault.core.VaultBackAction
import app.televault.core.vaultBackAction
import app.televault.core.formatBytes
import app.televault.core.mediaKindOf
import app.televault.vault.VaultDecryptor
import app.televault.vault.VaultItemRecord
import app.televault.vault.VaultState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 4 Private Vault tab. Screenshots are blocked (FLAG_SECURE)
 * whenever this tab is visible, EXCEPT while a Vault is unlocked
 * and that Vault kind's own "Allow screenshots" setting is on
 * (Vault Settings; default off, stored per account+kind so the
 * decoy never reveals the real Vault's choice). Setup, unlock and
 * the Recovery Key dialog stay blocked always, whatever the
 * toggle says. Leaving the tab restores the other screens'
 * normal (non-secure) behaviour. The Vault auto-locks after the
 * configured idle time and whenever the app leaves the foreground
 * (MainActivity). Decoy Vault looks exactly like the real one.
 */
@Composable
fun VaultScreen(viewModel: AppViewModel, onExit: () -> Unit = {}) {
    val vault = viewModel.vault
    val state by vault.state.collectAsState()
    val pendingRecoveryKey by vault.pendingRecoveryKey.collectAsState()
    val pendingRecoveryIsDecoy by vault.pendingRecoveryIsDecoy.collectAsState()
    val context = LocalContext.current
    // Bumped when the Settings toggle flips, so the flag below is
    // re-read and applied immediately without a state change.
    var screenshotSettingTick by remember { mutableIntStateOf(0) }
    val unlockedKind = (state as? VaultState.Unlocked)?.kind
    val screenshotsAllowed = remember(
        unlockedKind, screenshotSettingTick, pendingRecoveryKey == null,
    ) {
        unlockedKind != null && pendingRecoveryKey == null &&
            vault.allowScreenshots(unlockedKind)
    }
    SideEffect { viewModel.setSecureScreen(!screenshotsAllowed) }
    DisposableEffect(Unit) {
        vault.refresh()
        onDispose {
            viewModel.setSecureScreen(false)
            // Immediately auto-lock: leaving the Vault tab locks.
            // An open system picker keeps the tab composed, so
            // picker grace is not broken by this.
            if (vault.autoLockImmediately && vault.isUnlocked) {
                vault.lock()
            }
        }
    }
    // Auto-lock runs in VaultManager (independent of this tab).
    // Returning to the foreground ends external-flow grace (picker /
    // document viewer) so the next backgrounding locks normally.
    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vault.onForeground()
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    // System back / gesture: setup, unlock and loading leave the
    // Vault tab; the unlocked Vault layers its own back handling
    // (selection -> album filter -> Trash -> lock and exit). While
    // the mandatory Recovery Key dialog is up, back does nothing
    // until the key is saved — that dialog has its own Done exit.
    BackHandler(
        enabled = state !is VaultState.Unlocked &&
            pendingRecoveryKey == null,
    ) { onExit() }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (val current = state) {
            is VaultState.Loading -> Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VaultBackButton("Back to Home", onExit)
                Box(
                    Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            }
            is VaultState.NotSetup -> VaultSetup(viewModel, onExit)
            is VaultState.Locked -> VaultUnlock(viewModel, current, onExit)
            is VaultState.Unlocked -> VaultContent(
                viewModel, current, onExit,
                onScreenshotSettingChanged = { screenshotSettingTick++ },
            )
        }
    }
    // Shown over ANY Vault state: setup flips to Unlocked before the
    // key returns, so this overlay (fed by VaultManager) is the only
    // place the key reliably appears.
    if (pendingRecoveryKey != null) {
        RecoveryKeyDialog(
            pendingRecoveryKey!!,
            isDecoy = pendingRecoveryIsDecoy,
        ) {
            vault.consumePendingRecoveryKey()
        }
    }
}

/** Gradient hero header for Vault setup/unlock. */
@Composable
private fun VaultHero(title: String, subtitle: String) {
    GradientHero(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Glowing gradient ring around the lock, per concept.
            Box(
                Modifier
                    .size(62.dp)
                    .clip(CircleShape)
                    .background(
                        androidx.compose.ui.graphics.Color.White
                            .copy(alpha = 0.14f),
                    )
                    .border(
                        2.dp,
                        LocalTeleVaultPalette.current.heroOn
                            .copy(alpha = 0.7f),
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Lock, contentDescription = null,
                    tint = LocalTeleVaultPalette.current.heroOn,
                    modifier = Modifier.size(28.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    color = LocalTeleVaultPalette.current.heroOn,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTeleVaultPalette.current.heroOn,
                )
            }
        }
    }
}

/** Clearly visible way out of every Vault screen. */
@Composable
private fun VaultBackButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) { Text("← $label") }
}

@Composable
private fun VaultSetup(viewModel: AppViewModel, onExit: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VaultBackButton("Back to Home", onExit)
        VaultHero("Private Vault", "Encrypted on this phone, stored in your Telegram")
        Text(
            "Step 1 of 2: choose a PIN. Step 2: you will be shown a " +
                "Recovery Key — you must save it before entering " +
                "the Vault. It is the only way back in if you " +
                "forget the PIN.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "Files in the Vault are encrypted on this phone before " +
                "upload. Telegram only sees meaningless encrypted " +
                "blobs — no names, no thumbnails, no content. A new " +
                "phone restores the Vault with your Telegram login " +
                "plus this PIN or the Recovery Key.",
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                "Warning: if you lose BOTH the PIN and the Recovery " +
                    "Key, the Vault can never be opened again. Nobody " +
                    "can recover it for you — that is the point of " +
                    "the encryption.",
                modifier = Modifier.padding(12.dp),
                color = MaterialTheme.colorScheme.error,
            )
        }
        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it.filter(Char::isDigit).take(12) },
            label = { Text("Vault PIN (6+ digits recommended)") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = confirm,
            onValueChange = { confirm = it.filter(Char::isDigit).take(12) },
            label = { Text("Confirm PIN") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth(),
        )
        if (pin.length in 4..5) {
            Text(
                "Short PINs are easier to guess — 6 or more digits " +
                    "is strongly recommended.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (error != null) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }
        Button(
            enabled = !busy,
            onClick = {
                error = when {
                    pin.length < 4 -> "PIN must be at least 4 digits."
                    pin != confirm -> "PINs do not match."
                    else -> null
                }
                if (error == null) {
                    busy = true
                    scope.launch {
                        // On success the state flips to Unlocked and
                        // the Recovery Key dialog appears over it
                        // (VaultManager.pendingRecoveryKey).
                        runCatching { viewModel.vault.setupVault(pin) }
                            .onFailure {
                                error = "Could not create Vault: ${it.message}"
                            }
                        busy = false
                    }
                }
            },
        ) { Text(if (busy) "Creating…" else "Create Vault") }
        TextButton(onClick = onExit) { Text("Cancel — back to Gallery") }
    }
}

@Composable
private fun RecoveryKeyDialog(
    recoveryKey: String,
    isDecoy: Boolean = false,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(recoveryKey, isDecoy) { mutableStateOf(false) }
    var copied by remember(recoveryKey) { mutableStateOf(false) }
    AlertDialog(
        // The Recovery Key is never screenshot-able, even when the
        // Vault's "Allow screenshots" toggle is on.
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
        onDismissRequest = {},
        title = {
            Text(
                if (isDecoy) {
                    "Save your DECOY Vault Recovery Key"
                } else {
                    "Step 2 of 2 — Save your Recovery Key"
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    (if (isDecoy) {
                        "This is the Recovery Key for the DECOY " +
                            "Vault only — it does not open the real " +
                            "Vault. "
                    } else {
                        ""
                    }) +
                        "This key opens the Vault if you forget " +
                        "the PIN. It is shown only now and cannot " +
                        "be shown again later (a new one can be " +
                        "created in Vault Settings). Write it down " +
                        "somewhere safe — not in a screenshot " +
                        "inside this phone. If the Vault locks, " +
                        "this dialog stays until you save the key.",
                )
                Text(recoveryKey, style = MaterialTheme.typography.titleLarge)
                if (copied) {
                    Text(
                        "Copied. The clipboard copy clears itself " +
                            "after a minute — paste it somewhere safe " +
                            "now.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(saved, { saved = it })
                    Text("I saved the Recovery Key")
                }
            }
        },
        confirmButton = {
            Button(enabled = saved, onClick = onDone) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = {
                // Sensitive clipboard: hidden from clipboard preview
                // on Android 13+, and cleared after a minute if it
                // still holds the key.
                val clipboard = context.getSystemService(
                    Context.CLIPBOARD_SERVICE,
                ) as? ClipboardManager
                val clip = ClipData.newPlainText(
                    "Vault Recovery Key", recoveryKey,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(
                            android.content.ClipDescription
                                .EXTRA_IS_SENSITIVE,
                            true,
                        )
                    }
                }
                clipboard?.setPrimaryClip(clip)
                copied = true
                scope.launch {
                    delay(60_000)
                    val current = clipboard?.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.text?.toString()
                    if (current == recoveryKey) {
                        if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.P
                        ) {
                            clipboard.clearPrimaryClip()
                        } else {
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText("", ""),
                            )
                        }
                    }
                }
            }) { Text("Copy") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VaultUnlock(
    viewModel: AppViewModel,
    state: VaultState.Locked,
    onExit: () -> Unit,
) {
    val vault = viewModel.vault
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showRecovery by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf("") }
    BackHandler(enabled = showRecovery) { showRecovery = false }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VaultBackButton("Back to Home", onExit)
        VaultHero("Vault locked", "Enter your PIN to open your private files")
        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it.filter(Char::isDigit).take(12) },
            label = { Text("Vault PIN") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth(),
        )
        if (state.error != null) {
            Text(state.error, color = MaterialTheme.colorScheme.error)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !busy && pin.isNotEmpty(),
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            vault.unlock(pin)
                        } finally {
                            pin = ""
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Unlocking…" else "Unlock") }
            // Real Vault first; if its fingerprint wrap fails, the
            // decoy wrap is tried next so a decoy fingerprint is
            // actually reachable.
            val biometrics = remember(state.error) {
                vault.biometricDecryptCiphers()
            }
            if (biometrics.isNotEmpty()) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        val activity = context as? FragmentActivity
                            ?: return@OutlinedButton
                        fun promptFor(index: Int) {
                            if (index >= biometrics.size) {
                                vault.endExternalFlow()
                                viewModel.showNotice(
                                    "Fingerprint unlock failed; use the PIN.",
                                )
                                return
                            }
                            val (kind, cipher) = biometrics[index]
                            val prompt = BiometricPrompt(
                                activity,
                                ContextCompat.getMainExecutor(context),
                                object : BiometricPrompt.AuthenticationCallback() {
                                    override fun onAuthenticationSucceeded(
                                        result: BiometricPrompt.AuthenticationResult,
                                    ) {
                                        val authedCipher =
                                            result.cryptoObject?.cipher
                                        if (authedCipher == null) {
                                            promptFor(index + 1)
                                            return
                                        }
                                        scope.launch {
                                            if (vault.unlockWithBiometric(
                                                    kind, authedCipher,
                                                )
                                            ) {
                                                vault.endExternalFlow()
                                            } else {
                                                promptFor(index + 1)
                                            }
                                        }
                                    }

                                    override fun onAuthenticationError(
                                        errorCode: Int,
                                        errString: CharSequence,
                                    ) {
                                        // Cancel / lockout: do not chain
                                        // to the decoy prompt.
                                        vault.endExternalFlow()
                                    }
                                },
                            )
                            runCatching {
                                prompt.authenticate(
                                    BiometricPrompt.PromptInfo.Builder()
                                        .setTitle("Unlock Vault")
                                        .setAllowedAuthenticators(
                                            BiometricManager.Authenticators
                                                .BIOMETRIC_STRONG,
                                        )
                                        .setNegativeButtonText("Use PIN")
                                        .build(),
                                    BiometricPrompt.CryptoObject(cipher),
                                )
                            }.onFailure { e ->
                                vault.endExternalFlow()
                                Diagnostics.log(
                                    "vault",
                                    "biometric prompt failed: " +
                                        "${e.javaClass.simpleName}: " +
                                        "${e.message}",
                                )
                                viewModel.showNotice(
                                    "Fingerprint prompt could not " +
                                        "open; use the PIN.",
                                )
                            }
                        }
                        // Prompt is a system overlay; grace stops the
                        // background lock firing underneath it.
                        vault.beginExternalFlow()
                        promptFor(0)
                    },
                ) { Text("Fingerprint") }
            }
        }
        if (state.error != null) {
            OutlinedButton(
                onClick = { vault.refresh() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Check again") }
        }
        if (!showRecovery) {
            OutlinedButton(
                onClick = { showRecovery = true },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Forgot PIN? Use Recovery Key") }
        }
        if (showRecovery) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Unlock with Recovery Key",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Enter the Recovery Key you saved when the " +
                            "Vault was created. After unlocking, set " +
                            "a new PIN in Vault Settings.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = recovery,
                        onValueChange = { recovery = it },
                        label = { Text("Recovery Key") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !busy && recovery.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    vault.unlockWithRecovery(recovery)
                                } finally {
                                    recovery = ""
                                    busy = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (busy) {
                                "Checking Recovery Key…"
                            } else {
                                "Unlock with Recovery Key"
                            },
                        )
                    }
                    if (busy) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                "Checking the key and syncing the " +
                                    "Vault — this can take a few " +
                                    "seconds. Keep the app open.",
                                style =
                                    MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    TextButton(onClick = { showRecovery = false }) {
                        Text("← Back to PIN unlock")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun VaultContent(
    viewModel: AppViewModel,
    state: VaultState.Unlocked,
    onExit: () -> Unit,
    onScreenshotSettingChanged: () -> Unit = {},
) {
    val vault = viewModel.vault
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var kindTab by remember { mutableStateOf(0) }
    var showTrash by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showMediaPicker by remember { mutableStateOf(false) }
    var showDocumentPicker by remember { mutableStateOf(false) }
    var documentPickerLaunchedAt by remember { mutableStateOf(0L) }
    // Files ticked in the in-app sheet before switching to the
    // phone picker; they import together with the phone pick.
    // The sheet stays open underneath, so cancelling the phone
    // picker returns with the ticked selection intact.
    var pendingVaultLocalFiles by remember {
        mutableStateOf<List<java.io.File>>(emptyList())
    }
    var phonePickerNotice by remember { mutableStateOf<String?>(null) }
    var albumFilter by remember { mutableStateOf<String?>(null) }
    var albumName by remember { mutableStateOf("") }
    var showAlbumField by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var viewing by remember { mutableStateOf<VaultItemRecord?>(null) }
    var renaming by remember { mutableStateOf<VaultItemRecord?>(null) }
    var confirmDelete by remember { mutableStateOf<List<VaultItemRecord>?>(null) }
    var confirmBusyLock by remember { mutableStateOf(false) }
    // Hoisted grid state: viewer/settings dialogs opening and
    // closing must not reset the Vault grid scroll.
    val vaultGridState = rememberLazyGridState()
    val vaultHeaderState = rememberCollapsingHeaderState {
        Triple(
            vaultGridState.firstVisibleItemIndex,
            vaultGridState.firstVisibleItemScrollOffset,
            vaultGridState.isScrollInProgress,
        )
    }

    // Both launchers are registered unconditionally at the top of
    // the unlocked Vault (never inside a dialog/branch), so they
    // are always registered before any tap can launch them.
    val documentPicker = rememberLauncherForActivityResult(
        OpenAnyDocuments(),
    ) { uris ->
        vault.endExternalFlow()
        Diagnostics.log("vault", "document picker returned ${uris.size} file(s)")
        if (uris.isEmpty() &&
            System.currentTimeMillis() - documentPickerLaunchedAt < 1_500
        ) {
            // HyperOS DocumentsUI can close instantly without ever
            // showing (0.4.3 test) — that is not a user cancel, say
            // so instead of failing silently. The sheet stayed
            // open underneath with its selection intact; the
            // message goes inside it (a global notice would hide
            // behind the dialog). A slower empty return is the
            // user cancelling: sheet simply still there.
            phonePickerNotice =
                "The phone picker closed without opening. " +
                    "Nothing was moved — your selection in " +
                    "this sheet is still here; tick files " +
                    "here instead."
        }
        if (uris.isNotEmpty()) {
            showDocumentPicker = false
            phonePickerNotice = null
            val tickedFiles = pendingVaultLocalFiles
            pendingVaultLocalFiles = emptyList()
            if (vault.isUnlocked) {
                // Ticked in-app files import too (batches are
                // serialized inside VaultManager).
                if (tickedFiles.isNotEmpty()) {
                    runCatching {
                        vault.importLocalFiles(
                            tickedFiles, albumName.trim(),
                        )
                    }.onFailure { e ->
                        Diagnostics.log(
                            "vault",
                            "document import failed to start: " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                        viewModel.showNotice(
                            "The Vault import could not start. " +
                                "Nothing was moved; try again.",
                        )
                    }
                }
                runCatching { vault.importUris(uris, albumName.trim()) }
                    .onFailure { e ->
                        Diagnostics.log(
                            "vault",
                            "document import failed to start: " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                        viewModel.showNotice(
                            "The Vault import could not start. " +
                                "Nothing was moved; try again.",
                        )
                    }
            } else {
                viewModel.showNotice(
                    "Vault locked while picking — unlock and try " +
                        "again. Nothing was moved.",
                )
            }
        }
    }
    // "Add photos/videos" must ask for media permission first,
    // exactly like the Gallery upload picker. The Vault used to
    // open the in-app picker directly: with no permission it
    // showed an empty/broken picker, and any system permission
    // UI backgrounds the app, which locks the Vault on the spot
    // unless external-flow grace is held (see beginExternalFlow).
    val mediaPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        vault.endExternalFlow()
        Diagnostics.log("vault", "media permission flow returned")
        // Granted or not, open the picker: it explains empty
        // results and still offers the system file picker.
        if (vault.isUnlocked) showMediaPicker = true
    }

    // Every external launch is guarded: a missing/disabled system
    // picker (ActivityNotFoundException) or a launcher race must
    // show an error, never take the whole app down with it.
    fun launchDocumentPicker() {
        vault.touch()
        vault.beginExternalFlow()
        documentPickerLaunchedAt = System.currentTimeMillis()
        Diagnostics.log("vault", "opening document picker")
        // Empty mime array = any file. "*/*" inside the array
        // lands in EXTRA_MIME_TYPES, which HyperOS DocumentsUI
        // rejects with IllegalArgumentException (0.4.2 test).
        runCatching { documentPicker.launch(documentPickerMimeTypes()) }
            .onFailure { e ->
                // Keep a short grace: clearing it let the stray
                // backgrounding after this failure lock the Vault.
                vault.failExternalFlow()
                Diagnostics.log(
                    "vault",
                    "document picker launch failed: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                )
                phonePickerNotice =
                    "The phone picker could not open. Nothing " +
                        "was moved — your selection in this " +
                        "sheet is still here; tick files " +
                        "here instead."
            }
    }

    fun openMediaPicker() {
        vault.touch()
        Diagnostics.log("vault", "opening media picker")
        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            vault.beginExternalFlow()
            runCatching {
                mediaPermission.launch(
                    BackupPermissions.mediaPermissionsToRequest(),
                )
            }.onFailure { e ->
                vault.failExternalFlow()
                Diagnostics.log(
                    "vault",
                    "media permission launch failed: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                )
                // Fall through to the picker: it explains the
                // empty result and offers documents instead.
                showMediaPicker = true
            }
        } else {
            showMediaPicker = true
        }
    }

    // Browsing the picker / Settings / viewer is activity: feed
    // the auto-lock timer while any of them is open, so the Vault
    // does not lock (and throw the user out) mid-pick just
    // because the last tap was a while ago. Backgrounding still
    // locks immediately via MainActivity.onStop.
    // Settings is deliberately NOT kept alive: leaving the phone
    // with Vault Settings open must still idle auto-lock.
    LaunchedEffect(showMediaPicker, showDocumentPicker, viewing) {
        if (showMediaPicker || showDocumentPicker || viewing != null) {
            while (true) {
                vault.touch()
                delay(30_000)
            }
        }
    }

    LaunchedEffect(state.kind) {
        vault.purgeExpiredTrash()
        selected = emptySet()
        showTrash = false
    }

    val kinds = listOf(MediaKind.Photo, MediaKind.Video, MediaKind.File)
    val base = if (showTrash) state.trashedItems else state.liveItems
    val albums = base.map { it.meta.album }.filter { it.isNotBlank() }
        .distinct().sorted()
    val visible = base.filter { record ->
        mediaKindOf(record.meta.mimeType, record.meta.name) == kinds[kindTab] &&
            (albumFilter == null || record.meta.album == albumFilter)
    }
    val selectedRecords = state.items.filter { it.itemId in selected }
    // If the filtered album disappears (rename/trash), don't strand
    // the user on an empty grid with no chip left to clear.
    LaunchedEffect(albums, albumFilter) {
        if (albumFilter != null && albumFilter !in albums) {
            albumFilter = null
        }
    }
    // Switching Photos/Videos/Documents, Trash or album starts at
    // the top; the first composition keeps the restored position.
    var vaultFirstComposition by remember { mutableStateOf(true) }
    LaunchedEffect(kindTab, showTrash, albumFilter) {
        if (vaultFirstComposition) {
            vaultFirstComposition = false
        } else {
            vaultGridState.scrollToItem(0)
        }
    }

    // One back press undoes the innermost layer first; the final
    // back locks the Vault and returns to the main tabs. Dialogs
    // (viewer/settings/rename/delete/picker) take back themselves,
    // so this handler stands down while any of them is open.
    fun goBack() {
        when (
            vaultBackAction(
                unlocked = true,
                hasSelection = selected.isNotEmpty(),
                hasAlbumFilter = albumFilter != null,
                inTrash = showTrash,
            )
        ) {
            VaultBackAction.ClearSelection -> selected = emptySet()
            VaultBackAction.ClearAlbumFilter -> albumFilter = null
            VaultBackAction.LeaveTrash -> {
                showTrash = false
                selected = emptySet()
            }
            VaultBackAction.LockAndExit, VaultBackAction.ExitToMain -> {
                if (state.busy) {
                    confirmBusyLock = true
                } else {
                    vault.lock()
                    onExit()
                }
            }
        }
    }
    BackHandler(
        enabled = viewing == null && !showSettings &&
            renaming == null && confirmDelete == null &&
            !showMediaPicker && !showDocumentPicker,
    ) { goBack() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Slim collapsing header (1.0.0): controls fold to one row
        // while scrolling so the grid gets the screen; tap expands.
        CollapsingHeaderCard(
            state = vaultHeaderState,
            title = if (showTrash) "Vault Trash" else "Vault",
            slimSubtitle = "${state.liveItems.size} file(s) • " +
                formatBytes(state.totalBytes),
            expandLabel = "Show Vault options",
            collapseLabel = "Hide Vault options",
            slimActions = {
                if (!showTrash) {
                    TextButton(onClick = { openMediaPicker() }) {
                        Text("+ Add")
                    }
                }
                TextButton(onClick = {
                    if (state.busy) {
                        confirmBusyLock = true
                    } else {
                        vault.lock()
                        onExit()
                    }
                }) { Text("Lock") }
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VaultBackButton(
                    if (showTrash) "Back to Vault" else "Back",
                ) { goBack() }
                Text(
                    "${state.liveItems.size} file(s) • " +
                        formatBytes(state.totalBytes) +
                        if (showTrash) {
                            " • Trash deletes itself after 30 days"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    vault.touch()
                    showTrash = !showTrash
                    selected = emptySet()
                }) {
                    Text(
                        if (showTrash) {
                            "Vault"
                        } else {
                            "Trash (${state.trashedItems.size})"
                        },
                    )
                }
                TextButton(onClick = {
                    vault.touch(); showSettings = true
                }) { Text("Settings") }
                TextButton(onClick = {
                    if (state.busy) {
                        confirmBusyLock = true
                    } else {
                        vault.lock()
                        onExit()
                    }
                }) { Text("Lock & exit") }
            }
            if (state.busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Text(
                        "  Working…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (state.message != null) {
                Text(
                    state.message,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!showTrash) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { openMediaPicker() }) {
                        Text("Add photos/videos")
                    }
                    OutlinedButton(
                        onClick = {
                            vault.touch(); showDocumentPicker = true
                        },
                    ) { Text("Add documents") }
                    OutlinedButton(onClick = {
                        vault.touch()
                        showSettings = true
                    }) { Text("Recovery Key") }
                    TextButton(onClick = {
                        vault.touch()
                        showAlbumField = !showAlbumField
                    }) {
                        Text(
                            if (albumName.isBlank()) {
                                "Album…"
                            } else {
                                "Album: $albumName"
                            },
                        )
                    }
                }
                if (showAlbumField) {
                    OutlinedTextField(
                        value = albumName,
                        onValueChange = { albumName = it },
                        label = {
                            Text("Album for new imports (optional)")
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        TabRow(selectedTabIndex = kindTab) {
            listOf("Photos", "Videos", "Documents").forEachIndexed { index, title ->
                Tab(
                    selected = kindTab == index,
                    onClick = { vault.touch(); kindTab = index },
                    text = { Text(title) },
                )
            }
        }
        if (albums.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = albumFilter == null,
                    onClick = { albumFilter = null },
                    label = { Text("All albums") },
                )
                albums.forEach { album ->
                    FilterChip(
                        selected = albumFilter == album,
                        onClick = {
                            albumFilter = if (albumFilter == album) null else album
                        },
                        label = { Text(album) },
                    )
                }
            }
        }

        if (selectedRecords.isNotEmpty()) {
            val pendingSelected = selectedRecords.filter {
                it.messageId == 0L && it.parts.isEmpty()
            }
            SelectionToolbar(
                title = "${selectedRecords.size} selected",
                collapseSignal = vaultGridState.isScrollInProgress,
                primary = buildList {
                    add(
                        SelectionAction(
                            label = "Select all",
                            icon = SelectAllSelectionIcon,
                            onClick = {
                                selected = visible.map { it.itemId }.toSet()
                            },
                        ),
                    )
                    if (!showTrash) {
                        add(
                            SelectionAction(
                                label = "Move out",
                                icon = Icons.Filled.ExitToApp,
                                onClick = {
                                    vault.touch()
                                    selectedRecords.forEach {
                                        vault.exportItem(
                                            it, removeFromVault = true,
                                        )
                                    }
                                    selected = emptySet()
                                },
                            ),
                        )
                        add(
                            SelectionAction(
                                label = "Trash",
                                icon = Icons.Filled.Delete,
                                destructive = true,
                                onClick = {
                                    vault.touch()
                                    vault.setTrashed(selectedRecords, true)
                                    selected = emptySet()
                                },
                            ),
                        )
                    } else {
                        add(
                            SelectionAction(
                                label = "Restore",
                                icon = RestoreSelectionIcon,
                                onClick = {
                                    vault.setTrashed(selectedRecords, false)
                                    selected = emptySet()
                                },
                            ),
                        )
                        add(
                            SelectionAction(
                                label = "Delete permanently",
                                icon = Icons.Filled.Delete,
                                destructive = true,
                                onClick = {
                                    confirmDelete = selectedRecords
                                },
                            ),
                        )
                    }
                    add(
                        SelectionAction(
                            label = "Clear selection",
                            icon = Icons.Filled.Close,
                            onClick = { selected = emptySet() },
                        ),
                    )
                },
                more = buildList {
                    if (!showTrash) {
                        add(
                            SelectionAction(
                                label = "Export copy",
                                icon = CopySelectionIcon,
                                onClick = {
                                    selectedRecords.forEach {
                                        vault.exportItem(
                                            it, removeFromVault = false,
                                        )
                                    }
                                    selected = emptySet()
                                },
                            ),
                        )
                        // Pending items can be deleted directly
                        // (or trashed first, above).
                        if (pendingSelected.isNotEmpty()) {
                            add(
                                SelectionAction(
                                    label = "Delete pending",
                                    icon = Icons.Filled.Delete,
                                    destructive = true,
                                    onClick = {
                                        confirmDelete = pendingSelected
                                    },
                                ),
                            )
                        }
                    }
                    add(
                        SelectionAction(
                            label = "Rename/album",
                            icon = Icons.Filled.Edit,
                            enabled = selectedRecords.size == 1,
                            onClick = {
                                renaming = selectedRecords.first()
                            },
                        ),
                    )
                },
            )
        }

        if (visible.isEmpty()) {
            Text(
                when {
                    showTrash -> "Vault Trash is empty."
                    kindTab == 0 -> "No photos in the Vault yet."
                    kindTab == 1 -> "No videos in the Vault yet."
                    else -> "No documents in the Vault yet."
                },
                modifier = Modifier.padding(16.dp),
            )
        } else {
Box(Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = vaultGridState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(visible, key = { it.itemId }) { record ->
                    VaultGridCell(
                        viewModel = viewModel,
                        record = record,
                        selected = record.itemId in selected,
                        onTap = {
                            vault.touch()
                            if (selected.isNotEmpty()) {
                                selected = if (record.itemId in selected) {
                                    selected - record.itemId
                                } else {
                                    selected + record.itemId
                                }
                            } else {
                                viewing = record
                            }
                        },
                        onLongPress = {
                            vault.touch()
                            selected = selected + record.itemId
                        },
                    )
                }
            }
    FastScrollThumb(vaultGridState) { index ->
                    visible.getOrNull(index)?.meta?.name ?: ""
                }
}
        }
    }

    if (confirmBusyLock) {
        AlertDialog(
            onDismissRequest = { confirmBusyLock = false },
            title = { Text("Vault transfer is running") },
            text = {
                Text(
                    "Locking now stops the remaining files in " +
                        "this batch. Files already moved stay in " +
                        "the Vault; their originals are not " +
                        "deleted. Lock anyway?",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmBusyLock = false
                    vault.lock()
                    onExit()
                }) { Text("Lock anyway") }
            },
            dismissButton = {
                TextButton(onClick = { confirmBusyLock = false }) {
                    Text("Keep transferring")
                }
            },
        )
    }
    if (showMediaPicker) {
        MediaPickerDialog(
            viewModel = viewModel,
            destinationFolderName = "Vault",
            onDismiss = { vault.touch(); showMediaPicker = false },
            onUpload = { uris ->
                showMediaPicker = false
                vault.touch()
                if (uris.isNotEmpty()) {
                    if (!vault.isUnlocked) {
                        viewModel.showNotice(
                            "Vault locked while picking — unlock " +
                                "and try again. Nothing was moved.",
                        )
                    } else {
                        runCatching {
                            vault.importUris(uris, albumName.trim())
                        }.onFailure { e ->
                            Diagnostics.log(
                                "vault",
                                "media import failed to start: " +
                                    "${e.javaClass.simpleName}: " +
                                    "${e.message}",
                            )
                            viewModel.showNotice(
                                "The Vault import could not " +
                                    "start. Nothing was moved; " +
                                    "try again.",
                            )
                        }
                    }
                }
            },
            onChooseFiles = {
                // Media picker stays open underneath: cancelling
                // documents returns to it, marked items intact.
                vault.touch()
                showDocumentPicker = true
            },
        )
    }
    if (showDocumentPicker) {
        InAppFilePickerDialog(
            title = "Add documents to Vault",
            confirmLabel = "Move into Vault",
            externalNotice = phonePickerNotice,
            onDismiss = {
                vault.touch()
                showDocumentPicker = false
                pendingVaultLocalFiles = emptyList()
                phonePickerNotice = null
            },
            onPicked = { files ->
                showDocumentPicker = false
                pendingVaultLocalFiles = emptyList()
                phonePickerNotice = null
                vault.touch()
                if (files.isNotEmpty()) {
                    if (!vault.isUnlocked) {
                        viewModel.showNotice(
                            "Vault locked while picking — unlock " +
                                "and try again. Nothing was moved.",
                        )
                    } else {
                        runCatching {
                            vault.importLocalFiles(files, albumName.trim())
                        }.onFailure { e ->
                            Diagnostics.log(
                                "vault",
                                "document import failed to start: " +
                                    "${e.javaClass.simpleName}: " +
                                    "${e.message}",
                            )
                            viewModel.showNotice(
                                "The Vault import could not " +
                                    "start. Nothing was moved; " +
                                    "try again.",
                            )
                        }
                    }
                }
            },
            onUseSystemPicker = { tickedFiles ->
                // Sheet stays open underneath the phone picker:
                // cancelling returns with the selection intact.
                pendingVaultLocalFiles = tickedFiles
                phonePickerNotice = null
                launchDocumentPicker()
            },
            onLeaveForSettings = { vault.beginExternalFlow() },
        )
    }
    if (viewing != null) {
        VaultViewer(
            viewModel, viewing!!,
            records = visible,
            onNavigate = { viewing = it },
            allowScreenshots = vault.allowScreenshots(state.kind),
        ) { viewing = null }
    }
    if (renaming != null) {
        var name by remember(renaming) { mutableStateOf(renaming!!.meta.name) }
        var album by remember(renaming) { mutableStateOf(renaming!!.meta.album) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename / album") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") })
                    OutlinedTextField(album, { album = it }, label = { Text("Album") })
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank(),
                    onClick = {
                    vault.rename(renaming!!, name.trim(), album.trim())
                    renaming = null
                    selected = emptySet()
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renaming = null }) { Text("Cancel") }
            },
        )
    }
    if (confirmDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete permanently?") },
            text = {
                Text(
                    "${confirmDelete!!.size} Vault file(s) will be " +
                        "deleted from Telegram forever. This cannot be undone.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    vault.deletePermanently(confirmDelete!!)
                    confirmDelete = null
                    selected = emptySet()
                }) { Text("Delete forever") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }
    if (showSettings) {
        VaultSettings(
            viewModel, state,
            onScreenshotSettingChanged = onScreenshotSettingChanged,
        ) { showSettings = false }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VaultGridCell(
    viewModel: AppViewModel,
    record: VaultItemRecord,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
    val thumb by produceState<Bitmap?>(null, record.itemId) {
        value = viewModel.vault.thumbnail(record)
    }
    val pending = record.messageId == 0L && record.parts.isEmpty()
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onTap, onLongClick = onLongPress),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!.asImageBitmap(),
                        contentDescription = record.meta.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        when (kind) {
                            MediaKind.Photo -> "Photo"
                            MediaKind.Video -> "Video"
                            MediaKind.File ->
                                record.meta.name.substringAfterLast(".", "file")
                                    .uppercase().take(5)
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                if (selected) {
                    Text(
                        "✓",
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Column(Modifier.padding(8.dp)) {
                Text(
                    record.meta.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                )
                Text(
                    buildString {
                        append(formatBytes(record.meta.sizeBytes))
                        if (record.meta.durationSeconds > 0) {
                            append(" • ${record.meta.durationSeconds}s")
                        }
                        if (pending) append(" • pending")
                        if (record.trashedAtMs > 0) {
                            val daysLeft = 30 - ((System.currentTimeMillis() -
                                record.trashedAtMs) / 86_400_000L).toInt()
                            append(" • $daysLeft days left")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
                if (pending) {
                    TextButton(onClick = { viewModel.vault.resumePending(record) }) {
                        Text("Resume upload")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VaultViewer(
    viewModel: AppViewModel,
    record: VaultItemRecord,
    records: List<VaultItemRecord> = listOf(record),
    onNavigate: (VaultItemRecord) -> Unit = {},
    allowScreenshots: Boolean = false,
    onDismiss: () -> Unit,
) {
    val vault = viewModel.vault
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
    var error by remember { mutableStateOf<String?>(null) }
    var opening by remember { mutableStateOf(false) }
    val pending = record.messageId == 0L && record.parts.isEmpty()
    LaunchedEffect(record.itemId) { vault.touch() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = if (allowScreenshots) {
                SecureFlagPolicy.SecureOff
            } else {
                SecureFlagPolicy.SecureOn
            },
        ),
    ) {
        Card(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(0.dp),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VaultBackButton("Back", onDismiss)
                    Text(
                        record.meta.name,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val recordIndex = records.indexOfFirst {
                        it.itemId == record.itemId
                    }
                    if (records.size > 1 && recordIndex >= 0) {
                        TextButton(
                            onClick = {
                                vault.touch()
                                onNavigate(records[recordIndex - 1])
                            },
                            enabled = recordIndex > 0,
                        ) { Text("⏮") }
                        Text(
                            "${recordIndex + 1} / ${records.size}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(
                            onClick = {
                                vault.touch()
                                onNavigate(records[recordIndex + 1])
                            },
                            enabled = recordIndex < records.size - 1,
                        ) { Text("⏭") }
                    }
                }
                Text(
                    "${formatBytes(record.meta.sizeBytes)} • " +
                        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                            .format(Date(record.meta.createdAtMs)) +
                        if (record.meta.album.isNotBlank()) {
                            " • ${record.meta.album}"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (pending) {
                    Text(
                        "This file is still uploading to the Vault. " +
                            "Resume the upload, or trash/delete it " +
                            "from the Vault list.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = {
                        vault.touch()
                        vault.resumePending(record)
                        onDismiss()
                    }) { Text("Resume upload") }
                }
                if (!pending) when (kind) {
                    MediaKind.Photo -> {
                        val bitmap by produceState<Bitmap?>(null, record.itemId) {
                            value = vault.decryptPhotoBitmap(record)
                            if (value == null) error = "Could not decrypt photo."
                        }
                        if (bitmap != null) {
                            Box(Modifier.weight(1f)) {
                                ZoomableImage(
                                    bitmap!!, record.meta.name, {}, {},
                                )
                            }
                        } else if (error == null) {
                            CircularProgressIndicator()
                            Text(
                                "Downloading encrypted file and decrypting…",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    MediaKind.Video -> VaultVideoPlayer(viewModel, record) {
                        error = it
                    }
                    MediaKind.File -> {
                        if (isAudioFile(record.meta.name, record.meta.mimeType) ||
                            isPdfFile(record.meta.name, record.meta.mimeType)
                        ) {
                            var tempFile by remember(record.itemId) {
                                mutableStateOf<java.io.File?>(null)
                            }
                            LaunchedEffect(record.itemId) {
                                vault.touch()
                                tempFile = vault.decryptToTemp(record)
                                if (tempFile == null) {
                                    error = "Could not decrypt file."
                                }
                            }
                            val temp = tempFile
                            if (temp != null) {
                                Box(Modifier.weight(1f)) {
                                    LocalMediaPage(
                                        file = temp,
                                        isCurrent = true,
                                        onTap = {},
                                        onZoomedChange = {},
                                    )
                                }
                            } else if (error == null) {
                                CircularProgressIndicator()
                                Text(
                                    "Decrypting…",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        } else {
                        Text(
                            "Documents open in another app after " +
                                "decrypting to a temporary file (deleted " +
                                "when the Vault locks). The other app " +
                                "may keep its own copy.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            enabled = !opening,
                            onClick = {
                                opening = true
                                scope.launch {
                                    val file = vault.decryptToTemp(record)
                                    opening = false
                                    if (file == null) {
                                        error = "Could not decrypt file."
                                    } else {
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.fileprovider",
                                                file,
                                            )
                                            val intent = Intent(Intent.ACTION_VIEW)
                                                .setDataAndType(uri, record.meta.mimeType)
                                                .addFlags(
                                                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                                                )
                                            vault.beginExternalFlow()
                                            context.startActivity(
                                                Intent.createChooser(
                                                    intent, "Open with",
                                                ),
                                            )
                                        }.onFailure {
                                            vault.failExternalFlow()
                                            error = "No app can open this file."
                                        }
                                    }
                                }
                            },
                        ) { Text(if (opening) "Decrypting…" else "Open document") }
                        }
                    }
                }
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error)
                }
                if (record.trashedAtMs > 0) {
                    Text(
                        "In Vault Trash — restore it from the Trash " +
                            "list to move or export it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (record.trashedAtMs > 0) {
                        TextButton(onClick = {
                            vault.touch()
                            vault.setTrashed(listOf(record), false)
                            onDismiss()
                        }) { Text("Restore") }
                        TextButton(onClick = {
                            vault.touch()
                            vault.deletePermanently(listOf(record))
                            onDismiss()
                        }) {
                            Text(
                                "Delete permanently",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    if (record.trashedAtMs == 0L && !pending) {
                        TextButton(onClick = {
                            vault.touch()
                            vault.exportItem(record, removeFromVault = true)
                            onDismiss()
                        }) { Text("Move out") }
                        TextButton(onClick = {
                            vault.touch()
                            vault.exportItem(record, removeFromVault = false)
                        }) { Text("Export copy") }
                    }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
            }
        }
    }
}

/** ExoPlayer reading decrypted bytes chunk-by-chunk; no plain file. */
@UnstableApi
private class VaultDecryptDataSource(
    private val decryptor: VaultDecryptor,
) : BaseDataSource(false) {
    private var position = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            (decryptor.length - position).coerceAtLeast(0)
        }
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = minOf(length.toLong(), remaining).toInt()
        val read = try {
            decryptor.readAt(position, buffer, offset, wanted)
        } catch (e: Exception) {
            throw IOException("Decrypt failed", e)
        }
        if (read <= 0) return C.RESULT_END_OF_INPUT
        position += read
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri = Uri.parse("televault://vault-video")
    override fun close() {
        transferEnded()
    }
}

@OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun VaultVideoPlayer(
    viewModel: AppViewModel,
    record: VaultItemRecord,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    var decryptor by remember(record.itemId) {
        mutableStateOf<VaultDecryptor?>(null)
    }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(record.itemId) {
        viewModel.vault.touch()
        decryptor = viewModel.vault.openDecryptor(record)
        if (decryptor == null) {
            failed = true
            onError("Could not download/decrypt video.")
        }
    }
    DisposableEffect(record.itemId) {
        onDispose { decryptor?.close() }
    }
    if (decryptor == null) {
        if (!failed) {
            CircularProgressIndicator()
            Text(
                "Downloading encrypted video… playback decrypts " +
                    "as it plays, no plain file is saved.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        return
    }
    val player = remember(record.itemId, decryptor) {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        ExoPlayer.Builder(context, renderersFactory).build().apply {
            val factory = ProgressiveMediaSource.Factory {
                VaultDecryptDataSource(decryptor!!)
            }
            setMediaSource(
                factory.createMediaSource(
                    MediaItem.fromUri("televault://vault-video"),
                ),
            )
            playWhenReady = true
            prepare()
        }
    }
    // Watching a video is activity: keep the auto-lock timer fed
    // while it is actually playing.
    LaunchedEffect(player) {
        while (true) {
            delay(20_000)
            if (player.isPlaying) viewModel.vault.touch()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(
                playerError: androidx.media3.common.PlaybackException,
            ) {
                onError("Video playback failed (${playerError.errorCodeName}).")
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
            decryptor?.close()
        }
    }
    AndroidView(
        factory = { ctx ->
            (android.view.LayoutInflater.from(ctx).inflate(
                app.televault.R.layout.player_texture, null,
            ) as PlayerView).apply { this.player = player }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VaultSettings(
    viewModel: AppViewModel,
    state: VaultState.Unlocked,
    onScreenshotSettingChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val vault = viewModel.vault
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var newPin by remember { mutableStateOf("") }
    var currentPin by remember { mutableStateOf("") }
    var recoveryPin by remember { mutableStateOf("") }
    var confirmRegenerate by remember { mutableStateOf(false) }
    var regenerating by remember { mutableStateOf(false) }
    var settingsBusy by remember { mutableStateOf(false) }
    var decoyPin by remember { mutableStateOf("") }
    var intruder by remember { mutableStateOf(vault.intruderEnabled) }
    var showIntruders by remember { mutableStateOf(false) }
    var autoLock by remember { mutableStateOf(vault.autoLockMinutes) }
    // This Vault kind's own setting only: in the decoy this reads
    // the decoy's value (default blocked), never the real Vault's.
    var allowScreenshots by remember(state.kind) {
        mutableStateOf(vault.allowScreenshots(state.kind))
    }

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        vault.endExternalFlow()
        if (granted) {
            vault.intruderEnabled = true
            intruder = true
        } else {
            message = "Camera permission denied; intruder selfie stays off."
        }
    }

    AlertDialog(
        // Match the dialog window to the toggle right away: a
        // dialog created under FLAG_SECURE keeps it until it is
        // recreated, so flipping the switch would otherwise look
        // like it did nothing until Settings was reopened.
        properties = DialogProperties(
            securePolicy = if (allowScreenshots) {
                SecureFlagPolicy.SecureOff
            } else {
                SecureFlagPolicy.SecureOn
            },
        ),
        onDismissRequest = { if (!regenerating) onDismiss() },
        title = { Text("Vault settings") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (message != null) Text(message!!)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                    Text(
                        "Recovery Key",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "The Recovery Key opens this Vault if you forget " +
                            "the PIN (unlock screen: \"Forgot PIN? Use " +
                            "Recovery Key\"). The current key cannot be " +
                            "shown again — it is not stored anywhere. If " +
                            "you never saved it or lost it, create a new " +
                            "one here: enter your current PIN, and the " +
                            "old key stops working immediately. If you " +
                            "unlocked with the Recovery Key and forgot " +
                            "the PIN, change the PIN below first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = recoveryPin,
                        onValueChange = {
                            recoveryPin = it.filter(Char::isDigit).take(12)
                        },
                        label = { Text("Current PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                        ),
                    )
                    OutlinedButton(
                        enabled = recoveryPin.length >= 4 && !regenerating,
                        onClick = { confirmRegenerate = true },
                    ) {
                        Text(
                            if (regenerating) {
                                "Creating Recovery Key…"
                            } else {
                                "Create new Recovery Key"
                            },
                        )
                    }
                    if (regenerating) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                "Creating your Recovery Key — this " +
                                    "can take a few seconds. Keep " +
                                    "the app open; the code will " +
                                    "appear here.",
                                style =
                                    MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    }
                }

                SectionLabel("SECURITY · AUTO-LOCK")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(-1, 1, 5, 15, 0).forEach { minutes ->
                        FilterChip(
                            selected = autoLock == minutes,
                            onClick = {
                                autoLock = minutes
                                vault.autoLockMinutes = minutes
                            },
                            label = {
                                Text(
                                    when {
                                        minutes < 0 -> "Immediately"
                                        minutes == 0 -> "Never (idle)"
                                        else -> "$minutes min"
                                    },
                                )
                            },
                        )
                    }
                }
                Text(
                    "Immediately locks as soon as you leave the " +
                        "Vault or the app goes to the " +
                        "background (an open file picker does not " +
                        "lock it). Other choices lock after that " +
                        "idle time, and the Vault always locks when " +
                        "the app goes to the background.",
                    style = MaterialTheme.typography.bodySmall,
                )

                SectionLabel("SECURITY · SCREENSHOTS")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = allowScreenshots,
                        onCheckedChange = { checked ->
                            vault.touch()
                            allowScreenshots = checked
                            vault.setAllowScreenshots(state.kind, checked)
                            // Apply to the Vault window immediately.
                            onScreenshotSettingChanged()
                        },
                    )
                    Text(
                        "  Allow screenshots in this Vault",
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    if (allowScreenshots) {
                        "Screenshots and screen recording are allowed " +
                            "while this Vault is open. The PIN, " +
                            "unlock and Recovery Key screens stay " +
                            "blocked always."
                    } else {
                        "Screenshots are blocked in the Vault " +
                            "(default). Turn this on only if you " +
                            "need to capture this Vault's screens."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )

                SectionLabel("SECURITY · FINGERPRINT")
                if (state.isDecoy && vault.biometricEnabled()) {
                    Text(
                        "Fingerprint unlock tries the real Vault " +
                            "first; the decoy fingerprint is tried " +
                            "only if the real one fails.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (vault.biometricEnabled(state.kind)) {
                    OutlinedButton(onClick = {
                        vault.disableBiometric()
                        message = "Fingerprint unlock is off."
                    }) { Text("Turn fingerprint unlock off") }
                } else {
                    OutlinedButton(onClick = {
                        val activity = context as? FragmentActivity
                        val can = BiometricManager.from(context)
                            .canAuthenticate(
                                BiometricManager.Authenticators.BIOMETRIC_STRONG,
                            )
                        val cipher = vault.biometricEncryptCipher()
                        if (activity == null || cipher == null ||
                            can != BiometricManager.BIOMETRIC_SUCCESS
                        ) {
                            message = "Fingerprint is not available on this phone."
                            return@OutlinedButton
                        }
                        val prompt = BiometricPrompt(
                            activity,
                            ContextCompat.getMainExecutor(context),
                            object : BiometricPrompt.AuthenticationCallback() {
                                override fun onAuthenticationSucceeded(
                                    result: BiometricPrompt.AuthenticationResult,
                                ) {
                                    vault.endExternalFlow()
                                    val authed = result.cryptoObject?.cipher
                                    message = if (authed != null &&
                                        vault.storeBiometricWrap(authed)
                                    ) {
                                        "Fingerprint unlock is on."
                                    } else {
                                        "Could not enable fingerprint unlock."
                                    }
                                }

                                override fun onAuthenticationError(
                                    errorCode: Int,
                                    errString: CharSequence,
                                ) {
                                    vault.endExternalFlow()
                                }
                            },
                        )
                        vault.beginExternalFlow()
                        runCatching {
                            prompt.authenticate(
                                BiometricPrompt.PromptInfo.Builder()
                                    .setTitle("Enable fingerprint unlock")
                                    .setAllowedAuthenticators(
                                        BiometricManager.Authenticators
                                            .BIOMETRIC_STRONG,
                                    )
                                    .setNegativeButtonText("Cancel")
                                    .build(),
                                BiometricPrompt.CryptoObject(cipher),
                            )
                        }.onFailure { e ->
                            vault.failExternalFlow()
                            Diagnostics.log(
                                "vault",
                                "biometric enable prompt failed: " +
                                    "${e.javaClass.simpleName}: " +
                                    "${e.message}",
                            )
                            message = "Fingerprint prompt could not open."
                        }
                    }) { Text("Turn fingerprint unlock on") }
                }

                Text("Change PIN", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Enter your current PIN first (not needed if you " +
                        "unlocked with the Recovery Key).",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = currentPin,
                    onValueChange = {
                        currentPin = it.filter(Char::isDigit).take(12)
                    },
                    label = { Text("Current PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                    ),
                )
                OutlinedTextField(
                    value = newPin,
                    onValueChange = { newPin = it.filter(Char::isDigit).take(12) },
                    label = { Text("New PIN (6+ digits recommended)") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                    ),
                )
                OutlinedButton(
                    enabled = newPin.length >= 4 && !settingsBusy,
                    onClick = {
                        settingsBusy = true
                        scope.launch {
                            runCatching { vault.changePin(currentPin, newPin) }
                                .onSuccess {
                                    message = "PIN changed."
                                    newPin = ""
                                    currentPin = ""
                                }
                                .onFailure {
                                    message = "PIN change failed: ${it.message}"
                                }
                            settingsBusy = false
                        }
                    },
                ) { Text(if (settingsBusy) "Working…" else "Change PIN") }

                if (!state.isDecoy) {
                    Text("Decoy Vault", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "A second PIN that opens a separate empty " +
                            "Vault. Someone forcing you to unlock sees " +
                            "only what you put there.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = decoyPin,
                        onValueChange = {
                            decoyPin = it.filter(Char::isDigit).take(12)
                        },
                        label = { Text("Decoy PIN (6+ digits recommended)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                        ),
                    )
                    OutlinedButton(
                        enabled = decoyPin.length >= 4 && !settingsBusy,
                        onClick = {
                            settingsBusy = true
                            scope.launch {
                                runCatching { vault.setupDecoy(decoyPin) }
                                    .onSuccess {
                                        message = "Decoy Vault created."
                                        decoyPin = ""
                                    }
                                    .onFailure {
                                        message = "Decoy failed: ${it.message}"
                                    }
                                settingsBusy = false
                            }
                        },
                    ) { Text("Create decoy Vault") }

                    Text(
                        "Intruder selfie",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = intruder,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    vault.beginExternalFlow()
                                    runCatching {
                                        cameraPermission.launch(
                                            Manifest.permission.CAMERA,
                                        )
                                    }.onFailure { e ->
                                        vault.failExternalFlow()
                                        Diagnostics.log(
                                            "vault",
                                            "camera permission launch " +
                                                "failed: " +
                                                "${e.javaClass.simpleName}: " +
                                                "${e.message}",
                                        )
                                        message = "Camera permission " +
                                            "could not be requested; " +
                                            "intruder selfie stays off."
                                    }
                                } else {
                                    vault.intruderEnabled = false
                                    intruder = false
                                }
                            },
                        )
                        Text(
                            "Front photo after 3 wrong PINs " +
                                "(Android may show the camera indicator)",
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { showIntruders = true }) {
                            Text("View intruder photos")
                        }
                        OutlinedButton(onClick = {
                            vault.deleteIntruderPhotos()
                            message = "Intruder photos deleted."
                        }) { Text("Delete them") }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("← Back") }
        },
    )

    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("Create new Recovery Key?") },
            text = {
                Text(
                    "A new Recovery Key will be shown once and must " +
                        "be saved. Your old Recovery Key will stop " +
                        "working immediately.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmRegenerate = false
                    regenerating = true
                    scope.launch {
                        runCatching {
                            vault.regenerateRecoveryKey(recoveryPin)
                        }.onSuccess {
                            // New key shows in the mandatory save
                            // dialog over the Vault (pendingRecoveryKey).
                            message = "New Recovery Key created — " +
                                "save it in the dialog."
                            recoveryPin = ""
                        }.onFailure {
                            message = "Could not create Recovery " +
                                "Key: ${it.message}"
                        }
                        regenerating = false
                    }
                }) { Text("Create new key") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showIntruders) {
        // File IO + decrypt off the main thread (was ANR-prone).
        val photos by produceState<List<Pair<Long, Bitmap>>?>(null) {
            value = withContext(Dispatchers.IO) { vault.intruderPhotos() }
        }
        AlertDialog(
            onDismissRequest = { showIntruders = false },
            title = { Text("Intruder photos") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (photos == null) {
                        CircularProgressIndicator()
                    } else if (photos!!.isEmpty()) {
                        Text("No intruder photos.")
                    }
                    photos?.forEach { (at, bitmap) ->
                        Text(
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                                .format(Date(at)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Intruder photo",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showIntruders = false }) { Text("Close") }
            },
            dismissButton = {
                TextButton(onClick = { showIntruders = false }) {
                    Text("← Back")
                }
            },
        )
    }
}
