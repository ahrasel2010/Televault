package app.televault.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.televault.backup.BackupPermissions
import app.televault.backup.MediaAccess
import app.televault.backup.ScannedMedia
import app.televault.core.Diagnostics
import app.televault.core.documentPickerMimeTypes
import app.televault.core.GalleryLogic
import app.televault.core.MediaKind
import app.televault.core.formatBytes
import app.televault.core.formatSpeed
import app.televault.core.mediaKindOf
import app.televault.data.ApiCredentials
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.td.AuthCodeLogic
import app.televault.td.AuthState
import app.televault.td.TransferPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TeleVaultApp(viewModel: AppViewModel) {
    val context = LocalContext.current
    var themeChoice by remember {
        mutableStateOf(ThemeStore.load(context))
    }
    val onThemeChange: (ThemeChoice) -> Unit = { choice ->
        themeChoice = choice
        ThemeStore.save(context, choice)
    }
    TeleVaultTheme(themeChoice) {
      Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalTeleVaultPalette.current.backgroundBrush),
      ) {
        val hasCredentials by viewModel.hasCredentials.collectAsState()
        val authState by viewModel.repository.authState.collectAsState()
        val fatalError by viewModel.repository.fatalError.collectAsState()
        val authStuck by viewModel.repository.authStuck.collectAsState()
        val switchTargetName by viewModel.repository
            .switchTargetName.collectAsState()
        val localFiles by viewModel.files.collectAsState()
        val localFolders by viewModel.folders.collectAsState()
        val hasLocalIndex = !localFiles.isNullOrEmpty() ||
            !localFolders.isNullOrEmpty()
        // Auth screens are never a dead end: with another account
        // saved, or a local index present, the user can switch
        // account or browse saved files offline instead of being
        // forced through this login (or a destructive reset).
        var offlineOverride by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(authState) {
            if (authState == AuthState.Ready) offlineOverride = false
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The main screens carry their own big titles
            // (Home greeting, Cloud, Tools); the brand header
            // only tops the setup/login screens.
            if (authState != AuthState.Ready && !offlineOverride) Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(
                            LocalTeleVaultPalette.current.heroBrush,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "T",
                        color = LocalTeleVaultPalette.current.heroOn,
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
                Column {
                    Text(
                        "TeleVault",
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Text(
                        "Your files, your Telegram",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (fatalError != null) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Problem", style = MaterialTheme.typography.titleMedium)
                        Text(fatalError!!)
                        if (authStuck) {
                            Button(
                                onClick = {
                                    viewModel.repository.retryConnection()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Retry connection") }
                        }
                    }
                }
            }

            when {
                offlineOverride && hasLocalIndex -> Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StatusCard(
                        "Offline view of your saved files. Log in to " +
                            "upload, download or change anything.",
                    )
                    OutlinedButton(
                        onClick = { offlineOverride = false },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Back to login") }
                    Box(Modifier.weight(1f)) { MainScreen(viewModel, themeChoice, onThemeChange) }
                }
                !hasCredentials -> Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SetupScreen(viewModel)
                    AuthAlternatives(
                        viewModel, hasLocalIndex,
                        onOffline = { offlineOverride = true },
                    )
                    DiagnosticsCard()
                }
                else -> when (val state = authState) {
                    AuthState.Starting, AuthState.WaitTdlibParameters ->
                        if (hasLocalIndex) {
                            // Offline / still connecting: the saved
                            // index, thumbnails and downloaded files
                            // work without any network.
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                StatusCard(
                                    app.televault.td.AuthWatchdogLogic
                                        .connectingText(
                                            switchTargetName, authStuck,
                                        ),
                                )
                                if (authStuck) {
                                    Button(
                                        onClick = {
                                            viewModel.repository
                                                .retryConnection()
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("Retry connection") }
                                }
                                Box(Modifier.weight(1f)) {
                                    MainScreen(viewModel, themeChoice, onThemeChange)
                                }
                            }
                        } else {
                            AuthStatusWithReset(
                                viewModel, "Starting Telegram engine…",
                            )
                        }
                    AuthState.WaitPhoneNumber -> Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PhoneScreen(viewModel)
                        AuthAlternatives(
                            viewModel, hasLocalIndex,
                            onOffline = { offlineOverride = true },
                        )
                    }
                    is AuthState.WaitCode -> Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CodeScreen(viewModel, state)
                        AuthAlternatives(
                            viewModel, hasLocalIndex,
                            onOffline = { offlineOverride = true },
                        )
                    }
                    is AuthState.WaitPassword -> Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PasswordScreen(viewModel, state)
                        AuthAlternatives(
                            viewModel, hasLocalIndex,
                            onOffline = { offlineOverride = true },
                        )
                    }
                    is AuthState.Unsupported -> Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AuthStatusWithReset(viewModel, state.description)
                        AuthAlternatives(
                            viewModel, hasLocalIndex,
                            onOffline = { offlineOverride = true },
                        )
                    }
                    AuthState.Ready -> Box(Modifier.weight(1f)) {
                        MainScreen(viewModel, themeChoice, onThemeChange)
                    }
                    AuthState.LoggingOut ->
                        AuthStatusWithReset(viewModel, "Logging out…")
                    AuthState.Closing ->
                        AuthStatusWithReset(viewModel, "Closing…")
                    AuthState.Closed -> Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ClosedScreen(viewModel)
                        AuthAlternatives(
                            viewModel, hasLocalIndex,
                            onOffline = { offlineOverride = true },
                        )
                    }
                }
            }
        }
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
    var step by remember { mutableStateOf(1) }
    var bangla by remember { mutableStateOf(true) }
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var showHash by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<String?>(null) }
    val error by viewModel.setupError.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // A short name must be unique on my.telegram.org; suggest one with digits.
    val suggestedShortName = remember {
        "televault" + (1000..9999).random().toString()
    }

    fun t(en: String, bn: String): String = if (bangla) bn else en

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    t("Set up TeleVault", "TeleVault সেটআপ"),
                    style = MaterialTheme.typography.titleLarge,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = bangla,
                        onClick = { bangla = true },
                        label = { Text("বাংলা") },
                    )
                    FilterChip(
                        selected = !bangla,
                        onClick = { bangla = false },
                        label = { Text("English") },
                    )
                }
            }
            Text(
                t("Step $step of 3", "ধাপ $step / ৩"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            LinearProgressIndicator(
                progress = { step / 3f },
                modifier = Modifier.fillMaxWidth(),
            )

            when (step) {
                1 -> {
                    Text(
                        t(
                            "TeleVault uses your own Telegram API keys, so your files stay " +
                                "in your account and no shared key can be blocked for everyone.",
                            "TeleVault আপনার নিজের Telegram API key ব্যবহার করে — তাই ফাইল " +
                                "আপনার অ্যাকাউন্টেই থাকে, আর সবার জন্য একটাই key বন্ধ হওয়ার ঝুঁকি নেই।",
                        ),
                    )
                    Text(
                        t(
                            "It takes about 2 minutes, only once. Next, Telegram's website " +
                                "will ask for your phone number and a code, then show your " +
                                "api_id and api_hash.",
                            "মাত্র ২ মিনিট লাগবে, একবারই। পরের ধাপে Telegram-এর ওয়েবসাইটে " +
                                "ফোন নম্বর ও কোড দিয়ে ঢুকলে api_id আর api_hash দেখাবে।",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { step = 2 },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("Start setup", "সেটআপ শুরু করুন")) }
                    OutlinedButton(
                        onClick = { step = 3 },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("I already have my API keys", "আমার API key ইতিমধ্যে আছে")) }
                }

                2 -> {
                    Text(
                        t(
                            "Open my.telegram.org, log in with your phone number, then " +
                                "open \"API development tools\" and create an app with:",
                            "my.telegram.org খুলে ফোন নম্বর দিয়ে লগইন করুন, তারপর " +
                                "\"API development tools\"-এ গিয়ে এই তথ্য দিয়ে অ্যাপ তৈরি করুন:",
                        ),
                    )
                    CopyRow(
                        label = "App title",
                        value = "TeleVault",
                        copiedLabel = t("Copied", "কপি হয়েছে"),
                        isCopied = copied == "TeleVault",
                        onCopy = {
                            clipboard.setText(AnnotatedString("TeleVault"))
                            copied = "TeleVault"
                        },
                    )
                    CopyRow(
                        label = "Short name",
                        value = suggestedShortName,
                        copiedLabel = t("Copied", "কপি হয়েছে"),
                        isCopied = copied == suggestedShortName,
                        onCopy = {
                            clipboard.setText(AnnotatedString(suggestedShortName))
                            copied = suggestedShortName
                        },
                    )
                    Text(
                        t(
                            "Platform: Android. If the short name is taken, change the numbers. " +
                                "Then tap \"Create application\".",
                            "Platform: Android বেছে নিন। Short name নেওয়া থাকলে সংখ্যাগুলো বদলে দিন। " +
                                "তারপর \"Create application\" চাপুন।",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            openError = null
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://my.telegram.org/apps"),
                            )
                            runCatching { context.startActivity(intent) }.onFailure {
                                openError = t(
                                    "Could not open the browser. Please open " +
                                        "https://my.telegram.org/apps yourself.",
                                    "Browser খোলা যায়নি। নিজে https://my.telegram.org/apps খুলুন।",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("Open my.telegram.org", "my.telegram.org খুলুন")) }
                    if (openError != null) {
                        Text(openError!!, color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        t(
                            "⚠ Never share your api_hash with anyone — only paste it in this app. " +
                                "If you lose it, my.telegram.org will show it again.",
                            "⚠ api_hash কাউকে দেবেন না — শুধু এই অ্যাপে বসান। " +
                                "হারিয়ে ফেললে my.telegram.org-এ আবার দেখতে পাবেন।",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { step = 3 },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("I have my api_id and api_hash", "api_id আর api_hash পেয়ে গেছি")) }
                    OutlinedButton(
                        onClick = { step = 1 },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("Back", "পেছনে")) }
                }

                else -> {
                    Text(
                        t(
                            "Paste your keys here. They are stored encrypted on this phone only.",
                            "আপনার key দুটো এখানে paste করুন। এগুলো শুধু এই ফোনেই এনক্রিপ্ট করে থাকবে।",
                        ),
                    )
                    OutlinedTextField(
                        value = apiId,
                        onValueChange = { apiId = ApiCredentials.cleanApiIdInput(it) },
                        label = { Text("api_id (number)") },
                        placeholder = { Text("12345678") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = apiHash,
                        onValueChange = { apiHash = ApiCredentials.cleanApiHashInput(it) },
                        label = { Text("api_hash (32 characters)") },
                        placeholder = { Text("0123456789abcdef…") },
                        visualTransformation = if (showHash) {
                            androidx.compose.ui.text.input.VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            TextButton(onClick = { showHash = !showHash }) {
                                Text(if (showHash) t("Hide", "লুকান") else t("Show", "দেখান"))
                            }
                        },
                        supportingText = {
                            Text(
                                t(
                                    "${apiHash.length}/32 characters",
                                    "${apiHash.length}/৩২ অক্ষর",
                                ),
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) {
                        Text(error!!, color = MaterialTheme.colorScheme.error)
                    }
                    Button(
                        onClick = { viewModel.saveCredentials(apiId, apiHash) },
                        enabled = apiId.isNotEmpty() && apiHash.length == 32,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("Save and log in", "সংরক্ষণ করে লগইন করুন")) }
                    OutlinedButton(
                        onClick = { step = 2 },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(t("Back — I still need my keys", "পেছনে — key এখনো নেওয়া হয়নি")) }
                }
            }
        }
    }
}

@Composable
private fun CopyRow(
    label: String,
    value: String,
    copiedLabel: String,
    isCopied: Boolean,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, fontFamily = FontFamily.Monospace)
        }
        OutlinedButton(onClick = onCopy) {
            Text(if (isCopied) copiedLabel else "Copy")
        }
    }
}

/**
 * Escape hatch on auth/setup screens: switch to another saved
 * account, or browse the saved index offline. Renders nothing when
 * neither is possible.
 */
@Composable
private fun AuthAlternatives(
    viewModel: AppViewModel,
    hasLocalIndex: Boolean,
    onOffline: () -> Unit,
) {
    val accounts by viewModel.accounts.collectAsState()
    val switching by viewModel.repository.switching.collectAsState()
    val authState by viewModel.repository.authState.collectAsState()
    val busy = switching ||
        app.televault.td.AuthWatchdogLogic.isConnecting(authState)
    val others = accounts.filter { !it.isActive && it.hasCredentials }
    if (others.isEmpty() && !hasLocalIndex) return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Other options", style = MaterialTheme.typography.titleMedium)
            others.forEach { account ->
                OutlinedButton(
                    onClick = { viewModel.switchAccount(account.slotId) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (busy) {
                            "Switching…"
                        } else {
                            "Switch to " +
                                account.displayName.ifBlank { "other account" }
                        },
                    )
                }
            }
            if (hasLocalIndex) {
                OutlinedButton(
                    onClick = onOffline,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("View saved files offline") }
            }
        }
    }
}

