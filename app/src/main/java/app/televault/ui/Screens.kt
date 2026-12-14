package app.televault.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.televault.core.Diagnostics
import app.televault.core.formatBytes
import app.televault.core.formatSpeed
import app.televault.td.AuthState
import app.televault.td.TransferPhase

@Composable
fun TeleVaultApp(viewModel: AppViewModel) {
    MaterialTheme {
        val hasCredentials by viewModel.hasCredentials.collectAsState()
        val authState by viewModel.repository.authState.collectAsState()
        val fatalError by viewModel.repository.fatalError.collectAsState()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("TeleVault", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Phase 0 test build — login, private channel, upload/download proof.",
                style = MaterialTheme.typography.bodyMedium,
            )

            if (fatalError != null) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Problem", style = MaterialTheme.typography.titleMedium)
                        Text(fatalError!!)
                    }
                }
            }

            when {
                !hasCredentials -> SetupScreen(viewModel)
                else -> when (val state = authState) {
                    AuthState.Starting, AuthState.WaitTdlibParameters ->
                        StatusCard("Starting Telegram engine…")
                    AuthState.WaitPhoneNumber -> PhoneScreen(viewModel)
                    is AuthState.WaitCode -> CodeScreen(viewModel, state)
                    is AuthState.WaitPassword -> PasswordScreen(viewModel, state)
                    is AuthState.Unsupported -> StatusCard(state.description)
                    AuthState.Ready -> HomeScreen(viewModel)
                    AuthState.LoggingOut -> StatusCard("Logging out…")
                    AuthState.Closing -> StatusCard("Closing…")
                    AuthState.Closed -> ClosedScreen(viewModel)
                }
            }

            DiagnosticsCard()
        }
    }
}

@Composable
private fun StatusCard(text: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(12.dp))
    }
}

@Composable
private fun SetupScreen(viewModel: AppViewModel) {
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    val error by viewModel.setupError.collectAsState()

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Step 1: Your Telegram API keys", style = MaterialTheme.typography.titleMedium)
            Text(
                "Get your own api_id and api_hash from my.telegram.org " +
                    "(API development tools). They are stored encrypted on this phone only, " +
                    "never sent anywhere except Telegram itself.",
            )
            OutlinedTextField(
                value = apiId,
                onValueChange = { apiId = it },
                label = { Text("api_id (number)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiHash,
                onValueChange = { apiHash = it },
                label = { Text("api_hash (32 characters)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                Text(error!!, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { viewModel.saveCredentials(apiId, apiHash) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save and continue") }
        }
    }
}

@Composable
private fun PhoneScreen(viewModel: AppViewModel) {
    var phone by remember { mutableStateOf("+880") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Step 2: Log in to Telegram", style = MaterialTheme.typography.titleMedium)
            Text("Use your own Telegram account. Full international format:")
            OutlinedTextField(
                value = phone,
                onValueChange = { phone = it },
                label = { Text("Phone number") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitPhoneNumber(phone) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Send code") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun CodeScreen(viewModel: AppViewModel, state: AuthState.WaitCode) {
    var code by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Enter the code", style = MaterialTheme.typography.titleMedium)
            Text("${state.codeType} for ${state.phoneMasked}.")
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter { ch -> ch.isDigit() } },
                label = { Text("Login code") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitCode(code) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Log in") }
            OutlinedButton(
                onClick = { viewModel.repository.resendCode() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Resend code") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun PasswordScreen(viewModel: AppViewModel, state: AuthState.WaitPassword) {
    var password by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Two-step verification", style = MaterialTheme.typography.titleMedium)
            if (state.hint.isNotBlank()) Text("Hint: ${state.hint}")
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("2FA password") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitPassword(password) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Continue") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ClosedScreen(viewModel: AppViewModel) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Logged out", style = MaterialTheme.typography.titleMedium)
            Text("Session closed. Log in again with the same API keys, or reset setup.")
            Button(
                onClick = { viewModel.restartClient() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Log in again") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ResetButton(viewModel: AppViewModel) {
    OutlinedButton(
        onClick = { viewModel.resetSetup() },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Reset setup (wrong api keys?)") }
}

@Composable
private fun HomeScreen(viewModel: AppViewModel) {
    val me by viewModel.repository.me.collectAsState()
    val connection by viewModel.repository.connection.collectAsState()
    val testChat by viewModel.repository.testChat.collectAsState()
    val transfer by viewModel.repository.transfer.collectAsState()
    val lastUpload by viewModel.repository.lastUpload.collectAsState()
    val preparing by viewModel.preparing.collectAsState()

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) viewModel.onFilePicked(uri) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Logged in", style = MaterialTheme.typography.titleMedium)
            Text("Account: ${me?.displayName ?: "…"}${if (me?.isPremium == true) " (Premium)" else ""}")
            Text("Connection: $connection")
            Text(
                "Test channel: " + (testChat?.let { "${it.title} (id ${it.chatId})" }
                    ?: "creating / finding…"),
            )
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Upload / download test", style = MaterialTheme.typography.titleMedium)
            Text(
                "Pick any file (try a big video later). It uploads as a document " +
                    "(original quality) to your private test channel.",
            )
            Button(
                onClick = { picker.launch(arrayOf("*/*")) },
                enabled = testChat != null && !preparing &&
                    transfer.phase !in listOf(
                        TransferPhase.Uploading, TransferPhase.Sending,
                        TransferPhase.RateLimited,
                        TransferPhase.Downloading, TransferPhase.Verifying,
                    ),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (preparing) "Preparing file…" else "Pick a file to upload") }

            if (transfer.phase != TransferPhase.Idle) {
                Text("${transfer.fileName} — ${transfer.phase}")
                LinearProgressIndicator(
                    progress = { transfer.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "${formatBytes(transfer.doneBytes)} / ${formatBytes(transfer.totalBytes)}" +
                        "  •  ${formatSpeed(transfer.speedBps)}",
                )
                if (transfer.message.isNotBlank()) Text(transfer.message)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (transfer.phase == TransferPhase.Uploading) {
                        OutlinedButton(onClick = { viewModel.repository.pauseUpload() }) {
                            Text("Pause")
                        }
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                    if (transfer.phase == TransferPhase.RateLimited) {
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                    if (transfer.phase == TransferPhase.Paused ||
                        transfer.phase == TransferPhase.Failed
                    ) {
                        if (transfer.phase == TransferPhase.Paused || transfer.retryableUpload) {
                            Button(onClick = { viewModel.repository.resumeUpload() }) {
                                Text(if (transfer.phase == TransferPhase.Paused) "Resume" else "Retry upload")
                            }
                        }
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                }
            }

            if (lastUpload != null) {
                Button(
                    onClick = { viewModel.repository.downloadAndVerify() },
                    enabled = transfer.phase !in listOf(
                        TransferPhase.Downloading, TransferPhase.Verifying,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Download back and verify SHA-256") }
            }
        }
    }

    OutlinedButton(
        onClick = { viewModel.repository.logOut() },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Log out") }
    ResetButton(viewModel)
}

@Composable
private fun DiagnosticsCard() {
    val lines by Diagnostics.lines.collectAsState()
    val clipboard = LocalClipboardManager.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Diagnostics", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(Diagnostics.asText())) },
                ) { Text("Copy") }
            }
            Text(
                "Safe to screenshot: secrets are hidden automatically.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(2.dp))
            SelectionContainer {
                Text(
                    text = if (lines.isEmpty()) "(no log yet)" else lines.takeLast(60).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}