@Composable
private fun PhoneScreen(viewModel: AppViewModel) {
    var phone by remember { mutableStateOf("+880") }
    var sending by remember { mutableStateOf(false) }
    val fatalError by viewModel.repository.fatalError.collectAsState()
    LaunchedEffect(fatalError) { if (fatalError != null) sending = false }
    LaunchedEffect(sending) {
        if (sending) { delay(30_000); sending = false }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Log in to Telegram", style = MaterialTheme.typography.titleMedium)
            Text(
                "Use your own Telegram account. Full international format. " +
                    "Telegram usually sends the code inside the Telegram app " +
                    "(official \"Telegram\" chat, 777000), not by SMS.",
            )
            OutlinedTextField(
                value = phone,
                onValueChange = { phone = it },
                label = { Text("Phone number") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    sending = true
                    viewModel.repository.submitPhoneNumber(phone)
                },
                enabled = !sending && phone.count { it.isDigit() } >= 7,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (sending) "Sending code…" else "Send code") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun CodeScreen(viewModel: AppViewModel, state: AuthState.WaitCode) {
    // A resend replaces the state (new method + countdown); the
    // typed code belongs to the old one, so reset with the state.
    var code by remember(state.resendAvailableAtMs, state.codeKind) {
        mutableStateOf("")
    }
    var checking by remember(state.resendAvailableAtMs, state.codeKind) {
        mutableStateOf(false)
    }
    var resendTapped by remember(state.resendAvailableAtMs, state.codeKind) {
        mutableStateOf(false)
    }
    var showChangeNumber by remember { mutableStateOf(false) }
    val fatalError by viewModel.repository.fatalError.collectAsState()
    LaunchedEffect(fatalError) {
        if (fatalError != null) {
            checking = false
            resendTapped = false
        }
    }
    LaunchedEffect(checking, resendTapped) {
        if (checking || resendTapped) {
            delay(30_000)
            checking = false
            resendTapped = false
        }
    }
    // Live resend countdown from TDLib's timeout. Before 1.0.3 the
    // button was always enabled and an early tap showed the raw
    // "[400] Authentication code can't be resend".
    var remaining by remember(state.resendAvailableAtMs) {
        mutableStateOf(
            AuthCodeLogic.remainingSeconds(
                state.resendAvailableAtMs, System.currentTimeMillis(),
            ),
        )
    }
    LaunchedEffect(state.resendAvailableAtMs) {
        while (true) {
            remaining = AuthCodeLogic.remainingSeconds(
                state.resendAvailableAtMs, System.currentTimeMillis(),
            )
            if (remaining <= 0) break
            delay(500)
        }
    }
    val resendLabel = AuthCodeLogic.resendLabel(state.nextCodeKind, remaining)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Enter the code", style = MaterialTheme.typography.titleMedium)
            Text(AuthCodeLogic.destinationText(state.codeKind, state.phoneMasked))
            if (state.codeLength > 0) {
                Text(
                    "It is a ${state.codeLength}-digit code.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = code,
                onValueChange = { input ->
                    val digits = input.filter { ch -> ch.isDigit() }
                    code = if (state.codeLength > 0) {
                        digits.take(state.codeLength)
                    } else {
                        digits.take(10)
                    }
                },
                label = { Text("Login code") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    checking = true
                    viewModel.repository.submitCode(code)
                },
                enabled = !checking &&
                    if (state.codeLength > 0) {
                        code.length == state.codeLength
                    } else {
                        code.length >= 4
                    },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (checking) "Checking…" else "Log in") }
            if (resendLabel != null) {
                OutlinedButton(
                    onClick = {
                        resendTapped = true
                        viewModel.repository.resendCode()
                    },
                    enabled = remaining <= 0 && !resendTapped,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (resendTapped) "Requesting new code…" else resendLabel,
                    )
                }
                if (remaining > 0 && state.nextCodeKind != null) {
                    Text(
                        "No code yet? Check where it was sent above first. " +
                            "When the countdown ends, a new code can be sent " +
                            "${AuthCodeLogic.methodName(state.nextCodeKind)}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    "Telegram did not offer another way to send this code, " +
                        "so there is no resend for it. If it never arrives, " +
                        "check the number is right and start over below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = { showChangeNumber = true },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Wrong number? Use a different number") }
            ResetButton(viewModel)
        }
    }
    if (showChangeNumber) {
        AlertDialog(
            onDismissRequest = { showChangeNumber = false },
            title = { Text("Use a different number?") },
            text = {
                Text(
                    "This login attempt ends and the code stops working. " +
                        "Your saved api_id/api_hash stay on this phone — " +
                        "you only enter the phone number again.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    showChangeNumber = false
                    viewModel.useDifferentNumber()
                }) { Text("Start over") }
            },
            dismissButton = {
                TextButton(onClick = { showChangeNumber = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun PasswordScreen(viewModel: AppViewModel, state: AuthState.WaitPassword) {
    var password by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val fatalError by viewModel.repository.fatalError.collectAsState()
    LaunchedEffect(fatalError) { if (fatalError != null) checking = false }
    LaunchedEffect(checking) {
        if (checking) { delay(30_000); checking = false }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Two-step verification", style = MaterialTheme.typography.titleMedium)
            Text(
                "This Telegram account has a two-step verification " +
                    "password. Enter it to finish logging in.",
            )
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
                onClick = {
                    checking = true
                    viewModel.repository.submitPassword(password)
                },
                enabled = !checking && password.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (checking) "Checking…" else "Continue") }
            if (state.hasRecoveryEmail) {
                Text(
                    "Forgot the password? A recovery code can be sent to " +
                        "${state.recoveryEmailPattern.ifBlank { "your recovery email" }} " +
                        "from the official Telegram app: Settings → Privacy " +
                        "and Security → Two-Step Verification → Forgot " +
                        "password. Reset it there, then come back here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "Forgot the password? Recover it in the official " +
                        "Telegram app (Settings → Privacy and Security → " +
                        "Two-Step Verification), then come back here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ClosedScreen(viewModel: AppViewModel) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Logged out", style = MaterialTheme.typography.titleMedium)
            Text("Session closed. Log in again, or reset setup.")
            Button(
                onClick = { viewModel.restartClient() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Log in again") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ResetButton(
    viewModel: AppViewModel,
    dangerRow: Boolean = false,
) {
    var showConfirm by remember { mutableStateOf(false) }
    if (dangerRow) {
        DangerRow("Reset app") { showConfirm = true }
    } else {
        OutlinedButton(
            onClick = { showConfirm = true },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Reset setup") }
    }
    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Reset setup?") },
            text = {
                Text(
                    "This logs out and deletes the saved API keys, " +
                        "session and local index on this phone. Files " +
                        "on Telegram are NOT deleted; log in again to " +
                        "get them back. You will need your api_id/" +
                        "api_hash again.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    showConfirm = false
                    viewModel.resetSetup()
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** Status text with a way out: no auth screen is a dead end. */
@Composable
private fun AuthStatusWithReset(viewModel: AppViewModel, text: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text)
            ResetButton(viewModel)
        }
    }
}

// ---- Phase 1 main UI ----

/** Dashboard -> Cloud navigation request (0.5.9). */
internal data class CloudRequest(
    val kind: MediaKind,
    val folderChatId: Long?,
    val nonce: Int,
    // 1.0.10: tab Back returns to (Folders grid / dashboard).
    // Null = plain Cloud entry, Back follows chip rules.
    val returnTab: Int? = null,
)

@Composable
private fun MainScreen(
    viewModel: AppViewModel,
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(0) }
    // Dashboard rows (0.5.9) jump into Cloud/Search pre-filtered.
    var cloudRequest by remember { mutableStateOf<CloudRequest?>(null) }
    var cloudNonce by remember { mutableStateOf(0) }
    var thisMonthRequest by remember { mutableStateOf(0) }
    val tabStateHolder = rememberSaveableStateHolder()
    val connection by viewModel.repository.connection.collectAsState()
    val authState by viewModel.repository.authState.collectAsState()
    // Transfer state is collected inside TransferCard only: collecting
    // it here recomposed the whole screen (gallery included) on every
    // upload progress tick.

    val notice by viewModel.notice.collectAsState()
    val channelOpStatus by viewModel.repository.channelOpStatus.collectAsState()
    // Auto refresh on app open (0.5.4): visible proof the scan
    // was queued / is running, overlay so it never shifts layout.
    val autoRefreshStatus by
        viewModel.repository.autoRefreshStatus.collectAsState()
    // Collapsing transfer card (0.5.2): scrolling the tab content
    // down shrinks TransferCard to a compact one-row card so the
    // photos get the space; overscrolling at the top (or tapping
    // the compact card) expands it again. The scroll accumulator is
    // a plain holder, not Compose state: writing state on every
    // scroll delta would recompose the whole screen per frame. Only
    // the compact flag is state, and it flips once per direction.
    var transferCompact by remember { mutableStateOf(false) }
    val transferScroll = remember { TransferScrollAccumulator() }
    val transferScrollConnection = remember(transferScroll) {
        object : NestedScrollConnection {
            override fun onPreScroll(
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y < 0f) {
                        // Content moving up (scrolling down through
                        // the photos): accumulate toward compact.
                        transferScroll.downward += -available.y
                        if (transferScroll.downward >
                            TRANSFER_COMPACT_THRESHOLD_PX
                        ) {
                            transferCompact = true
                        }
                    } else if (available.y > 0f) {
                        // Scrolling back toward the top only drains
                        // the accumulator; expanding waits for the
                        // top overscroll in onPostScroll, so the
                        // card does not pop open mid-list.
                        transferScroll.downward =
                            (transferScroll.downward - available.y)
                                .coerceAtLeast(0f)
                    }
                }
                // Never consume: the list keeps every pixel.
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput &&
                    available.y > 0f
                ) {
                    // Unconsumed downward drag = already at the top
                    // and pulling further (overscroll): expand.
                    transferScroll.downward = 0f
                    transferCompact = false
                }
                return Offset.Zero
            }
        }
    }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (authState == AuthState.Ready && connection != "Connected") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Offline ($connection). Saved files, thumbnails and " +
                        "downloaded files work; uploads/downloads resume " +
                        "when connection returns.",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        // Notice / channel-op / download banners sit in flow
        // below the refresh pill (1.0.13): as overlays they covered
        // screen titles. The one layout shift when a banner comes
        // or goes is the honest price; covering a heading is not.
        TransferCard(
            viewModel,
            compact = transferCompact,
            onCompactChange = { compact ->
                if (!compact) transferScroll.downward = 0f
                transferCompact = compact
            },
        )
        // 1.0.7: refresh status is IN FLOW, in its own row
        // between the transfer card and the tab content. As an
        // overlay it covered the greeting/avatar on Home (and
        // headers elsewhere); in flow it pushes nothing over
// anything and long text wraps in its own row.
        if (autoRefreshStatus != null) {
            // Incomplete pill is tappable: retry the
            // (incremental) refresh. Spinner only while
            // a scan is actually running — a finished or
            // incomplete state must not look stuck.
            val refreshIncomplete =
                autoRefreshStatus!!.startsWith(
                    "Refresh incomplete",
                )
            val refreshRunning =
                autoRefreshStatus!!.startsWith("Refreshing") ||
                    autoRefreshStatus!!.startsWith(
                        "Refresh queued",
                    )
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (refreshIncomplete) {
                            Modifier.clickable {
                                viewModel.repository
                                    .autoRefreshOnForeground(
                                        force = true,
                                        source = "pill-retry",
                                    )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Row(
                    Modifier.padding(
                        horizontal = 12.dp, vertical = 8.dp,
                    ),
                    verticalAlignment =
                        Alignment.CenterVertically,
                    horizontalArrangement =
                        Arrangement.spacedBy(10.dp),
                ) {
                    if (refreshRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    Text(
                        autoRefreshStatus!!,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme
                            .typography.bodySmall,
                    )
                    if (refreshIncomplete) {
                        Text(
                            "Retry",
                            style = MaterialTheme
                                .typography.labelLarge,
                            color = MaterialTheme
                                .colorScheme.primary,
                        )
                    }
                }
            }
        }
        // 1.0.13: channel-op / offline-prompt / download / notice
        // banners are IN FLOW, in their own rows above the tab
        // content — like the refresh pill. As an overlay they
        // covered screen titles (the Restore banner sat over the
        // "Restore" heading). Each banner composable emits nothing
        // when idle, so no empty row or spacing is left behind.
        if (channelOpStatus != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    channelOpStatus!!,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        // Live download progress (offline / viewer /
        // save-to-folder): collected in its own
        // composable so progress ticks do not
        // recompose the whole screen.
        OfflineSyncPromptBanner(viewModel)
        DownloadStatusBanner(viewModel)
        if (notice != null) {
            val noticeHasRetry by
                viewModel.noticeHasRetry.collectAsState()
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(notice!!, modifier = Modifier.weight(1f))
                    if (noticeHasRetry) {
                        TextButton(
                            onClick = { viewModel.retryNotice() },
                        ) { Text("Retry") }
                    }
                    TextButton(onClick = { viewModel.clearNotice() }) {
                        Text("OK")
                    }
                }
            }
        }
        Box(
            Modifier
                .weight(1f)
                .nestedScroll(transferScrollConnection),
        ) {
            // Preserve each tab's state (scroll, filters, file-manager
            // folder) across switches. The Vault tab is excluded on
            // purpose: its sensitive entry state must not be retained.
            // Four nav tabs (Home/Files/Cloud/Search) plus
            // Folders (5), Vault (6) and Account/Settings (7,
            // only from the Home avatar), reached from Home so
            // no feature is lost.
            // Vault state is never retained.
            BackHandler(enabled = tab in 2..5 || tab == 7 || tab == 8) { tab = 0 }
            if (tab == 6) {
                VaultScreen(viewModel, onExit = { tab = 0 })
            } else {
                tabStateHolder.SaveableStateProvider(tab) {
                    when (tab) {
                        0 -> HomeScreen(viewModel, onGo = { tab = it })
                        1 -> FilesTab(viewModel, onExit = { tab = 0 })
                        2 -> GalleryScreen(
                            viewModel, cloudRequest,
                            onCloudRequestConsumed = { cloudRequest = null },
                            onBackToOrigin = { tab = it },
                        )
                        3 -> SearchScreen(
                            viewModel,
                            onOpenPeople = { tab = 8 },
                            thisMonthRequest = thisMonthRequest,
                            onThisMonthRequestConsumed = {
                                thisMonthRequest = 0
                            },
                        )
                        8 -> PeopleScreen(viewModel, onBack = { tab = 0 })
                        5 -> FoldersScreen(
                            viewModel,
                            onOpenFolder = { kind, folderChatId ->
                                cloudNonce++
                                cloudRequest = CloudRequest(
                                    kind, folderChatId, cloudNonce,
                                    returnTab = 5,
                                )
                                tab = 2
                            },
                        )
                        7 -> SettingsScreen(
                            viewModel, themeChoice, onThemeChange,
                            onBack = { tab = 0 },
                            onOpenVault = { tab = 6 },
                            onOpenCloud = { kind, folderChatId ->
                                cloudNonce++
                                cloudRequest = CloudRequest(
                                    kind, folderChatId, cloudNonce,
                                    returnTab = 7,
                                )
                                tab = 2
                            },
                            onOpenThisMonth = {
                                thisMonthRequest++
                                tab = 3
                            },
                        )
                        else -> HomeScreen(viewModel, onGo = { tab = it })
                    }
                }
            }
        }
        PillBottomNav(tab = tab, onSelect = { tab = it })
    }
}

/**
 * Settings → Offline downloads (1.0.5): when background offline
 * copies may download. Default Wi-Fi only; mobile data always
 * needs consent with the size shown. Pending count/size and an
 * explicit Download now live here too.
 */
@Composable
private fun OfflineSyncCard(viewModel: AppViewModel) {
    val mode by viewModel.repository.offlineSyncSettings.mode
        .collectAsState()
    val pending by viewModel.repository.offlinePending
        .collectAsState()
    LaunchedEffect(Unit) {
        viewModel.repository.refreshOfflinePending()
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Files you mark offline download at once when " +
                    "you tap. This setting is only for copies " +
                    "that are still missing later — they never " +
                    "download silently on mobile data.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            app.televault.core.OfflineSyncMode.values()
                .forEach { choice ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                viewModel.repository
                                    .offlineSyncSettings
                                    .setMode(choice)
                                viewModel.repository
                                    .onOfflineSyncModeChanged()
                            }
                            .padding(
                                horizontal = 12.dp, vertical = 10.dp,
                            ),
                        verticalAlignment =
                            Alignment.CenterVertically,
                        horizontalArrangement =
                            Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                choice.label,
                                style = MaterialTheme.typography
                                    .titleMedium,
                            )
                            Text(
                                choice.description,
                                style = MaterialTheme.typography
                                    .bodySmall,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                            )
                        }
                        if (choice == mode) {
                            Text(
                                "✓",
                                style = MaterialTheme.typography
                                    .titleMedium,
                                color = MaterialTheme.colorScheme
                                    .primary,
                            )
                        }
                    }
                }
            val waiting = pending
            Text(
                when {
                    waiting == null -> "Checking waiting files…"
                    waiting.count == 0 ->
                        "No offline files are waiting to download."
                    else ->
                        "${waiting.count} file(s) (" +
                            formatBytes(waiting.totalBytes) +
                            ") waiting to download."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (waiting != null && waiting.count > 0) {
                Button(
                    onClick = {
                        viewModel.repository
                            .confirmOfflineSyncDownload()
                    },
                ) { Text("Download now") }
            }
        }
    }
}

/**
 * Pill bottom navigation: selected tab is a filled pill with
 * icon + label, the rest are plain icons. Home/Files/Cloud/
 * Search only; Settings is in the Home avatar hub.
 */
@Composable
private fun PillBottomNav(tab: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        "Home" to Icons.Filled.Home,
        "Files" to Icons.Filled.List,
        "Cloud" to Icons.Filled.Send,
        "Search" to Icons.Filled.Search,
        // No Tools/Settings tab: Settings lives in the "A"
        // avatar hub on Home (user's instruction, 0.4.8).
    )
    Surface(
        shape = RoundedCornerShape(40.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 8.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, (title, icon) ->
                if (tab == index) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(32.dp))
                            .background(
                                MaterialTheme.colorScheme
                                    .secondaryContainer,
                            )
                            .clickable { onSelect(index) }
                            .padding(horizontal = 13.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            icon, contentDescription = title,
                            tint = MaterialTheme.colorScheme
                                .onSecondaryContainer,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            title,
                            color = MaterialTheme.colorScheme
                                .onSecondaryContainer,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                    }
                } else {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable { onSelect(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            icon, contentDescription = title,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

/** One grouped-card row: grey icon circle, title, subtitle, chevron. */
@Composable
private fun ClassyRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    darkIcon: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(
                    if (darkIcon) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon, contentDescription = null,
                tint = if (darkIcon) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.size(24.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onClick != null) {
            Text(
                "›",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Round account avatar: the real Telegram profile photo when it
 * has downloaded, otherwise the name's first letter on black.
 */
@Composable
private fun AccountAvatar(
    me: app.televault.td.MeInfo?,
    size: androidx.compose.ui.unit.Dp,
    onClick: (() -> Unit)? = null,
) {
    val bitmap = androidx.compose.runtime.key(me?.userId) {
        rememberBitmap(me?.profilePhotoPath, maxSize = 256)
    }
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
            // The letter-only avatar had no label at all: screen
            // readers (and UI tests) could not find Settings.
            .semantics {
                if (onClick != null) {
                    contentDescription = "Account and settings"
                }
            }
            .then(
                if (onClick != null) Modifier.clickable { onClick() }
                else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Account and settings",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                me?.displayName?.trim()?.take(1)?.uppercase()
                    ?.takeIf { it.isNotBlank() } ?: "T",
                color = MaterialTheme.colorScheme.onPrimary,
                style = MaterialTheme.typography.titleLarge,
            )
        }
    }
}

/**
 * Home (reference layout): greeting, search bar, black cloud
 * hero card, Private Vault row, Library grouped card and phone
 * storage. Every row goes to a real existing screen.
 */
@Composable
private fun HomeScreen(viewModel: AppViewModel, onGo: (Int) -> Unit) {
    val me by viewModel.repository.me.collectAsState()
    val connection by viewModel.repository.connection.collectAsState()
    val filesState by viewModel.files.collectAsState()
    val foldersState by viewModel.folders.collectAsState()
    val files = (filesState ?: emptyList()).filter { it.trashedAtMs == 0L }
    val folders = foldersState ?: emptyList()
    val hour = java.util.Calendar.getInstance()
        .get(java.util.Calendar.HOUR_OF_DAY)
    val greeting = when (hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        in 17..20 -> "Good evening"
        else -> "Good night"
    }
    val firstName = me?.displayName?.trim()?.substringBefore(' ')
        ?.takeIf { it.isNotBlank() } ?: "there"
    val storage = remember(filesState) {
        runCatching {
            val stat = android.os.StatFs(
                Environment.getExternalStorageDirectory().absolutePath,
            )
            stat.totalBytes to stat.availableBytes
        }.getOrNull()
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    greeting,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    firstName,
                    style = MaterialTheme.typography.headlineMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Avatar opens the account + settings hub.
            AccountAvatar(me, size = 52.dp) { onGo(7) }
        }
        Surface(
            shape = RoundedCornerShape(32.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onGo(3) },
        ) {
            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 17.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Filled.Search, contentDescription = "Search",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Search files, photos, people",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        // Cloud hero card (black / gradient, per theme).
        val palette = LocalTeleVaultPalette.current
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(palette.heroBrush),
        ) {
            Column(
                Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "TeleVault Cloud",
                            color = palette.heroOn,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (connection == "Connected") {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF22C55E)),
                                )
                            }
                            Text(
                                if (connection == "Connected") {
                                    "Connected to Telegram"
                                } else {
                                    connection
                                },
                                color = palette.heroOn.copy(alpha = 0.92f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            "${files.size}",
                            color = palette.heroOn,
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            "files · ${folders.size} folders",
                            color = palette.heroOn.copy(alpha = 0.92f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    formatBytes(files.sumOf { it.sizeBytes }) +
                        " stored in your own Telegram account",
                    color = palette.heroOn.copy(alpha = 0.92f),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { onGo(2) },
                        modifier = Modifier.weight(1f),
                        colors = androidx.compose.material3.ButtonDefaults
                            .buttonColors(
                                containerColor = palette.heroButton,
                                contentColor = palette.heroButtonOn,
                            ),
                    ) { Text("Upload") }
                    Button(
                        onClick = { onGo(5) },
                        modifier = Modifier.weight(1f),
                        colors = androidx.compose.material3.ButtonDefaults
                            .buttonColors(
                                containerColor = palette.heroAltButton,
                                contentColor = palette.heroAltButtonOn,
                            ),
                    ) { Text("Folder") }
                }
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
        ) {
            ClassyRow(
                Icons.Filled.Lock, "Private Vault",
                "Encrypted on this phone · PIN",
                darkIcon = true,
            ) { onGo(6) }
        }
        Text("Library", style = MaterialTheme.typography.titleLarge)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
        ) {
            Column {
                ClassyRow(
                    Icons.Filled.Star, "Photos & videos",
                    "In your TeleVault cloud",
                ) { onGo(2) }
                androidx.compose.material3.HorizontalDivider(
                    Modifier.padding(start = 84.dp, end = 18.dp),
                )
                ClassyRow(
                    Icons.Filled.List, "Cloud folders",
                    "Each folder is a private Telegram channel",
                ) { onGo(5) }
                androidx.compose.material3.HorizontalDivider(
                    Modifier.padding(start = 84.dp, end = 18.dp),
                )
                ClassyRow(
                    Icons.Filled.Person, "People",
                    "Grouped by face on this phone",
                ) { onGo(8) }
                androidx.compose.material3.HorizontalDivider(
                    Modifier.padding(start = 84.dp, end = 18.dp),
                )
                ClassyRow(
                    Icons.Filled.Phone, "On this phone",
                    "Browse internal storage",
                ) { onGo(1) }
            }
        }
        if (storage != null && storage.first > 0) {
            val used = storage.first - storage.second
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
            ) {
                Column(
                    Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "Phone storage",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "${(used * 100 / storage.first)}%",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    LinearProgressIndicator(
                        progress = {
                            (used.toFloat() / storage.first).coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Text(
                        "${formatBytes(used)} of " +
                            "${formatBytes(storage.first)} used",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Phase 3/4 local file manager tab: browse the phone, upload files
 * or folders to TeleVault, download a TeleVault file into the
 * current local folder, or move local files into the Vault.
 */
@Composable
private fun FilesTab(viewModel: AppViewModel, onExit: () -> Unit = {}) {
    val folders by viewModel.folders.collectAsState()
    val files by viewModel.files.collectAsState()
    val notice by viewModel.notice.collectAsState()
    var refreshSignal by remember { mutableStateOf(0) }
    LaunchedEffect(notice) {
        if (notice != null) refreshSignal++
    }
    var uploadFiles by remember { mutableStateOf<List<java.io.File>?>(null) }
    var vaultFiles by remember { mutableStateOf<List<java.io.File>?>(null) }
    var downloadDir by remember { mutableStateOf<java.io.File?>(null) }
    var downloadSearch by remember { mutableStateOf("") }

    val fmOperation by viewModel.fmOperation.collectAsState()
    FileManagerScreen(
        onUploadFiles = { uploadFiles = it },
        onUploadFolder = { viewModel.onFolderPathPicked(it) },
        onMoveToVault = { vaultFiles = it },
        onUploadFolders = { viewModel.onFoldersPathPicked(it) },
        fmOperation = fmOperation,
        onTryStartOperation = { title, count ->
            viewModel.tryStartFmOperation(title, count)
        },
        onRegisterOperationJob = { viewModel.registerFmOperationJob(it) },
        onUpdateOperation = { viewModel.updateFmOperation(it) },
        onFinishOperation = { viewModel.finishFmOperation(it) },
        onCancelOperation = { viewModel.cancelFmOperation() },
        onDownloadHere = {
            downloadSearch = ""
            downloadDir = it
        },
        onNotice = { viewModel.showNotice(it) },
        onExit = onExit,
        externalRefreshSignal = refreshSignal,
        operationScope = viewModel.operationScope,
    )

    if (uploadFiles != null) {
        AlertDialog(
            onDismissRequest = { uploadFiles = null },
            title = { Text("Upload files") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "${uploadFiles!!.size} file(s) selected.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // Same rule as Cloud Upload: each file goes to
                    // the TeleVault folder named after its phone
                    // folder (created if missing). Choosing a
                    // folder by hand, or the Vault, stays below.
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            viewModel.onLocalFilesPickedForUpload(
                                uploadFiles!!,
                            )
                            uploadFiles = null
                        },
                    ) { Text("Upload by source folder (automatic)") }
                    Text(
                        "Or choose a folder:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (folders.isNullOrEmpty()) {
                        Text(
                            "No TeleVault folder yet — the automatic " +
                                "option above makes one from the " +
                                "phone folder, or move into the Vault.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    (folders ?: emptyList()).forEach { folder ->
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                viewModel.onLocalFilesPicked(
                                    uploadFiles!!, folder.chatId,
                                )
                                uploadFiles = null
                            },
                        ) { Text(folder.name) }
                    }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (viewModel.vault.isUnlocked) {
                                viewModel.vault.importLocalFiles(
                                    uploadFiles!!,
                                    uploadFiles!!.first().parentFile?.name
                                        ?.takeIf { it != "0" }
                                        ?: "Internal storage",
                                )
                                viewModel.showNotice(
                                    "Moving into Vault — originals are " +
                                        "deleted after encrypted upload.",
                                )
                            } else {
                                viewModel.showNotice(
                                    "Unlock the Vault first (Home > " +
                                        "Private Vault), then " +
                                        "move files in. If auto-lock is " +
                                        "set to Immediately, leaving the " +
                                        "Vault locks it again - either " +
                                        "add files from inside the Vault, " +
                                        "or set auto-lock to 1 minute in " +
                                        "Vault Settings.",
                                )
                            }
                            uploadFiles = null
                        },
                    ) { Text("Move into Vault (encrypted)") }
                }
            },
            confirmButton = {
                TextButton(onClick = { uploadFiles = null }) { Text("Cancel") }
            },
        )
    }

    if (vaultFiles != null) {
        AlertDialog(
            onDismissRequest = { vaultFiles = null },
            title = { Text("Move into Vault") },
            text = {
                Text(
                    "${vaultFiles!!.size} file(s) will be encrypted " +
                        "into the Private Vault. The originals are " +
                        "deleted from this folder after the encrypted " +
                        "upload finishes.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (viewModel.vault.isUnlocked) {
                        viewModel.vault.importLocalFiles(
                            vaultFiles!!,
                            vaultFiles!!.first().parentFile?.name
                                ?.takeIf { it != "0" }
                                ?: "Internal storage",
                        )
                        viewModel.showNotice(
                            "Moving into Vault — originals are " +
                                "deleted after encrypted upload.",
                        )
                    } else {
                        viewModel.showNotice(
                            "Unlock the Vault first (Home > " +
                                "Private Vault), then move files " +
                                "in. If auto-lock is Immediately, " +
                                "set it to 1 minute in Vault " +
                                "Settings first, or add files from " +
                                "inside the Vault.",
                        )
                    }
                    vaultFiles = null
                }) { Text("Move into Vault") }
            },
            dismissButton = {
                TextButton(onClick = { vaultFiles = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (downloadDir != null) {
        val candidates = (files ?: emptyList())
            .filter { it.trashedAtMs == 0L }
            .filter {
                downloadSearch.isBlank() ||
                    it.name.contains(downloadSearch, ignoreCase = true)
            }
            .take(100)
        AlertDialog(
            onDismissRequest = { downloadDir = null },
            title = { Text("Download TeleVault file here") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "Into: ${downloadDir!!.absolutePath}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = downloadSearch,
                        onValueChange = { downloadSearch = it },
                        label = { Text("Search files") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (candidates.isEmpty()) {
                        Text("No matching TeleVault files.")
                    }
                    if (candidates.size >= 100) {
                        Text(
                            "Showing first 100 — search to narrow down.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    candidates.forEach { file ->
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                viewModel.downloadFileToFolder(
                                    file, downloadDir!!,
                                )
                                downloadDir = null
                            },
                        ) {
                            Text(
                                file.name + " • " +
                                    app.televault.core.formatBytes(
                                        file.sizeBytes,
                                    ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { downloadDir = null }) { Text("Cancel") }
            },
        )
    }
}

/** Plain (non-state) scroll accumulator for the collapsing card. */
private class TransferScrollAccumulator {
    var downward: Float = 0f
}

/** Drag distance (px) scrolling down before the card compacts. */
private const val TRANSFER_COMPACT_THRESHOLD_PX = 160f

@Composable
private fun TransferCard(
    viewModel: AppViewModel,
    compact: Boolean,
    onCompactChange: (Boolean) -> Unit,
) {
    val transfer by viewModel.repository.transfer.collectAsState()
    val backupProgress by viewModel.backupProgress.collectAsState()
    val backupRunning = backupProgress.running
    // A fresh transfer always starts expanded: when the card goes
    // away, forget the compact state the previous one ended in.
    LaunchedEffect(transfer.phase == TransferPhase.Idle) {
        if (transfer.phase == TransferPhase.Idle) {
            onCompactChange(false)
        }
    }
    if (transfer.phase == TransferPhase.Idle) return
    // Finished cards dismiss themselves after a few seconds (unless
    // more files are queued behind them). Failed keeps its Retry
    // button until the user closes it.
    LaunchedEffect(
        transfer.phase, transfer.fileName,
        transfer.queueRemaining, backupRunning,
    ) {
        if ((transfer.phase == TransferPhase.Sent ||
                transfer.phase == TransferPhase.Done ||
                transfer.phase == TransferPhase.Cancelled) &&
            transfer.queueRemaining == 0 && !backupRunning
        ) {
            delay(4_000)
            viewModel.dismissTransfer()
        }
    }
    // FIXED HEIGHT in every phase, and no animated/invisible slots
    // (0.5.2 ghost fix). This card sits above the tab content, so
    // any height change moves the whole screen; with a queue of
    // small files the phase cycles Uploading -> Sent -> Uploading
    // per file. The previous fix kept the height but swapped
    // Outlined/filled/invisible-placeholder buttons per phase, and
    // those swaps ghosted: buttons jumped and doubled on screen.
    // Now both slots are ALWAYS the same visible OutlinedButton in
    // every phase; only the label and enabled state change
    // (Pause/Resume/Retry, Cancel; disabled but visible while
    // Sending/Sent). The Close button is likewise always visible,
    // just disabled until a terminal phase. The progress bar is a
    // static Box, not LinearProgressIndicator, so no progress
    // animation can ghost either. Every other slot is fixed-size:
    //  - title is the file name only (the phase is in the message),
    //  - bytes/speed is always exactly one line,
    //  - message always reserves exactly two lines (tap a long
    //    message to expand it in full; that shift is user-initiated
    //    and only matters for reading a failure reason).
    // The card appearing (first file) and disappearing (dismiss /
    // auto-dismiss) still shifts content once, and scrolling down
    // compacts it on purpose (see MainScreen); nothing shifts
    // while a queue is running.
    var messageExpanded by remember(
        transfer.fileName, transfer.phase,
    ) { mutableStateOf(false) }
    val messageLong = transfer.message.length > 60
    val displayName = transfer.fileName.ifBlank { "Transfer" }
    val slot1Label = when (transfer.phase) {
        TransferPhase.Paused -> "Resume"
        TransferPhase.Failed -> "Retry"
        else -> "Pause"
    }
    // Pause works during a flood wait and during pacing between
    // files too (1.0.14): RateLimited/Preparing used to leave the
    // Pause button disabled exactly while Telegram made the
    // upload wait.
    val slot1Enabled = when (transfer.phase) {
        TransferPhase.Uploading, TransferPhase.RateLimited,
        TransferPhase.Preparing, TransferPhase.Paused -> true
        TransferPhase.Failed -> transfer.retryableUpload
        else -> false
    }
    val cancelEnabled = when (transfer.phase) {
        TransferPhase.Uploading, TransferPhase.RateLimited,
        TransferPhase.Preparing,
        TransferPhase.Paused, TransferPhase.Failed,
        -> true
        else -> false
    }
    // Whose transfer is on the card: a running backup waiting
    // behind a manual upload must not swallow its Pause/Cancel.
    val backupOwnsCard = backupRunning &&
        !viewModel.repository.isManualTransferActive()
    fun onSlot1() {
        when (transfer.phase) {
            TransferPhase.Uploading, TransferPhase.RateLimited,
            TransferPhase.Preparing ->
                if (backupOwnsCard) {
                    viewModel.pauseBackup()
                } else {
                    viewModel.repository.pauseManualUploads()
                }
            TransferPhase.Paused, TransferPhase.Failed ->
                if (backupOwnsCard) {
                    viewModel.resumeBackup()
                } else {
                    viewModel.repository.resumeManualUploads()
                }
            else -> Unit
        }
    }
    fun onCancel() {
        if (backupOwnsCard) {
            viewModel.cancelBackup()
        } else {
            viewModel.repository.cancelManualUploads()
        }
    }
    if (compact) {
        // Compact one-row card while the user scrolls the content
        // below. Direct switch, deliberately NO AnimatedContent /
        // crossfade / animateContentSize: animating between the two
        // card shapes is what ghosted the buttons. Tapping the card
        // (anywhere except its buttons) expands it again.
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onCompactChange(false) },
        ) {
            Column(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        displayName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${(transfer.fraction * 100).toInt()}%",
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(
                        onClick = { onSlot1() },
                        enabled = slot1Enabled,
                        contentPadding = PaddingValues(
                            horizontal = 10.dp, vertical = 4.dp,
                        ),
                    ) { Text(slot1Label, maxLines = 1) }
                    OutlinedButton(
                        onClick = { onCancel() },
                        enabled = cancelEnabled,
                        contentPadding = PaddingValues(
                            horizontal = 10.dp, vertical = 4.dp,
                        ),
                    ) { Text("Cancel", maxLines = 1) }
                }
                TransferProgressBar(transfer.fraction, height = 3.dp)
            }
        }
        return
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    displayName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { viewModel.dismissTransfer() },
                    enabled = transfer.isTerminal,
                ) {
                    Text("✕ Close", maxLines = 1)
                }
            }
            TransferProgressBar(transfer.fraction)
            Text(
                "${formatBytes(transfer.doneBytes)} / ${formatBytes(transfer.totalBytes)}" +
                    "  •  ${formatSpeed(transfer.speedBps)}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                transfer.message.ifBlank { " " },
                style = MaterialTheme.typography.bodyMedium,
                minLines = 2,
                maxLines = if (messageExpanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = if (messageLong) {
                    Modifier.clickable { messageExpanded = !messageExpanded }
                } else {
                    Modifier
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onSlot1() },
                    enabled = slot1Enabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        slot1Label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { onCancel() },
                    enabled = cancelEnabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        "Cancel",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Static (non-animated) progress bar for the transfer card.
 * LinearProgressIndicator animates between values, and with the
 * phase cycling per queued file that animation ghosted over the
 * card; this plain Box pair just draws the current fraction.
 */
@Composable
private fun TransferProgressBar(
    fraction: Float,
    height: Dp = 4.dp,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GalleryScreen(
    viewModel: AppViewModel,
    cloudRequest: CloudRequest? = null,
    onCloudRequestConsumed: () -> Unit = {},
    onBackToOrigin: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val foldersState by viewModel.folders.collectAsState()
    val filesState by viewModel.files.collectAsState()
    // Null = index still loading after process start. Never show
    // "No videos yet" for that; it looks like lost files.
    val indexLoading = foldersState == null || filesState == null
    val folders = foldersState ?: emptyList()
    val files = filesState ?: emptyList()
    val preparing by viewModel.preparing.collectAsState()
    // Saveable so returning to Cloud (tab switch / process restart)
    // restores the same view instead of resetting to Photos/All,
    // which also used to yank the grid back to the top.
    var kindName by rememberSaveable {
        mutableStateOf(MediaKind.Photo.name)
    }
    val kind = runCatching { MediaKind.valueOf(kindName) }
        .getOrDefault(MediaKind.Photo)
    var folderFilter by rememberSaveable { mutableStateOf<Long?>(null) }
    // 1.0.10: where Back returns when Cloud was entered from the
    // Folders grid (5) or the dashboard (7). Saveable so switching
    // tabs and coming back keeps the same Back behaviour; picking
    // a folder by chip inside Cloud clears it (chip entry backs
    // out to All folders instead).
    var cloudReturnTab by rememberSaveable { mutableStateOf<Int?>(null) }
    var selected by remember { mutableStateOf<FileEntity?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    // Long-press marking (multi-select).
    var marked by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Dashboard jump (0.5.9): apply kind/folder, then consume so
    // returning to Cloud later keeps the user's own view.
    LaunchedEffect(cloudRequest?.nonce) {
        val request = cloudRequest ?: return@LaunchedEffect
        kindName = request.kind.name
        folderFilter = request.folderChatId
        cloudReturnTab = request.returnTab
        marked = emptySet()
        onCloudRequestConsumed()
    }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FileEntity?>(null) }
    var detailsTarget by remember { mutableStateOf<FileEntity?>(null) }
    var showFolderBrowser by remember { mutableStateOf(false) }
    var showShareToTelegram by remember { mutableStateOf(false) }
    var showMediaPicker by remember { mutableStateOf(false) }
    var showDocumentPicker by remember { mutableStateOf(false) }
    var documentPickerLaunchedAt by remember { mutableStateOf(0L) }
    // Photos/videos marked before switching to Files: they upload
    // together with the files, in one routed batch.
    var pendingMediaItems by remember {
        mutableStateOf<List<ScannedMedia>>(emptyList())
    }
    // Files ticked in the in-app sheet before switching to the
    // phone picker: they upload together with the phone-picked
    // files (and any marked media) in one routed batch.
    var pendingLocalFiles by remember {
        mutableStateOf<List<File>>(emptyList())
    }
    // Shown inside the upload sheet (a global notice would hide
    // behind the dialog window).
    var phonePickerNotice by remember { mutableStateOf<String?>(null) }
    var downloadingSelection by remember { mutableStateOf(false) }

    fun fileKey(file: FileEntity) = "${file.chatId}:${file.messageId}"
    fun toggleMarked(file: FileEntity) {
        val key = fileKey(file)
        marked = if (key in marked) marked - key else marked + key
    }

    val picker = rememberLauncherForActivityResult(
        OpenAnyDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            showDocumentPicker = false
            showMediaPicker = false
            viewModel.onMixedPickedForUpload(
                media = pendingMediaItems,
                localFiles = pendingLocalFiles,
                systemUris = uris,
            )
            pendingMediaItems = emptyList()
            pendingLocalFiles = emptyList()
            phonePickerNotice = null
        } else if (uris.isEmpty() &&
            System.currentTimeMillis() - documentPickerLaunchedAt < 1_500
        ) {
            // HyperOS DocumentsUI can close instantly without ever
            // showing (0.4.3 Vault test) — say so, never fail
            // silently. The in-app sheet stayed open underneath,
            // so the ticked selection is still there to use.
            // (A slower empty return is the user cancelling: the
            // sheet is simply still there, nothing to say.)
            phonePickerNotice =
                "The phone picker closed without opening. " +
                    "Nothing was uploaded — your selection in " +
                    "this sheet is still here; tick files here " +
                    "and tap Upload instead."
        }
    }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) viewModel.onFolderPicked(uri)
    }
    val mediaPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Granted or not, open the picker: it explains empty results
        // and still offers the system file picker for documents.
        showMediaPicker = true
    }

    // Upload opens the picker directly. There is no destination
    // dialog first: each picked file is routed to the TeleVault
    // folder named after its phone folder (created if missing).
    fun openUploadPicker() {
        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            runCatching {
                mediaPermission.launch(
                    BackupPermissions.mediaPermissionsToRequest(),
                )
            }.onFailure { showMediaPicker = true }
        } else {
            showMediaPicker = true
        }
    }

    // Memoized: filtering/grouping thousands of rows on every
    // recomposition (e.g. each upload progress tick) janks/ANRs.
    val visible = remember(files, folderFilter, kind) {
        GalleryLogic.visible(
            files, folderFilter, kind,
            chatIdOf = { it.chatId },
            nameOf = { it.name },
            mimeOf = { it.mimeType },
        )
    }
    // Actions act only on currently visible marked files: a file
    // hidden by the folder/kind filter is never deleted/shared/etc.
    val markedFiles = remember(visible, marked) {
        visible.filter { fileKey(it) in marked }
    }
    // Back (1.0.10): selection first, then back to the screen
    // Cloud was entered from (Folders grid / dashboard), then a
    // chip-picked folder back to All. Plain All falls through to
    // the parent handler (Home). An open viewer is a dialog with
    // its own Back handler and closes before this runs.
    fun cloudGoBack() {
        when (
            GalleryLogic.cloudBackAction(
                hasSelection = marked.isNotEmpty(),
                folderChatId = folderFilter,
                returnTab = cloudReturnTab,
            )
        ) {
            GalleryLogic.CloudBackAction.ClearSelection ->
                marked = emptySet()
            GalleryLogic.CloudBackAction.ReturnToOrigin -> {
                val origin = cloudReturnTab
                cloudReturnTab = null
                // Leaving the folder: Cloud opened directly later
                // shows All folders, not this folder again.
                folderFilter = null
                marked = emptySet()
                if (origin != null) onBackToOrigin(origin)
            }
            GalleryLogic.CloudBackAction.ShowAllFolders -> {
                folderFilter = null
                marked = emptySet()
            }
            GalleryLogic.CloudBackAction.LeaveCloud -> Unit
        }
    }
    BackHandler(
        enabled = marked.isNotEmpty() || folderFilter != null ||
            cloudReturnTab != null,
    ) { cloudGoBack() }
    val galleryGridState = rememberLazyGridState()
    // Collapsing header card (0.5.6): scrolling the photos up folds
    // the Cloud options into one slim row; tapping it or returning
    // to the top brings the full options back.
    val cloudHeaderState = rememberCollapsingHeaderState {
        Triple(
            galleryGridState.firstVisibleItemIndex,
            galleryGridState.firstVisibleItemScrollOffset,
            galleryGridState.isScrollInProgress,
        )
    }
    // Hoisted so the folder chips keep their horizontal scroll
    // position across collapse/expand (the expanded content leaves
    // composition while folded).
    val folderChipsScroll = rememberScrollState()
    // An empty grid has nothing to scroll: never strand the header
    // folded (New folder must stay reachable from the empty state).
    LaunchedEffect(visible.isEmpty()) {
        if (visible.isEmpty()) cloudHeaderState.reset()
    }
    // First-composition guard: only a real kind/folder change made
    // on this screen scrolls to the top. Coming back to Cloud must
    // keep the restored scroll position, not reset it.
    var galleryFirstComposition by remember { mutableStateOf(true) }
    LaunchedEffect(kind, folderFilter) {
        if (galleryFirstComposition) {
            galleryFirstComposition = false
        } else {
            galleryGridState.scrollToItem(0)
        }
    }
    // A saved folder filter whose folder was deleted must not
    // strand Cloud on an empty grid with no chip selected.
    LaunchedEffect(foldersState, folderFilter) {
        if (foldersState != null && folderFilter != null &&
            folders.none { it.chatId == folderFilter }
        ) {
            folderFilter = null
            cloudReturnTab = null
            marked = emptySet()
        }
    }
    val grouped = remember(visible) {
        visible.groupBy {
            java.time.Instant.ofEpochSecond(it.epochSeconds.coerceAtLeast(0))
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        }
    }

    fun downloadThen(targets: List<FileEntity>, action: String) {
        if (downloadingSelection || targets.isEmpty()) return
        downloadingSelection = true
        scope.launch {
            val downloaded = ArrayList<Pair<FileEntity, String>>()
            for (file in targets) {
                val path = runCatching { viewModel.ensureDownloaded(file) }.getOrNull()
                if (path != null) downloaded += file to path
            }
            downloadingSelection = false
            when {
                downloaded.isEmpty() ->
                    viewModel.showNoticeWithRetry(
                        app.televault.core.TransferLogic
                            .downloadFailureMessage(
                                targets.first().name,
                                viewModel.repository.lastDownloadError,
                                offlineMarked = false,
                            ),
                    ) { downloadThen(targets, action) }
                action == "share" -> shareFiles(
                    context,
                    downloaded.map { (file, path) -> path to file.mimeType },
                )
                action == "open" -> openExternally(
                    context, downloaded.first().second, downloaded.first().first.mimeType,
                )
                else -> viewModel.showNotice(
                    "${downloaded.size} file(s) downloaded to this phone.",
                )
            }
        }
    }

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // All Cloud options in one card (0.5.6). Expanded at the top
        // exactly as before; scrolling the photos up folds it to a
        // slim row (folder • kind + Upload icon + chevron) so the
        // photos get the space. Tap the slim card to get the full
        // options back, or scroll to the top.
        CollapsingHeaderCard(
            state = cloudHeaderState,
            title = "Cloud",
            slimSubtitle = buildString {
                append(
                    folders.firstOrNull { it.chatId == folderFilter }
                        ?.name ?: "All folders",
                )
                append(" • ")
                append(
                    when (kind) {
                        MediaKind.Photo -> "Photos"
                        MediaKind.Video -> "Videos"
                        MediaKind.File -> "Files"
                    },
                )
                if (preparing) append(" • Preparing…")
            },
            expandLabel = "Show Cloud options",
            collapseLabel = "Hide Cloud options",
            slimActions = {
                if (cloudReturnTab != null || folderFilter != null) {
                    HeaderIconButton(
                        label = if (cloudReturnTab == 5) {
                            "Back to Folders"
                        } else if (cloudReturnTab != null) {
                            "Back"
                        } else {
                            "Back to All folders"
                        },
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        onClick = { cloudGoBack() },
                    )
                }
                HeaderIconButton(
                    label = if (preparing) "Preparing…" else "Upload",
                    icon = UploadSelectionIcon,
                    enabled = !preparing,
                    onClick = { openUploadPicker() },
                )
            },
        ) {
            if (cloudReturnTab != null || folderFilter != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(onClick = { cloudGoBack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            when {
                                cloudReturnTab == 5 -> "Back to Folders"
                                cloudReturnTab != null -> "Back"
                                else -> "Back to All folders"
                            },
                        )
                    }
                    Text(
                        folders.firstOrNull {
                            it.chatId == folderFilter
                        }?.name ?: "All folders",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(folderChipsScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = folderFilter == null,
                    onClick = {
                        folderFilter = null
                        cloudReturnTab = null
                        marked = emptySet()
                    },
                    label = { Text("All folders") },
                )
                folders.forEach { folder ->
                    FilterChip(
                        selected = folderFilter == folder.chatId,
                        onClick = {
                            // Chip entry: Back goes to All folders,
                            // not to wherever Cloud was opened from.
                            folderFilter = folder.chatId
                            cloudReturnTab = null
                            marked = emptySet()
                        },
                        label = { Text(folder.name) },
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf(
                    MediaKind.Photo to "Photos",
                    MediaKind.Video to "Videos",
                    MediaKind.File to "Files",
                ).forEach { (k, label) ->
                    FilterChip(
                        selected = kind == k,
                        onClick = { kindName = k.name; marked = emptySet() },
                        label = { Text(label) },
                    )
                }
                Button(
                    onClick = { openUploadPicker() },
                    enabled = !preparing,
                ) { Text(if (preparing) "Preparing…" else "Upload") }
                OutlinedButton(
                    onClick = { showFolderBrowser = true },
                    enabled = !preparing,
                ) { Text("Upload folder") }
                OutlinedButton(
                    onClick = { showNewFolder = true },
                ) { Text("New folder") }
            }
        }

        if (markedFiles.isNotEmpty()) {
            // Compact icon toolbar (0.5.5): one slim row so the photos
            // stay visible; the rest is behind the expand chevron and
            // folds away again when the grid scrolls.
            val allMarkedOffline = markedFiles.all { it.offline }
            SelectionToolbar(
                // Spinner (busy) shows downloading; keeping the
                // title short stops the count itself ellipsizing
                // on a narrow screen next to six icon buttons.
                title = "${markedFiles.size} selected",
                busy = downloadingSelection,
                collapseSignal = galleryGridState.isScrollInProgress,
                primary = listOf(
                    SelectionAction(
                        label = "Select all",
                        icon = SelectAllSelectionIcon,
                        onClick = {
                            marked = visible.map { fileKey(it) }.toSet()
                        },
                    ),
                    SelectionAction(
                        label = "Download",
                        icon = DownloadSelectionIcon,
                        enabled = !downloadingSelection,
                        onClick = { downloadThen(markedFiles, "download") },
                    ),
                    SelectionAction(
                        label = "Share",
                        icon = Icons.Filled.Share,
                        enabled = !downloadingSelection,
                        onClick = { downloadThen(markedFiles, "share") },
                    ),
                    SelectionAction(
                        label = "Delete",
                        icon = Icons.Filled.Delete,
                        destructive = true,
                        onClick = { showDeleteConfirm = true },
                    ),
                    SelectionAction(
                        label = "Clear selection",
                        icon = Icons.Filled.Close,
                        onClick = { marked = emptySet() },
                    ),
                ),
                more = listOf(
                    SelectionAction(
                        label = "Open",
                        icon = OpenSelectionIcon,
                        enabled = !downloadingSelection &&
                            markedFiles.size == 1,
                        onClick = { downloadThen(markedFiles, "open") },
                    ),
                    SelectionAction(
                        label = "Rename",
                        icon = Icons.Filled.Edit,
                        enabled = markedFiles.size == 1,
                        onClick = {
                            renameTarget = markedFiles.firstOrNull()
                        },
                    ),
                    SelectionAction(
                        label = "Details",
                        icon = Icons.Filled.Info,
                        enabled = markedFiles.size == 1,
                        onClick = {
                            detailsTarget = markedFiles.firstOrNull()
                        },
                    ),
                    SelectionAction(
                        label = "Share to Telegram",
                        icon = Icons.Filled.Send,
                        onClick = { showShareToTelegram = true },
                    ),
                    SelectionAction(
                        label = if (allMarkedOffline) {
                            "Offline off"
                        } else {
                            "Offline on"
                        },
                        icon = OfflineSelectionIcon,
                        onClick = {
                            // One target for all: mixed
                            // selections turn fully on (or
                            // fully off), never half-flipped.
                            val target = !allMarkedOffline
                            markedFiles.forEach {
                                viewModel.setFileOffline(it, target)
                            }
                            marked = emptySet()
                        },
                    ),
                    SelectionAction(
                        label = "Move to Vault",
                        icon = Icons.Filled.Lock,
                        onClick = {
                            if (viewModel.vault.isUnlocked) {
                                val album = folders.firstOrNull {
                                    it.chatId == markedFiles.first().chatId
                                }?.name ?: ""
                                viewModel.vault.importTeleVaultFiles(
                                    markedFiles, album,
                                )
                                marked = emptySet()
                                viewModel.showNotice(
                                    "Moving to Vault — watch it in the Vault.",
                                )
                            } else {
                                viewModel.showNotice(
                                    "Open the Vault (Home > Private Vault) " +
                                    "and unlock it " +
                                        "first, then move files in. If " +
                                        "auto-lock is Immediately, " +
                                        "leaving the Vault locks it - " +
                                        "add from inside the Vault, or " +
                                        "set auto-lock to 1 minute in " +
                                        "Vault Settings.",
                                )
                            }
                        },
                    ),
                ),
            )
        } else if (visible.isNotEmpty() && !cloudHeaderState.collapsed) {
            // Hint folds away with the header while scrolling, so
            // the photos keep the space it would take.
            Text(
                "Long-press a photo/video/file to select it for delete, " +
                    "rename, download or share.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (visible.isEmpty()) {
            Text(
                when {
                    indexLoading -> "Loading your files…"
                    folders.isEmpty() ->
                        "No folders yet. Tap Upload — folders are " +
                            "made from your phone folders — or tap " +
                            "New folder to make one by name."
                    kind == MediaKind.Photo -> "No photos yet. Tap Upload to add some."
                    kind == MediaKind.Video -> "No videos yet. Tap Upload to add some."
                    else -> "No files yet. Tap Upload to add some."
                },
            )
        } else {
Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = galleryGridState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                // weight(1f), not fillMaxSize: the grid takes the
                // remaining space instead of squeezing the cards
                // and filter rows above it.
                modifier = Modifier.fillMaxSize(),
            ) {
                grouped.forEach { (_, dayFiles) ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            dayLabel(dayFiles.first().epochSeconds),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    items(dayFiles, key = { "${it.chatId}:${it.messageId}" }) { file ->
                        GalleryCell(
                            viewModel = viewModel,
                            file = file,
                            marked = fileKey(file) in marked,
                            onClick = {
                                if (marked.isNotEmpty()) {
                                    toggleMarked(file)
                                } else {
                                    selected = file
                                }
                            },
                            onLongClick = { toggleMarked(file) },
                        )
                    }
                }
            }
    FastScrollThumb(galleryGridState) { index ->
                    val approx = if (visible.isEmpty()) {
                        null
                    } else {
                        visible[(index.toLong() * visible.size /
                            galleryGridState.layoutInfo.totalItemsCount
                                .coerceAtLeast(1)).toInt()
                            .coerceIn(0, visible.size - 1)]
                    }
                    approx?.let { dayLabel(it.epochSeconds) } ?: ""
                }
}
        }
    }

    if (showNewFolder) {
        NameDialog(
            title = "New folder",
            initial = "",
            confirmLabel = "Create",
            validate = { name ->
                if (folders.any {
                        it.name.equals(name.trim(), ignoreCase = true)
                    }
                ) {
                    "A folder with that name already exists."
                } else {
                    null
                }
            },
            onDismiss = { showNewFolder = false },
            onConfirm = { name ->
                showNewFolder = false
                viewModel.repository.createFolder(name)
                viewModel.showNotice(
                    "Creating folder '${name.trim()}'…",
                )
            },
        )
    }

    if (showMediaPicker) {
        MediaPickerDialog(
            viewModel = viewModel,
            destinationFolderName = "",
            sourceRouting = true,
            onDismiss = {
                showMediaPicker = false
                pendingMediaItems = emptyList()
            },
            onUploadMedia = { items ->
                showMediaPicker = false
                pendingMediaItems = emptyList()
                if (items.isNotEmpty()) {
                    viewModel.onMediaPickedForUpload(items)
                }
            },
            onChooseFiles = { markedItems ->
                // In-app browser first: the system picker
                // silently never opened on HyperOS (0.4.3).
                // The media picker stays open underneath, so
                // cancelling Files returns to it with the marked
                // photos/videos intact.
                pendingMediaItems = markedItems
                showDocumentPicker = true
            },
        )
    }

    if (showDocumentPicker) {
        InAppFilePickerDialog(
            title = if (pendingMediaItems.isEmpty()) {
                "Upload files"
            } else {
                "Upload files (+${pendingMediaItems.size} " +
                    "marked photo/video)"
            },
            confirmLabel = "Upload",
            sourceRouting = true,
            externalNotice = phonePickerNotice,
            onDismiss = {
                // Back to the media picker underneath (marked
                // photos/videos still selected), or to Cloud.
                showDocumentPicker = false
                pendingMediaItems = emptyList()
                pendingLocalFiles = emptyList()
                phonePickerNotice = null
            },
            onPicked = { files ->
                showDocumentPicker = false
                showMediaPicker = false
                viewModel.onMixedPickedForUpload(
                    media = pendingMediaItems,
                    localFiles = files,
                )
                pendingMediaItems = emptyList()
                pendingLocalFiles = emptyList()
                phonePickerNotice = null
            },
            onUseSystemPicker = { tickedFiles ->
                // Keep this sheet open underneath the phone
                // picker: cancelling there returns here with the
                // ticked selection intact. Ticked files upload
                // together with the phone-picked ones.
                pendingLocalFiles = tickedFiles
                phonePickerNotice = null
                documentPickerLaunchedAt =
                    System.currentTimeMillis()
                runCatching {
                    picker.launch(documentPickerMimeTypes())
                }.onFailure { e ->
                    Diagnostics.log(
                        "gallery",
                        "document picker launch failed: " +
                            "${e.javaClass.simpleName}: " +
                            "${e.message}",
                    )
                    phonePickerNotice =
                        "The phone picker could not open. " +
                            "Nothing was uploaded — your " +
                            "selection in this sheet is still " +
                            "here; tick files here instead."
                }
            },
        )
    }

    if (showFolderBrowser) {
        FolderBrowserDialog(
            onDismiss = { showFolderBrowser = false },
            onUploadFolder = { dir ->
                showFolderBrowser = false
                viewModel.onFolderPathPicked(dir)
            },
            onUseSystemPicker = {
                showFolderBrowser = false
                runCatching { folderPicker.launch(null) }
                    .onFailure { e ->
                        Diagnostics.log(
                            "gallery",
                            "folder picker launch failed: " +
                                "${e.javaClass.simpleName}: " +
                                "${e.message}",
                        )
                        viewModel.showNotice(
                            "The folder picker could not open. " +
                                "Nothing was uploaded — try again.",
                        )
                    }
            },
        )
    }

    if (showDeleteConfirm && markedFiles.isNotEmpty()) {
        DeleteFilesDialog(
            files = markedFiles,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                viewModel.deleteFiles(markedFiles)
                marked = emptySet()
            },
        )
    }

    if (showShareToTelegram && markedFiles.isNotEmpty()) {
        ShareToTelegramDialog(
            viewModel = viewModel,
            files = markedFiles,
            onDismiss = { showShareToTelegram = false },
        )
    }

    renameTarget?.let { file ->
        NameDialog(
            title = "Rename file",
            initial = file.name,
            confirmLabel = "Rename",
            label = "File name",
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                renameTarget = null
                marked = emptySet()
                viewModel.renameFile(file, newName)
            },
        )
    }

    detailsTarget?.let { file ->
        FileDetailsDialog(
            file = file,
            folderName = folders.firstOrNull { it.chatId == file.chatId }?.name,
            onDismiss = { detailsTarget = null },
        )
    }

    selected?.let { file ->
        // Full-screen viewer over the visible list: swipe moves
        // through exactly what the grid showed.
        val freshByKey = files.associateBy { it.chatId to it.messageId }
        val viewerFiles = visible.map {
            freshByKey[it.chatId to it.messageId] ?: it
        }.ifEmpty { listOf(file) }
        FullScreenFileViewer(
            viewModel = viewModel,
            files = viewerFiles,
            initialFile = file,
            folderNameOf = { f ->
                folders.firstOrNull { it.chatId == f.chatId }?.name
            },
            onClose = { selected = null },
        )
    }
}

@Composable
internal fun DeleteFilesDialog(
    files: List<FileEntity>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (files.size == 1) "Delete '${files.first().name}'?"
                else "Delete ${files.size} files?",
            )
        },
        text = {
            Text(
                "Move " +
                    if (files.size == 1) "this file" else "these files" +
                    " to Trash? Trash keeps files for 30 days, then deletes " +
                    "them permanently from Telegram (split files lose every " +
                    "part). You can restore from Settings > Trash. " +
                    "Auto Backup will not re-upload a trashed file. " +
                    "The original on your phone, if it still exists, is not touched.",
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text("Move to Trash") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun FileDetailsDialog(
    file: FileEntity,
    folderName: String?,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Details") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(file.name, style = MaterialTheme.typography.titleSmall)
                Text("Size: ${formatBytes(file.sizeBytes)}")
                Text("Date: ${dayLabel(file.epochSeconds)}")
                if (folderName != null) Text("Folder: $folderName")
                if (file.relativePath.isNotBlank()) {
                    Text("Inside folder: ${file.relativePath}/")
                }
                Text("Type: ${file.mimeType}")
                if (file.durationSeconds > 0) {
                    Text("Duration: ${formatDuration(file.durationSeconds)}")
                }
                if (file.partCount > 1) {
                    Text("Stored in ${file.partsPresent}/${file.partCount} parts")
                }
                if (file.sha256.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            "SHA-256: ${file.sha256}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

/**
 * Direct-path folder browser for folder upload (All files access).
 * TeleVault is a private owner+friends app, not a Play Store release,
 * so MANAGE_EXTERNAL_STORAGE is used deliberately; the system SAF
 * picker stays available as a fallback.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderBrowserDialog(
    onDismiss: () -> Unit,
    onUploadFolder: (File) -> Unit,
    onUseSystemPicker: () -> Unit,
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableStateOf(0) }
    val hasAllFilesAccess = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            // No All-files-access toggle pre-Android 11: the legacy
            // runtime permission decides, honestly.
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }
    val legacyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }
    val storageRoot = remember { Environment.getExternalStorageDirectory() }
    var currentDir by remember { mutableStateOf(storageRoot) }
    var showLargeConfirm by remember { mutableStateOf(false) }

    // Listing + counting walk the filesystem: IO only. Doing this in
    // composition (main thread) at the storage root — 10,017 files on
    // the test phone — is an ANR. Hidden folders never show; known
    // media folders (DCIM, Pictures, Movies, Download…) come first.
    data class Listing(val subDirs: List<File>, val fileCount: Int)
    val listing by produceState<Listing?>(
        null, currentDir, hasAllFilesAccess, refreshTick,
    ) {
        value = null
        if (!hasAllFilesAccess) return@produceState
        value = withContext(Dispatchers.IO) {
            val dirs = currentDir.listFiles()
                ?.filter { it.isDirectory && !FmSafety.isSymlink(it) }
                ?: emptyList()
            // Iterative count: never follows a symlinked folder,
            // each canonical directory once (no symlink cycles).
            val count = runCatching {
                var total = 0
                val visited = HashSet<String>()
                val stack = ArrayDeque<Pair<File, Int>>()
                stack.addLast(currentDir to 0)
                var guard = 0
                while (stack.isNotEmpty() && guard++ < 500_000) {
                    val (dir, depth) = stack.removeLast()
                    if (depth > 64) continue
                    if (!visited.add(FmSafety.canonical(dir).path)) continue
                    dir.listFiles()?.forEach { child ->
                        when {
                            FmSafety.isSymlink(child) -> {
                                if (child.isFile) total++
                            }
                            child.isDirectory -> {
                                if (!GalleryLogic.isHiddenFolder(child.name)) {
                                    stack.addLast(child to depth + 1)
                                }
                            }
                            child.isFile -> total++
                        }
                    }
                }
                total
            }.getOrDefault(0)
            Listing(GalleryLogic.sortPickerFolders(dirs), count)
        }
    }
    val isRoot = GalleryLogic.isStorageRoot(currentDir, storageRoot)
    val fileCountHere = listing?.fileCount ?: 0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload a folder") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!hasAllFilesAccess) {
                    Text(
                        "To browse and upload any folder on the phone, " +
                            "TeleVault needs \"All files access\". Tap below, " +
                            "turn it on for TeleVault, then come back and " +
                            "tap \"I granted it\".",
                    )
                    Text(
                        "ফোনের যেকোনো ফোল্ডার আপলোড করতে \"All files access\" " +
                            "অনুমতি লাগবে — নিচের বোতামে গিয়ে TeleVault-এর " +
                            "জন্য চালু করে ফিরে আসুন।",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            if (Build.VERSION.SDK_INT < 30) {
                                legacyPermission.launch(
                                    arrayOf(
                                        android.Manifest.permission
                                            .READ_EXTERNAL_STORAGE,
                                        android.Manifest.permission
                                            .WRITE_EXTERNAL_STORAGE,
                                    ),
                                )
                            } else {
                                openAllFilesAccessSettings(context)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (Build.VERSION.SDK_INT < 30) {
                                "Allow storage permission"
                            } else {
                                "Grant All files access"
                            },
                        )
                    }
                    OutlinedButton(
                        onClick = { refreshTick++ },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("I granted it") }
                    OutlinedButton(
                        onClick = onUseSystemPicker,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Use system folder picker instead") }
                } else {
                    Text(
                        currentDir.absolutePath,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    when {
                        listing == null -> Text(
                            "Loading folders…",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        isRoot -> Text(
                            "This is the phone's main storage. Uploading " +
                                "the whole storage is blocked — open a " +
                                "specific folder below (for example DCIM " +
                                "or Download) and upload that instead. " +
                                "($fileCountHere files live here in total.)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        else -> Text(
                            "$fileCountHere file(s) in this folder including " +
                                "subfolders (hidden folders are skipped). They " +
                                "upload into a TeleVault folder named " +
                                "\"${currentDir.name}\".",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (!isRoot) {
                        OutlinedButton(
                            onClick = {
                                currentDir.parentFile?.let { currentDir = it }
                            },
                        ) { Text("Up one folder") }
                    }
                    listing?.subDirs?.forEach { dir ->
                        TextButton(
                            onClick = { currentDir = dir },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                dir.name,
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (listing != null && listing!!.subDirs.isEmpty()) {
                        Text(
                            "No subfolders here.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (hasAllFilesAccess) {
                Button(
                    onClick = {
                        if (GalleryLogic.needsLargeFolderConfirmation(fileCountHere)) {
                            showLargeConfirm = true
                        } else {
                            onUploadFolder(currentDir)
                        }
                    },
                    // Never the storage root, never while counting.
                    enabled = !isRoot && listing != null && fileCountHere > 0,
                ) { Text("Upload this folder") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )

    if (showLargeConfirm) {
        AlertDialog(
            onDismissRequest = { showLargeConfirm = false },
            title = { Text("Upload $fileCountHere files?") },
            text = {
                Text(
                    "\"${currentDir.name}\" contains $fileCountHere files " +
                        "including subfolders. They will all upload into " +
                        "a TeleVault folder named \"${currentDir.name}\". " +
                        "Files already on Telegram are skipped " +
                        "automatically. Continue?",
                )
            },
            confirmButton = {
                Button(onClick = {
                    showLargeConfirm = false
                    onUploadFolder(currentDir)
                }) { Text("Yes, upload all") }
            },
            dismissButton = {
                TextButton(onClick = { showLargeConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

internal fun openAllFilesAccessSettings(context: android.content.Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}

internal fun shareFiles(
    context: android.content.Context,
    files: List<Pair<String, String>>,
) {
    if (files.isEmpty()) return
    runCatching {
        val uris = files.map { (path, _) ->
            FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", File(path),
            )
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = files.first().second.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Share file"))
    }.onFailure {
        Diagnostics.log("share", "share failed: ${it.message}")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GalleryCell(
    viewModel: AppViewModel,
    file: FileEntity,
    marked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    extraLine: String? = null,
) {
    val kind = mediaKindOf(file.mimeType, file.name)
    val thumbPath by produceState<String?>(
        null, file.chatId, file.messageId, file.thumbPath, file.thumbTdFileId,
    ) {
        value = runCatching { viewModel.ensureThumbnail(file) }.getOrNull()
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = if (marked) 3.dp else 1.dp,
                color = if (marked) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
                shape = RoundedCornerShape(16.dp),
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        val bitmap = rememberBitmap(thumbPath)
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = file.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                when (kind) {
                    MediaKind.Photo -> "Photo"
                    MediaKind.Video -> "Video"
                    MediaKind.File -> "File"
                },
                modifier = Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (kind == MediaKind.Video) {
            Text(
                if (file.durationSeconds > 0) {
                    "▶ ${formatDuration(file.durationSeconds)}"
                } else {
                    "▶"
                },
                color = Color.White,
                fontSize = 10.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
        if (marked) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .size(22.dp)
                    .background(
                        MaterialTheme.colorScheme.primary,
                        RoundedCornerShape(11.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontSize = 13.sp)
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text(
                file.name,
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(formatBytes(file.sizeBytes))
                    if (file.partCount > 1) {
                        append(" • ${file.partsPresent}/${file.partCount} parts")
                    }
                    if (kind == MediaKind.Video && file.durationSeconds > 0) {
                        append(" • ")
                        append(formatDuration(file.durationSeconds))
                    }
                },
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
            )
            if (extraLine != null) {
                Text(
                    extraLine,
                    color = Color.White,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal fun openExternally(context: android.content.Context, path: String, mimeType: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", File(path),
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open file"))
    }.onFailure {
        Diagnostics.log("open", "no app to open file: ${it.message}")
    }
}

/** Folders screen view modes (0.5.9), persisted in UI prefs. */
private enum class FolderView(val label: String) {
    Grid("Grid"), List("List"), Card("Card"),
}

/** Folders screen sort modes (0.5.9), persisted in UI prefs. */
private enum class FolderSort(val label: String) {
    Name("Name"),
    Count("Most files"),
    Size("Largest"),
    Recent("Recent"),
}

@Composable
private fun FoldersScreen(
    viewModel: AppViewModel,
    onOpenFolder: (MediaKind, Long) -> Unit,
) {
    val context = LocalContext.current
    val foldersState by viewModel.folders.collectAsState()
    val filesState by viewModel.files.collectAsState()
    val folders = foldersState ?: emptyList()
    val files = filesState ?: emptyList()
    var showCreate by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FolderEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<FolderEntity?>(null) }
    var shareTarget by remember { mutableStateOf<FolderEntity?>(null) }
    var coverTarget by remember { mutableStateOf<FolderEntity?>(null) }

    // View + sort choices survive restart (same prefs file as theme).
    val prefs = remember {
        context.applicationContext.getSharedPreferences(
            "televault_ui_prefs", android.content.Context.MODE_PRIVATE,
        )
    }
    var viewName by rememberSaveable {
        mutableStateOf(
            prefs.getString("folders_view", null)
                ?.takeIf { name -> FolderView.entries.any { it.name == name } }
                ?: FolderView.Grid.name,
        )
    }
    val view = FolderView.valueOf(viewName)
    var sortName by rememberSaveable {
        mutableStateOf(
            prefs.getString("folders_sort", null)
                ?.takeIf { name -> FolderSort.entries.any { it.name == name } }
                ?: FolderSort.Name.name,
        )
    }
    val sort = FolderSort.valueOf(sortName)
    var sortMenuOpen by remember { mutableStateOf(false) }

    // Per-folder stats computed once per index change, not per card.
    val stats = remember(files) {
        files.groupBy { it.chatId }.mapValues { (_, folderFiles) ->
            FolderStats(
                count = folderFiles.size,
                sizeBytes = folderFiles.sumOf { it.sizeBytes },
                latestEpoch = folderFiles.maxOfOrNull { it.epochSeconds } ?: 0L,
                coverThumbPath = folderFiles.firstOrNull {
                    mediaKindOf(it.mimeType, it.name) == MediaKind.Photo &&
                        !it.thumbPath.isNullOrEmpty()
                }?.thumbPath,
                dominantKind = folderFiles
                    .groupingBy { mediaKindOf(it.mimeType, it.name) }
                    .eachCount()
                    .maxByOrNull { it.value }?.key ?: MediaKind.Photo,
            )
        }
    }
    fun statsOf(folder: FolderEntity) = stats[folder.chatId] ?: FolderStats()
    val sorted = remember(folders, stats, sort) {
        when (sort) {
            FolderSort.Name ->
                folders.sortedBy { it.name.lowercase() }
            FolderSort.Count ->
                folders.sortedWith(
                    compareByDescending<FolderEntity> { statsOf(it).count }
                        .thenBy { it.name.lowercase() },
                )
            FolderSort.Size ->
                folders.sortedWith(
                    compareByDescending<FolderEntity> { statsOf(it).sizeBytes }
                        .thenBy { it.name.lowercase() },
                )
            FolderSort.Recent ->
                folders.sortedWith(
                    compareByDescending<FolderEntity> {
                        maxOf(statsOf(it).latestEpoch, it.createdAtEpochSeconds)
                    }.thenBy { it.name.lowercase() },
                )
        }
    }

    fun openFolder(folder: FolderEntity) {
        // "(Photos)"/"(Videos)" backup folders open on their kind;
        // anything else opens on the kind most of its files are.
        val kind = when {
            folder.name.endsWith("(Videos)", ignoreCase = true) ->
                MediaKind.Video
            folder.name.endsWith("(Photos)", ignoreCase = true) ->
                MediaKind.Photo
            else -> statsOf(folder).dominantKind
        }
        onOpenFolder(kind, folder.chatId)
    }

    // Saveable (1.0.10): opening a folder and pressing Back must
    // land on the same scroll position, not the top. The tab
    // state holder only retains saveable state.
    val foldersGridState = rememberSaveable(
        saver = LazyGridState.Saver,
    ) { LazyGridState() }
    LazyVerticalGrid(
        columns = GridCells.Fixed(if (view == FolderView.Grid) 2 else 1),
        state = foldersGridState,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = { showCreate = true }) {
                        Text("New folder")
                    }
                    OutlinedButton(
                        onClick = { viewModel.repository.refreshFolders() },
                    ) { Text("Refresh / rescan") }
                }
                // Slim view switcher + sort: content keeps the space.
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FolderView.entries.forEach { option ->
                        FilterChip(
                            selected = view == option,
                            onClick = {
                                viewName = option.name
                                prefs.edit()
                                    .putString("folders_view", option.name)
                                    .apply()
                            },
                            label = { Text(option.label) },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Box {
                        TextButton(onClick = { sortMenuOpen = true }) {
                            Text("Sort: ${sort.label}")
                        }
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false },
                        ) {
                            FolderSort.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (option == sort) {
                                                "✓ ${option.label}"
                                            } else {
                                                option.label
                                            },
                                        )
                                    },
                                    onClick = {
                                        sortName = option.name
                                        prefs.edit()
                                            .putString(
                                                "folders_sort", option.name,
                                            )
                                            .apply()
                                        sortMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
                if (foldersState == null) {
                    Text("Loading your folders…")
                } else if (folders.isEmpty()) {
                    Text(
                        "No folders yet — they are being set up, " +
                            "or tap New folder.",
                    )
                }
            }
        }
        items(sorted, key = { it.chatId }) { folder ->
            val folderStats = statsOf(folder)
            val menu: @Composable () -> Unit = {
                FolderActionsMenu(
                    folder = folder,
                    onOpen = { openFolder(folder) },
                    onRename = { renameTarget = folder },
                    onCover = { coverTarget = folder },
                    onShare = { shareTarget = folder },
                    onToggleOffline = {
                        viewModel.setFolderOffline(folder, !folder.offline)
                    },
                    onDelete = { deleteTarget = folder },
                )
            }
            when (view) {
                FolderView.Grid -> FolderGridCard(
                    folder, folderStats,
                    onOpen = { openFolder(folder) }, menu = menu,
                )
                FolderView.List -> FolderListRow(
                    folder, folderStats,
                    onOpen = { openFolder(folder) }, menu = menu,
                )
                FolderView.Card -> FolderBigCard(
                    folder, folderStats,
                    onOpen = { openFolder(folder) }, menu = menu,
                )
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(
                "Tap a folder to open it in Cloud. Each folder is a " +
                    "private Telegram channel in your own account. " +
                    "Deleting a folder deletes that channel and its files.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showCreate) {
        NameDialog(
            title = "New folder",
            initial = "",
            confirmLabel = "Create",
            validate = { name ->
                if (folders.any {
                        it.name.equals(name.trim(), ignoreCase = true)
                    }
                ) {
                    "A folder with that name already exists."
                } else {
                    null
                }
            },
            onDismiss = { showCreate = false },
            onConfirm = {
                showCreate = false
                viewModel.repository.createFolder(it)
            },
        )
    }
    renameTarget?.let { folder ->
        NameDialog(
            title = "Rename folder",
            initial = folder.name,
            confirmLabel = "Rename",
            validate = { name ->
                if (folders.any {
                        it.chatId != folder.chatId &&
                            it.name.equals(name.trim(), ignoreCase = true)
                    }
                ) {
                    "A folder with that name already exists."
                } else {
                    null
                }
            },
            onDismiss = { renameTarget = null },
            onConfirm = {
                renameTarget = null
                viewModel.repository.renameFolder(folder.chatId, it)
            },
        )
    }
    deleteTarget?.let { folder ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete folder?") },
            text = {
                Text(
                    "\"${folder.name}\" and all files in it will be permanently " +
                        "deleted from Telegram. Folder delete does not go to " +
                        "Trash, so this cannot be undone. If this is an Auto Backup folder and " +
                        "its source folder is still ticked in Settings, the next " +
                        "backup will recreate it and re-upload — untick the " +
                        "source folder first to remove it for good.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    deleteTarget = null
                    viewModel.repository.deleteFolder(folder.chatId)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
        )
    }
    shareTarget?.let { folder ->
        FolderShareDialog(
            viewModel = viewModel,
            folder = folder,
            onDismiss = { shareTarget = null },
        )
    }
    coverTarget?.let { folder ->
        FolderCoverDialog(
            viewModel = viewModel,
            folder = folder,
            onDismiss = { coverTarget = null },
        )
    }
}

private data class FolderStats(
    val count: Int = 0,
    val sizeBytes: Long = 0,
    val latestEpoch: Long = 0,
    val coverThumbPath: String? = null,
    val dominantKind: MediaKind = MediaKind.Photo,
)

private fun folderSubtitle(folder: FolderEntity, stats: FolderStats): String =
    "${stats.count} file(s) • " + formatBytes(stats.sizeBytes) +
        (if (folder.offline) " • Offline" else "") +
        (if (folder.shared) " • Shared" else "")

/** ⋮ menu holding every folder action, so cards stay slim. */
@Composable
private fun FolderActionsMenu(
    folder: FolderEntity,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onCover: () -> Unit,
    onShare: () -> Unit,
    onToggleOffline: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = "Folder options for ${folder.name}",
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Open") },
                onClick = { open = false; onOpen() },
            )
            DropdownMenuItem(
                text = { Text("Rename") },
                onClick = { open = false; onRename() },
            )
            DropdownMenuItem(
                text = { Text("Cover") },
                onClick = { open = false; onCover() },
            )
            DropdownMenuItem(
                text = { Text("Share") },
                onClick = { open = false; onShare() },
            )
            DropdownMenuItem(
                text = {
                    Text(
                        if (folder.offline) {
                            "Remove offline"
                        } else {
                            "Make available offline"
                        },
                    )
                },
                onClick = { open = false; onToggleOffline() },
            )
            DropdownMenuItem(
                text = {
                    Text(
                        "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = { open = false; onDelete() },
            )
        }
    }
}

@Composable
private fun FolderCover(
    folder: FolderEntity,
    stats: FolderStats,
    modifier: Modifier,
) {
    val bitmap = rememberBitmap(folder.coverThumbPath ?: stats.coverThumbPath)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = folder.name,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(
                MaterialTheme.colorScheme.primaryContainer,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "DIR",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun folderCardColors() = CardDefaults.cardColors(
    containerColor = MaterialTheme.colorScheme.surface,
    contentColor = MaterialTheme.colorScheme.onSurface,
)

@Composable
private fun FolderGridCard(
    folder: FolderEntity,
    stats: FolderStats,
    onOpen: () -> Unit,
    menu: @Composable () -> Unit,
) {
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = folderCardColors(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column {
            FolderCover(
                folder, stats,
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        folder.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        folderSubtitle(folder, stats),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                menu()
            }
        }
    }
}

@Composable
private fun FolderListRow(
    folder: FolderEntity,
    stats: FolderStats,
    onOpen: () -> Unit,
    menu: @Composable () -> Unit,
) {
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = folderCardColors(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp),
        ) {
            FolderCover(
                folder, stats,
                Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    folder.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    folderSubtitle(folder, stats),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            menu()
        }
    }
}

@Composable
private fun FolderBigCard(
    folder: FolderEntity,
    stats: FolderStats,
    onOpen: () -> Unit,
    menu: @Composable () -> Unit,
) {
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = folderCardColors(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FolderCover(
                folder, stats,
                Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(RoundedCornerShape(16.dp)),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        folder.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        folderSubtitle(folder, stats),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                menu()
            }
        }
    }
}

@Composable
internal fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    label: String = "Folder name",
    validate: (String) -> String? = { null },
) {
    var name by remember { mutableStateOf(initial) }
    val error = if (name == initial && initial.isNotEmpty()) {
        null
    } else {
        validate(name)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(label) },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank() && error == null,
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Account + settings hub (0.4.8, reorganised). Reached only
 * from the Home avatar. The main screen is short: profile card
 * on top, then grouped sections of icon rows; long forms live
 * on sub-screens that Back returns from. Nothing was removed:
 * dashboard, trash, offline, restore, auto backup, theme,
 * vault, accounts, API keys, diagnostics, guide, log out and
 * reset are all still here.
 */
@Composable
private fun SettingsScreen(
    viewModel: AppViewModel,
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    onBack: (() -> Unit)? = null,
    onOpenVault: () -> Unit = {},
    onOpenCloud: (MediaKind, Long?) -> Unit = { _, _ -> },
    onOpenThisMonth: () -> Unit = {},
) {
    val me by viewModel.repository.me.collectAsState()
    val connection by viewModel.repository.connection.collectAsState()
    val authStuck by viewModel.repository.authStuck.collectAsState()
    val switchTargetName by viewModel.repository
        .switchTargetName.collectAsState()
    val filesState by viewModel.files.collectAsState()
    val foldersState by viewModel.folders.collectAsState()
    val trash by viewModel.trashFiles.collectAsState()
    val backup by viewModel.backupSettings.collectAsState()
    val offlineSyncMode by viewModel.repository
        .offlineSyncSettings.mode.collectAsState()
    val offlinePending by viewModel.repository.offlinePending
        .collectAsState()
    val accounts by viewModel.accounts.collectAsState()
    val vaultState by viewModel.vault.state.collectAsState()
    val liveFiles = (filesState ?: emptyList())
        .filter { it.trashedAtMs == 0L }
    val offlineFiles = liveFiles.filter {
        app.televault.core.RestoreLogic.isOfflineAvailable(
            it.offline, it.localPath,
        )
    }
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmLogout by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val versionName = remember {
        runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: ""
    }

    // Hoisted BEFORE the sub-page early return below: when the
    // scroll state lived inside the main Column, opening a
    // sub-page disposed it and Back landed at the top of Settings
    // instead of where the user had scrolled to.
    val settingsScrollState = rememberSaveable(
        saver = ScrollState.Saver,
    ) { ScrollState(0) }

    BackHandler(enabled = page != null) { page = null }

    if (page != null) {
        SettingsSubScreen(
            title = when (page) {
                "dashboard" -> "Storage dashboard"
                "trash" -> "Trash"
                "offline" -> "Offline files"
                "offlineSync" -> "Offline downloads"
                "restore" -> "Restore"
                "backup" -> "Auto Backup"
                "theme" -> "Theme"
                "accounts" -> "Accounts"
                "apikeys" -> "API keys"
                "diagnostics" -> "Diagnostics"
                "guide" -> "Guide"
                else -> "Settings"
            },
            onBack = { page = null },
            scrollable = page != "offline",
        ) {
            when (page) {
                "dashboard" -> DashboardCard(
                    viewModel,
                    onOpenKind = { kind -> onOpenCloud(kind, null) },
                    onOpenFolder = { chatId ->
                        // Keep current kind? Folder may hold any
                        // kind; Photos is Cloud's home view, but a
                        // folder of videos would look empty, so
                        // open the kind that folder actually has.
                        val folderFiles = liveFiles.filter {
                            it.chatId == chatId
                        }
                        val kind = folderFiles
                            .groupingBy {
                                mediaKindOf(it.mimeType, it.name)
                            }
                            .eachCount()
                            .maxByOrNull { it.value }?.key
                            ?: MediaKind.Photo
                        onOpenCloud(kind, chatId)
                    },
                    onOpenTrash = { page = "trash" },
                    onOpenOffline = { page = "offline" },
                    onOpenThisMonth = onOpenThisMonth,
                )
                "trash" -> TrashCard(viewModel)
                "offline" -> OfflineFilesCard(viewModel, offlineFiles, foldersState ?: emptyList())
                "offlineSync" -> OfflineSyncCard(viewModel)
                "restore" -> RestoreCard(viewModel)
                "backup" -> AutoBackupCard(viewModel)
                "theme" -> ThemePickerCard(themeChoice, onThemeChange)
                "accounts" -> AccountsCard(viewModel)
                "apikeys" -> ApiKeysCard(viewModel)
                "diagnostics" -> DiagnosticsCard()
                "guide" -> GuideCard()
            }
        }
        return
    }

    Column(
        modifier = Modifier.verticalScroll(settingsScrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(32.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { onBack() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("←", style = MaterialTheme.typography.titleMedium)
                Text("Home", style = MaterialTheme.typography.labelLarge)
            }
        }
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        // ---- Profile ----
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
        ) {
            Column(
                Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    AccountAvatar(me, size = 64.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            app.televault.td.AuthWatchdogLogic
                                .profileTitle(
                                    me?.displayName,
                                    switchTargetName ?: accounts
                                        .firstOrNull { it.isActive }
                                        ?.displayName,
                                ),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val sub = listOfNotNull(
                            me?.username?.takeIf { it.isNotBlank() }
                                ?.let { "@$it" },
                            me?.phoneMasked?.takeIf {
                                it.isNotBlank() && it != "***"
                            },
                        ).joinToString(" · ")
                        if (sub.isNotBlank()) {
                            Text(
                                sub,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                            )
                        }
                        Text(
                            app.televault.td.AuthWatchdogLogic
                                .profileSubtitle(
                                    me?.displayName, me?.isPremium,
                                    authStuck,
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (connection == "Connected") {
                                    Color(0xFF22C55E)
                                } else {
                                    Color(0xFFF59E0B)
                                },
                            ),
                    )
                    Text(
                        connection,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (authStuck) {
                    Button(
                        onClick = {
                            viewModel.repository.retryConnection()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Retry connection") }
                }
                Text(
                    if (filesState == null || foldersState == null) {
                        "Loading your files…"
                    } else {
                        "${liveFiles.size} files · " +
                            "${foldersState?.size ?: 0} folders · " +
                            formatBytes(liveFiles.sumOf { it.sizeBytes }) +
                            " in your TeleVault cloud"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        // ---- Storage ----
        SectionLabel("STORAGE")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Star, "Storage dashboard",
                if (filesState == null) {
                    "Loading…"
                } else {
                    formatBytes(liveFiles.sumOf { it.sizeBytes }) +
                        " · ${liveFiles.size} files"
                },
            ) { page = "dashboard" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Delete, "Trash",
                "${trash.size} file(s) · kept 30 days",
            ) { page = "trash" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Phone, "Offline files",
                "${offlineFiles.size} file(s) · " +
                    formatBytes(offlineFiles.sumOf { it.sizeBytes }) +
                    " on this phone",
            ) { page = "offline" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Phone, "Offline downloads",
                offlineSyncMode.label +
                    (offlinePending?.takeIf { it.count > 0 }?.let {
                        " · ${it.count} file(s) (" +
                            formatBytes(it.totalBytes) + ") waiting"
                    } ?: ""),
            ) { page = "offlineSync" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Refresh, "Restore All",
                "Rebuild this phone from your Telegram folders",
            ) { page = "restore" }
        }

        // ---- Backup ----
        SectionLabel("BACKUP")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Send, "Auto Backup",
                if (backup.enabled) {
                    "On · ${backup.schedule.label} · " +
                        backup.network.label +
                        if (backup.chargingOnly) " · charging only" else ""
                } else {
                    "Off · tap to set up"
                },
            ) { page = "backup" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.List, "Folders to back up",
                "Choose which phone folders back up",
            ) { page = "backup" }
        }

        // ---- Appearance ----
        SectionLabel("APPEARANCE")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Star, "Theme",
                themeChoice.label,
            ) { page = "theme" }
        }

        // ---- Security ----
        SectionLabel("SECURITY")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Lock, "Private Vault",
                when (vaultState) {
                    is app.televault.vault.VaultState.NotSetup ->
                        "Not set up yet"
                    is app.televault.vault.VaultState.Unlocked ->
                        "Unlocked"
                    is app.televault.vault.VaultState.Locked ->
                        "Locked · PIN protected"
                    else -> "Encrypted on this phone · PIN"
                },
                darkIcon = true,
            ) { onOpenVault() }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Lock, "Recovery Key",
                "Kept on paper by you · manage inside the Vault",
            ) { onOpenVault() }
        }

        // ---- Accounts ----
        SectionLabel("ACCOUNTS")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Person, "Accounts",
                accounts.firstOrNull { it.isActive }?.displayName
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "Active: $it · ${accounts.size} account(s)" }
                    ?: "${accounts.size} account(s) · switch or add",
            ) { page = "accounts" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Settings, "API keys",
                "Your own api_id / api_hash for this account",
            ) { page = "apikeys" }
        }

        // ---- About ----
        SectionLabel("ABOUT")
        SettingsGroup {
            ClassyRow(
                Icons.Filled.Info, "Version",
                "TeleVault $versionName",
            )
            SettingsDivider()
            ClassyRow(
                Icons.Filled.Build, "Diagnostics",
                "Safe log for fixing problems",
            ) { page = "diagnostics" }
            SettingsDivider()
            ClassyRow(
                Icons.Filled.List, "Guide",
                "How TeleVault works, in short",
            ) { page = "guide" }
        }

        // ---- Danger zone ----
        SettingsGroup {
            DangerRow("Log out") { confirmLogout = true }
            SettingsDivider()
            ResetButton(viewModel, dangerRow = true)
        }
        Spacer(Modifier.height(8.dp))
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Log out?") },
            text = {
                Text(
                    "Your files stay on Telegram. Log in again " +
                        "any time to get them back.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmLogout = false
                    viewModel.repository.logOut()
                }) { Text("Log out") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** Grouped white card holding setting rows. */
@Composable
private fun SettingsGroup(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column { content() }
    }
}

@Composable
private fun SettingsDivider() {
    androidx.compose.material3.HorizontalDivider(
        Modifier.padding(start = 84.dp, end = 18.dp),
    )
}

/** Red row at the bottom of Settings (log out / reset). */
@Composable
private fun DangerRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/**
 * Sub-screen shell: back pill + title + content. [scrollable]
 * false for pages that own a lazy list (Offline files, 1.0.8):
 * a LazyColumn inside a verticalScroll Column gets unbounded
 * height and crashes, and composing 2000+ rows eagerly is what
 * made the old capped list crawl.
 */
@Composable
private fun SettingsSubScreen(
    title: String,
    onBack: () -> Unit,
    scrollable: Boolean = true,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = if (scrollable) {
            Modifier.verticalScroll(rememberScrollState())
        } else {
            Modifier.fillMaxSize()
        },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier
                .clip(RoundedCornerShape(32.dp))
                .background(MaterialTheme.colorScheme.surface)
                .clickable { onBack() }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("←", style = MaterialTheme.typography.titleMedium)
            Text("Settings", style = MaterialTheme.typography.labelLarge)
        }
        Text(title, style = MaterialTheme.typography.headlineSmall)
        if (scrollable) {
            content()
            Spacer(Modifier.height(8.dp))
        } else {
            Box(Modifier.weight(1f)) { content() }
        }
    }
}

/**
 * Files kept on this phone for offline use (1.0.9): All / Images /
 * Videos / Documents sections with counts, a fast-scroll slider
 * with date bubble on the long lists, long-press multi-select
 * (slim icon toolbar: select all, share, save to gallery, delete
 * the phone copies, details), and a header card that collapses
 * to one slim row as the items scroll up so content gets the
 * space. Lazy grid/list throughout: with 2000+ offline files
 * only visible items compose and thumbnails load through the
 * same chain as the Cloud grid (1.0.8).
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun OfflineFilesCard(
    viewModel: AppViewModel,
    offlineFiles: List<FileEntity>,
    folders: List<FolderEntity>,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<FileEntity?>(null) }
    var detailsTarget by remember { mutableStateOf<FileEntity?>(null) }
    var confirmRemoveSelected by remember { mutableStateOf(false) }
    var busyAction by remember { mutableStateOf(false) }
    val folderNameByChat = remember(folders) {
        folders.associate { it.chatId to it.name }
    }

    var sectionName by rememberSaveable {
        mutableStateOf(
            app.televault.core.GalleryLogic.OfflineSection.All.name,
        )
    }
    val section =
        app.televault.core.GalleryLogic.OfflineSection.entries
            .firstOrNull { it.name == sectionName }
            ?: app.televault.core.GalleryLogic.OfflineSection.All
    val counts = remember(offlineFiles) {
        app.televault.core.GalleryLogic.offlineSectionCounts(
            offlineFiles, { it.name }, { it.mimeType },
        )
    }
    val visible = remember(offlineFiles, section) {
        app.televault.core.GalleryLogic.offlineSection(
            offlineFiles, section, { it.name }, { it.mimeType },
        )
    }

    fun fileKey(file: FileEntity) =
        "${file.accountId}:${file.chatId}:${file.messageId}"

    var marked by remember { mutableStateOf<Set<String>>(emptySet()) }
    val markedFiles = remember(offlineFiles, marked) {
        offlineFiles.filter { fileKey(it) in marked }
    }
    // Selection belongs to the section it was made in (Cloud rule).
    LaunchedEffect(section) { marked = emptySet() }
    BackHandler(enabled = marked.isNotEmpty()) { marked = emptySet() }

    fun toggle(file: FileEntity) {
        val key = fileKey(file)
        marked = if (key in marked) marked - key else marked + key
    }

    fun shareSelected() {
        if (busyAction || markedFiles.isEmpty()) return
        busyAction = true
        val targets = markedFiles
        scope.launch {
            val downloaded = ArrayList<Pair<FileEntity, String>>()
            for (file in targets) {
                val path = runCatching {
                    viewModel.ensureDownloaded(file)
                }.getOrNull()
                if (path != null) downloaded += file to path
            }
            busyAction = false
            if (downloaded.isEmpty()) {
                viewModel.showNotice(
                    "Those files could not be prepared for sharing.",
                )
            } else {
                shareFiles(
                    context,
                    downloaded.map { (file, path) ->
                        path to file.mimeType
                    },
                )
            }
        }
    }

    fun openSelectedExternally() {
        val file = markedFiles.singleOrNull() ?: return
        if (busyAction) return
        busyAction = true
        scope.launch {
            val path = runCatching {
                viewModel.ensureDownloaded(file)
            }.getOrNull()
            busyAction = false
            if (path != null) {
                openExternally(context, path, file.mimeType)
            } else {
                viewModel.showNotice(
                    "That file could not be prepared to open.",
                )
            }
        }
    }

    val gridState = rememberLazyGridState()
    val listState =
        androidx.compose.foundation.lazy.rememberLazyListState()
    val headerState = rememberCollapsingHeaderState {
        if (section ==
            app.televault.core.GalleryLogic.OfflineSection.Documents
        ) {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.isScrollInProgress,
            )
        } else {
            Triple(
                gridState.firstVisibleItemIndex,
                gridState.firstVisibleItemScrollOffset,
                gridState.isScrollInProgress,
            )
        }
    }
    val scrolling = gridState.isScrollInProgress ||
        listState.isScrollInProgress

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CollapsingHeaderCard(
            state = headerState,
            title = "Offline files",
            slimSubtitle = "${section.label} • ${visible.size} " +
                "file(s) • " +
                formatBytes(visible.sumOf { it.sizeBytes }),
            expandLabel = "Show offline sections",
            collapseLabel = "Hide offline sections",
            slimActions = {
                if (visible.isNotEmpty()) {
                    HeaderIconButton(
                        label = "Select all in ${section.label}",
                        icon = SelectAllSelectionIcon,
                        onClick = {
                            marked =
                                visible.map { fileKey(it) }.toSet()
                        },
                    )
                }
            },
        ) {
            Text(
                "${offlineFiles.size} file(s) · " +
                    formatBytes(offlineFiles.sumOf { it.sizeBytes }) +
                    " on this phone. These open without internet. " +
                    "Long-press to select; deleting here removes " +
                    "only the copy on this phone — the Telegram " +
                    "copy stays.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                app.televault.core.GalleryLogic.OfflineSection
                    .entries.forEach { entry ->
                        FilterChip(
                            selected = section == entry,
                            onClick = { sectionName = entry.name },
                            label = {
                                Text(
                                    "${entry.label} " +
                                        "(${counts[entry] ?: 0})",
                                )
                            },
                        )
                    }
            }
        }

        if (markedFiles.isNotEmpty()) {
            SelectionToolbar(
                title = "${markedFiles.size} selected",
                busy = busyAction,
                collapseSignal = scrolling,
                primary = listOf(
                    SelectionAction(
                        label = "Select all",
                        icon = SelectAllSelectionIcon,
                        onClick = {
                            marked =
                                visible.map { fileKey(it) }.toSet()
                        },
                    ),
                    SelectionAction(
                        label = "Share",
                        icon = Icons.Filled.Share,
                        enabled = !busyAction,
                        onClick = { shareSelected() },
                    ),
                    SelectionAction(
                        label = "Save to gallery",
                        icon = DownloadSelectionIcon,
                        enabled = !busyAction,
                        onClick = {
                            viewModel.saveFilesToGallery(markedFiles)
                            marked = emptySet()
                        },
                    ),
                    SelectionAction(
                        label = "Delete offline copies",
                        icon = Icons.Filled.Delete,
                        destructive = true,
                        enabled = !busyAction,
                        onClick = { confirmRemoveSelected = true },
                    ),
                    SelectionAction(
                        label = "Clear selection",
                        icon = Icons.Filled.Close,
                        onClick = { marked = emptySet() },
                    ),
                ),
                more = listOf(
                    SelectionAction(
                        label = "Open",
                        icon = OpenSelectionIcon,
                        enabled = markedFiles.size == 1,
                        onClick = {
                            selected = markedFiles.firstOrNull()
                        },
                    ),
                    SelectionAction(
                        label = "Open externally",
                        icon = Icons.Filled.Send,
                        enabled = !busyAction &&
                            markedFiles.size == 1,
                        onClick = { openSelectedExternally() },
                    ),
                    SelectionAction(
                        label = "Details",
                        icon = Icons.Filled.Info,
                        enabled = markedFiles.size == 1,
                        onClick = {
                            detailsTarget =
                                markedFiles.firstOrNull()
                        },
                    ),
                ),
            )
        }

        Box(Modifier.weight(1f)) {
            when {
                visible.isEmpty() -> Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(28.dp),
                ) {
                    Text(
                        when (section) {
                            app.televault.core.GalleryLogic
                                .OfflineSection.All ->
                                "No offline files yet. " +
                                    "Long-press a file in Cloud " +
                                    "or Search and choose " +
                                    "\"Offline on\"."
                            app.televault.core.GalleryLogic
                                .OfflineSection.Images ->
                                "No offline images yet."
                            app.televault.core.GalleryLogic
                                .OfflineSection.Videos ->
                                "No offline videos yet."
                            app.televault.core.GalleryLogic
                                .OfflineSection.Documents ->
                                "No offline documents yet."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                        modifier = Modifier.padding(18.dp),
                    )
                }
                section == app.televault.core.GalleryLogic
                    .OfflineSection.Documents -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(end = 14.dp),
                        verticalArrangement =
                            Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            visible,
                            key = { fileKey(it) },
                        ) { file ->
                            OfflineFileRow(
                                viewModel = viewModel,
                                file = file,
                                folderName =
                                    folderNameByChat[file.chatId],
                                marked = fileKey(file) in marked,
                                selectionActive =
                                    marked.isNotEmpty(),
                                onOpen = {
                                    if (marked.isNotEmpty()) {
                                        toggle(file)
                                    } else {
                                        selected = file
                                    }
                                },
                                onLongClick = { toggle(file) },
                                onRemoveOffline = {
                                    viewModel.setFileOffline(
                                        file, false,
                                    )
                                },
                                onSaveToGallery = {
                                    viewModel.saveToGallery(file)
                                },
                            )
                        }
                    }
                    FastScrollThumb(listState) { index ->
                        visible.getOrNull(index)?.let {
                            dayLabel(it.epochSeconds)
                        } ?: ""
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(end = 14.dp),
                        horizontalArrangement =
                            Arrangement.spacedBy(6.dp),
                        verticalArrangement =
                            Arrangement.spacedBy(6.dp),
                    ) {
                        items(
                            visible,
                            key = { fileKey(it) },
                        ) { file ->
                            GalleryCell(
                                viewModel = viewModel,
                                file = file,
                                marked = fileKey(file) in marked,
                                onClick = {
                                    if (marked.isNotEmpty()) {
                                        toggle(file)
                                    } else {
                                        selected = file
                                    }
                                },
                                onLongClick = { toggle(file) },
                            )
                        }
                    }
                    FastScrollThumb(gridState) { index ->
                        visible.getOrNull(index)?.let {
                            dayLabel(it.epochSeconds)
                        } ?: ""
                    }
                }
            }
        }
    }

    if (confirmRemoveSelected) {
        AlertDialog(
            onDismissRequest = { confirmRemoveSelected = false },
            title = {
                Text(
                    "Delete ${markedFiles.size} offline " +
                        if (markedFiles.size == 1) {
                            "copy?"
                        } else {
                            "copies?"
                        },
                )
            },
            text = {
                Text(
                    "Only the copies on this phone are deleted " +
                        "(" +
                        formatBytes(
                            markedFiles.sumOf { it.sizeBytes },
                        ) +
                        "). The Telegram copies stay and can be " +
                        "downloaded again any time.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmRemoveSelected = false
                    viewModel.removeOfflineCopies(markedFiles)
                    marked = emptySet()
                }) { Text("Delete offline copies") }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRemoveSelected = false },
                ) { Text("Cancel") }
            },
        )
    }

    detailsTarget?.let { file ->
        FileDetailsDialog(
            file = file,
            folderName = folderNameByChat[file.chatId],
            onDismiss = { detailsTarget = null },
        )
    }

    selected?.let { file ->
        FullScreenFileViewer(
            viewModel = viewModel,
            files = visible.ifEmpty { listOf(file) },
            initialFile = file,
            folderNameOf = { f -> folderNameByChat[f.chatId] },
            onClose = { selected = null },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OfflineFileRow(
    viewModel: AppViewModel,
    file: FileEntity,
    folderName: String?,
    onOpen: () -> Unit,
    onRemoveOffline: () -> Unit,
    onSaveToGallery: () -> Unit = {},
    marked: Boolean = false,
    selectionActive: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    val kind = mediaKindOf(file.mimeType, file.name)
    var menuOpen by remember(file.chatId, file.messageId) {
        mutableStateOf(false)
    }
    var confirmRemove by remember(file.chatId, file.messageId) {
        mutableStateOf(false)
    }
    // Same thumbnail chain as the Cloud grid (1.0.8): local cache
    // -> Telegram server thumbnail -> phone original -> downloaded
    // copy. The old row decoded localPath/thumbPath directly and
    // never fell back: a stale phone-original path (or a thumbnail
    // never downloaded) left a permanent "Photo" placeholder even
    // though the thumbnail existed. Placeholder now means the
    // chain genuinely found nothing.
    val thumbPath by produceState<String?>(
        null, file.chatId, file.messageId, file.thumbPath,
        file.thumbTdFileId, file.localPath,
    ) {
        value = if (kind == MediaKind.File) {
            null
        } else {
            runCatching { viewModel.ensureThumbnail(file) }
                .getOrNull()
        }
    }
    val thumbBitmap = rememberBitmap(thumbPath, maxSize = 256)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = if (marked) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onOpen,
                    onLongClick = onLongClick ?: { menuOpen = true },
                )
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbBitmap != null) {
                    Image(
                        bitmap = thumbBitmap.asImageBitmap(),
                        contentDescription = file.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (kind == MediaKind.Video) {
                        Text(
                            "▶",
                            color = Color.White,
                            fontSize = 14.sp,
                            modifier = Modifier
                                .background(
                                    Color.Black.copy(alpha = 0.45f),
                                    CircleShape,
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                } else {
                    Text(
                        when (kind) {
                            MediaKind.Photo -> "Photo"
                            MediaKind.Video -> "▶"
                            MediaKind.File -> file.name
                                .substringAfterLast('.', "")
                                .uppercase(Locale.US)
                                .take(4)
                                .ifBlank { "File" }
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (marked) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(3.dp)
                            .size(20.dp)
                            .background(
                                MaterialTheme.colorScheme.primary,
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "✓",
                            color = MaterialTheme.colorScheme
                                .onPrimary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(formatBytes(file.sizeBytes))
                        if (kind == MediaKind.Video &&
                            file.durationSeconds > 0
                        ) {
                            append(" • ")
                            append(formatDuration(file.durationSeconds))
                        }
                        append(" • ")
                        append(dayLabel(file.epochSeconds))
                        if (!folderName.isNullOrBlank()) {
                            append(" • ")
                            append(folderName)
                        }
                        if (file.relativePath.isNotBlank()) {
                            append(" • ")
                            append(file.relativePath)
                            append("/")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                if (!selectionActive) {
                    Text(
                        "⋮",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { menuOpen = true }
                            .padding(
                                horizontal = 8.dp, vertical = 4.dp,
                            ),
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Open") },
                        onClick = {
                            menuOpen = false
                            onOpen()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (kind == MediaKind.File) {
                                    "Save to Download folder"
                                } else {
                                    "Save to gallery"
                                },
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onSaveToGallery()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Remove offline copy") },
                        onClick = {
                            menuOpen = false
                            confirmRemove = true
                        },
                    )
                }
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove offline copy?") },
            text = {
                Text(
                    "Only the copy on this phone is deleted. " +
                        "The Telegram copy stays and can be " +
                        "downloaded again any time.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmRemove = false
                    onRemoveOffline()
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** Restore All (also inside Accounts; same actions). */
@Composable
private fun RestoreCard(viewModel: AppViewModel) {
    val filesState by viewModel.files.collectAsState()
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RestoreSection(viewModel, filesState ?: emptyList())
        }
    }
}

/** Current account's API keys (collapsed form). */
@Composable
private fun ApiKeysCard(viewModel: AppViewModel) {
    val apiSource by viewModel.apiSource.collectAsState()
    val error by viewModel.setupError.collectAsState()
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var showReplaceKeys by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "API credentials: " + when (apiSource) {
                    ApiSource.Embedded -> "built into this private build"
                    ApiSource.Own -> "your own"
                    ApiSource.None -> "not set"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "This only changes the api_id/api_hash of the " +
                    "account you are using now. To add a different " +
                    "Telegram account, use Accounts.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!showReplaceKeys) {
                OutlinedButton(
                    onClick = { showReplaceKeys = true },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Replace current account's API keys…") }
            } else {
                Text(
                    "TeleVault works with your own api_id/api_hash " +
                        "from my.telegram.org (never share your " +
                        "api_hash). Replacing them signs you out " +
                        "locally; log in again afterwards. Your " +
                        "files stay on Telegram.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = apiId,
                    onValueChange = {
                        apiId = ApiCredentials.cleanApiIdInput(it)
                    },
                    label = { Text("api_id (number)") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiHash,
                    onValueChange = {
                        apiHash = ApiCredentials.cleanApiHashInput(it)
                    },
                    label = { Text("api_hash (32 characters)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = { viewModel.switchToOwnApi(apiId, apiHash) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (viewModel.hasEmbeddedApi) {
                            "Switch to my API keys"
                        } else {
                            "Replace my API keys"
                        },
                    )
                }
                if (viewModel.hasEmbeddedApi &&
                    apiSource != ApiSource.Embedded
                ) {
                    OutlinedButton(
                        onClick = { viewModel.switchToEmbeddedApi() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Switch back to this build's built-in keys") }
                }
                TextButton(
                    onClick = {
                        showReplaceKeys = false
                        apiId = ""
                        apiHash = ""
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cancel") }
            }
        }
    }
}

/** Short in-app guide. */
@Composable
private fun GuideCard() {
    // Phase 6 user guide (1.0.0): Bangla + English, honest limits.
    var bangla by rememberSaveable { mutableStateOf(true) }
    val sections: List<Pair<String, String>> = if (bangla) {
        listOf(
            "TeleVault কী" to "তোমার নিজের Telegram account-ই তোমার cloud। প্রতিটা folder একটা private Telegram channel; ফাইল original quality-তে ওঠে, ছবি compress হয় না। অন্য ফোনে একই account দিয়ে login করলেই folder আর ফাইল নিজে থেকে ফিরে আসবে।",
            "নিজের api_id / api_hash" to "প্রত্যেকে নিজের api_id/api_hash ব্যবহার করে (my.telegram.org থেকে)। api_hash কখনো কারো সঙ্গে share করবে না, chat-এও পাঠাবে না।",
            "Upload ও Auto Backup" to "Upload চাপলেই picker আসবে; যে phone-folder থেকে বাছবে, TeleVault-এ ওই নামের folder-এই উঠবে। Auto Backup চালু করলে নতুন ছবি/ভিডিও নিজে থেকে উঠবে, শুধু নতুনগুলোই। 2 GB-এর বড় ফাইল ভাগ হয়ে উঠে download-এর সময় আবার জোড়া লাগে।",
            "দেখা ও চালানো" to "ছবি, ভিডিও, audio, PDF — সব অ্যাপের ভেতরেই খোলে। ছবিতে pinch/double-tap zoom, swipe-এ আগের/পরের। ভিডিও/audio-তে next/previous, seek, speed, repeat আছে; audio background-এও চলবে, notification থেকে control করা যাবে। লম্বা তালিকার পাশের bar ধরে টান দিলে দ্রুত উপরে/নিচে যাওয়া যায়।",
            "Offline ফাইল" to "\"Offline on\" করা ফাইলের একটা copy ফোনে থাকে, internet ছাড়াই খোলে। Offline off করলে শুধু ফোনের copy মুছবে, Telegram-এর copy থাকবে। মনে রাখো: Telegram copy আর phone copy আলাদা — একটা মুছলে অন্যটা মুছে না, যদি না তুমি নিজে delete করো।",
            "Private Vault" to "সত্যিকারের private ফাইল Vault-এ রাখো: PIN দিয়ে ফোনেই encrypt হয়ে ওঠে, Telegram শুধু code দেখে। Recovery Key কাগজে লিখে রাখো — PIN আর Recovery Key দুটোই হারালে Vault কেউ খুলতে পারবে না, আমরাও না। Decoy PIN দিলে আলাদা খালি Vault দেখাবে।",
            "People" to "ছবি মুখ অনুযায়ী group হয়, সব ফোনেই। সৎ কথা: মুখ খোঁজার ML Kit Google-কে নিজের usage metrics পাঠায়, তোমার ছবি নয়। Vault-এর ছবি কখনো scan হয় না।",
            "Trash ও delete" to "Delete করা ফাইল 30 দিন Trash-এ থাকে, তারপর স্থায়ীভাবে মুছে যায়। Folder delete করলে channel-সহ সব ফাইল মুছে যাবে, Trash-এ যাবে না।",
            "সমস্যা হলে" to "ফাইল না দেখালে Refresh / rescan চাপ দাও। তবু সমস্যা হলে Settings > Diagnostics থেকে log copy করে পাঠাও — secret নিজে থেকে লুকানো থাকে।",
        )
    } else {
        listOf(
            "What TeleVault is" to "Your own Telegram account is your cloud. Each folder is a private Telegram channel; files upload in original quality, photos are not compressed. Log in on another phone with the same account and your folders and files come back by themselves.",
            "Your own api_id / api_hash" to "Everyone uses their own api_id/api_hash (from my.telegram.org). Never share your api_hash with anyone, not even in chat.",
            "Upload and Auto Backup" to "Tap Upload and pick; files go to the TeleVault folder named after their phone folder. With Auto Backup on, new photos/videos upload by themselves, only the new ones. Files over 2 GB upload in parts and join back together on download. Every account has its own Auto Backup settings; log in on another phone with the same api_id/api_hash and account and its folders, files and backup settings come back by themselves (grant photo permission there first). The Vault still needs its PIN or Recovery Key.",
            "Viewing and playing" to "Photos, videos, audio and PDFs open inside the app. Pinch or double-tap to zoom a photo, swipe for previous/next. Video/audio have next/previous, seek, speed and repeat; audio keeps playing in the background with notification controls. Drag the bar beside long lists to jump quickly.",
            "Offline files" to "Files marked \"Offline on\" keep a copy on this phone and open without internet. Turning offline off deletes only the phone copy; the Telegram copy stays. Remember: the Telegram copy and the phone copy are separate — deleting one does not delete the other unless you delete it yourself.",
            "Private Vault" to "Truly private files belong in the Vault: encrypted on this phone with your PIN before upload, so Telegram only sees code. Keep the Recovery Key on paper — if both PIN and Recovery Key are lost, nobody can open the Vault, including us. A Decoy PIN opens a separate empty-looking Vault.",
            "People" to "Photos are grouped by face, all on this phone. Honest note: ML Kit, which finds faces, sends its own usage metrics to Google, not your photos. Vault photos are never scanned.",
            "Trash and delete" to "Deleted files wait in Trash for 30 days, then delete permanently. Deleting a folder deletes its channel and all its files; it does not go to Trash.",
            "If something looks wrong" to "If files do not show, tap Refresh / rescan. If it still looks wrong, copy the log from Settings > Diagnostics and send it — secrets are hidden automatically.",
        )
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = bangla,
                    onClick = { bangla = true },
                    label = { Text("বাংলা") },
                )
                FilterChip(
                    selected = !bangla,
                    onClick = { bangla = false },
                    label = { Text("English") },
                )
            }
            sections.forEach { (title, body) ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "TeleVault 1.0.0",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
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

@Composable
internal fun rememberBitmap(path: String?, maxSize: Int = 384): Bitmap? {
    val bitmap by produceState<Bitmap?>(null, path, maxSize) {
        value = if (path.isNullOrEmpty()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                try {
                    val bounds = BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        null
                    } else {
                        var sample = 1
                        while (
                            maxOf(bounds.outWidth, bounds.outHeight) /
                            sample > maxSize * 2
                        ) {
                            sample *= 2
                        }
                        val rawDecoded = BitmapFactory.decodeFile(
                            path,
                            BitmapFactory.Options()
                                .apply { inSampleSize = sample },
                        )
                        // Exact-size downscale: power-of-two sampling
                        // alone turned a 6000px photo into 1500px
                        // for a 2048 cap, so zoom looked blurry.
                        val decoded = if (rawDecoded != null &&
                            maxOf(rawDecoded.width, rawDecoded.height) >
                            maxSize
                        ) {
                            val scale = maxSize.toFloat() /
                                maxOf(rawDecoded.width, rawDecoded.height)
                            Bitmap.createScaledBitmap(
                                rawDecoded,
                                (rawDecoded.width * scale).toInt()
                                    .coerceAtLeast(1),
                                (rawDecoded.height * scale).toInt()
                                    .coerceAtLeast(1),
                                true,
                            )
                        } else {
                            rawDecoded
                        }
                        // Camera photos carry EXIF rotation;
                        // without this the full copy shows
                        // sideways while the thumbnail is right.
                        val rotation = runCatching {
                            when (
                                android.media.ExifInterface(path)
                                    .getAttributeInt(
                                        android.media.ExifInterface
                                            .TAG_ORIENTATION,
                                        android.media.ExifInterface
                                            .ORIENTATION_NORMAL,
                                    )
                            ) {
                                android.media.ExifInterface
                                    .ORIENTATION_ROTATE_90 -> 90f
                                android.media.ExifInterface
                                    .ORIENTATION_ROTATE_180 -> 180f
                                android.media.ExifInterface
                                    .ORIENTATION_ROTATE_270 -> 270f
                                else -> 0f
                            }
                        }.getOrDefault(0f)
                        if (decoded != null && rotation != 0f) {
                            val matrix = android.graphics.Matrix()
                                .apply { postRotate(rotation) }
                            Bitmap.createBitmap(
                                decoded, 0, 0,
                                decoded.width, decoded.height,
                                matrix, true,
                            )
                        } else {
                            decoded
                        }
                    }
                } catch (e: OutOfMemoryError) {
                    null
                } catch (e: Exception) {
                    null
                }
            }
        }
    }
    return bitmap
}

internal fun dayLabel(epochSeconds: Long): String {
    if (epochSeconds <= 0) return "Unknown date"
    return SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(epochSeconds * 1000))
}

internal fun formatDuration(totalSeconds: Int): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}

/**
 * APPEARANCE section: one preview card per theme. Tapping
 * applies the theme to the whole app immediately and saves it
 * (ThemeStore), so it survives restarts.
 */
@Composable
private fun ThemePickerCard(
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Theme", style = MaterialTheme.typography.titleMedium)
            ThemeChoice.entries.chunked(2).forEach { rowChoices ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rowChoices.forEach { choice ->
                        ThemePreview(
                            choice = choice,
                            selected = choice == themeChoice,
                            modifier = Modifier.weight(1f),
                        ) { onThemeChange(choice) }
                    }
                    if (rowChoices.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
            Text(
                "The theme applies everywhere at once and stays " +
                    "saved on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ThemePreview(
    choice: ThemeChoice,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    // System preview: half Classy, half Dark Premium.
    val (colors, palette) = paletteFor(
        if (choice == ThemeChoice.SYSTEM) {
            ThemeChoice.CLASSY
        } else {
            choice
        },
    )
    val darkColors = paletteFor(ThemeChoice.DARK_PREMIUM).first
    Column(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .border(
                if (selected) 2.5.dp else 1.dp,
                if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
                RoundedCornerShape(20.dp),
            )
            .clickable { onClick() }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Mini phone mock: background, hero strip, card lines.
        Box(
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.backgroundBrush),
        ) {
            if (choice == ThemeChoice.SYSTEM) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(start = 60.dp)
                        .background(darkColors.background),
                )
            }
            Column(
                Modifier.padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(0.72f)
                        .height(16.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(palette.heroBrush),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.9f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.surface),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.55f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.surfaceVariant),
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    choice.label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    choice.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Text(
                    "✓",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}


/**
 * Slim live download card; own collector, see MainScreen.
 * 1.0.5: shows WHY the file is downloading and Pause/Cancel —
 * a bare progress line once left a 337.7 MB video downloading
 * itself over mobile data with no reason and no stop button.
 */
@Composable
private fun DownloadStatusBanner(viewModel: AppViewModel) {
    val banner by viewModel.repository.downloadBanner.collectAsState()
    val current = banner ?: return
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!current.paused) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    current.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    current.text,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (current.paused) {
                TextButton(
                    onClick = {
                        viewModel.repository.resumeActiveDownload()
                    },
                ) { Text("Resume") }
            } else {
                TextButton(
                    onClick = {
                        viewModel.repository.pauseActiveDownload()
                    },
                ) { Text("Pause") }
            }
            TextButton(
                onClick = {
                    viewModel.repository.cancelActiveDownload()
                },
            ) { Text("Cancel") }
        }
    }
}

/**
 * Consent prompt for background offline downloads (1.0.5):
 * pending count + size, Download now / Later. This replaces the
 * old silent auto-download on mobile data.
 */
@Composable
private fun OfflineSyncPromptBanner(viewModel: AppViewModel) {
    val prompt by viewModel.repository.offlineSyncPrompt
        .collectAsState()
    val current = prompt ?: return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                current.message,
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(
                    onClick = {
                        viewModel.repository
                            .dismissOfflineSyncPrompt()
                    },
                ) { Text("Later") }
                TextButton(
                    onClick = {
                        viewModel.repository
                            .confirmOfflineSyncDownload()
                    },
                ) { Text("Download now") }
            }
        }
    }
}
