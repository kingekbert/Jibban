package com.example.ui.screens.settings

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.util.BiometricAuthStatus
import com.example.util.BiometricHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: (() -> Unit)? = null,
    onNavigateToScanSms: () -> Unit = {},
    onNavigateToPatternLearner: ((Long?) -> Unit) = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showRestoreOptionsDialog by remember { mutableStateOf(false) }
    var showPasteJsonDialog by remember { mutableStateOf(false) }
    var jsonInputText by remember { mutableStateOf("") }
    var showExportOptionsDialog by remember { mutableStateOf(false) }
    var showPlainExportOptionsDialog by remember { mutableStateOf(false) }

    val showMessage: (String) -> Unit = { message ->
        coroutineScope.launch {
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(state.userMessage) {
        state.userMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearUserMessage()
        }
    }

    // Document Creator Launcher for Exporting Encrypted Backup (.ftb)
    val createFtbDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        uri?.let { destinationUri ->
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val bytes = viewModel.createEncryptedBackupBytes()
                    val outputStream = context.contentResolver.openOutputStream(destinationUri)
                        ?: throw java.io.IOException("امکان باز کردن مسیر ذخیره‌سازی وجود ندارد")
                    outputStream.use { it.write(bytes) }
                    withContext(Dispatchers.Main) {
                        viewModel.recordBackupCompleted("فایل پشتیبان امن (.ftb) با موفقیت ذخیره شد")
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        snackbarHostState.showSnackbar("خطا در ذخیره فایل پشتیبان: ${e.message}")
                    }
                }
            }
        }
    }

    // Document Creator Launcher for Exporting Plain Backup (.json)
    val createJsonDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { destinationUri ->
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val jsonContent = viewModel.createPlainBackupJsonRaw()
                    val outputStream = context.contentResolver.openOutputStream(destinationUri)
                        ?: throw java.io.IOException("امکان باز کردن مسیر ذخیره‌سازی وجود ندارد")
                    outputStream.use { it.write(jsonContent.toByteArray(Charsets.UTF_8)) }
                    withContext(Dispatchers.Main) {
                        viewModel.recordBackupCompleted("فایل پشتیبان JSON در حافظه ذخیره شد")
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        snackbarHostState.showSnackbar("خطا در ذخیره فایل پشتیبان: ${e.message}")
                    }
                }
            }
        }
    }

    val handleSelectedBackupUri: (android.net.Uri?) -> Unit = { uri ->
        uri?.let { sourceUri ->
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val bytes = context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                        readBytesBounded(inputStream, SettingsViewModel.MAX_BACKUP_BYTES + 1)
                    }
                    withContext(Dispatchers.Main) {
                        if (bytes != null && bytes.isNotEmpty()) {
                            viewModel.onBytesSelectedForRestore(bytes)
                        } else {
                            snackbarHostState.showSnackbar("فایل انتخاب‌شده خالی است")
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        snackbarHostState.showSnackbar("خطا در خواندن فایل: ${e.message}")
                    }
                }
            }
        }
    }

    // Primary SAF Document Picker Launcher for Importing Backup (.ftb or .json)
    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = handleSelectedBackupUri
    )

    // Fallback GetContent Launcher for devices with custom file pickers
    val getContentFallbackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
        onResult = handleSelectedBackupUri
    )

    // Last-resort explicit chooser launcher
    val chooserFallbackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            handleSelectedBackupUri(result.data?.data)
        }
    }

    // Permissions launcher for periodic background SMS scan (READ_SMS + POST_NOTIFICATIONS on Android 13+)
    val periodicSmsPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val smsGranted = grants[Manifest.permission.READ_SMS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            grants[Manifest.permission.POST_NOTIFICATIONS] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        if (smsGranted && notifGranted) {
            viewModel.setPeriodicSmsScanEnabled(context, true)
        } else {
            showMessage("برای اسکن خودکار و نمایش اعلان، هر دو مجوز پیامک و اعلان لازم است.")
        }
    }

    // Notification permission launcher for financial due-date reminders (Android 13+)
    val remindersNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setFinancialRemindersEnabled(context, true)
        } else {
            showMessage("برای ارسال یادآور چک‌ها و اقساط، مجوز نمایش اعلان لازم است.")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("تنظیمات", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    if (onNavigateBack != null) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "بازگشت"
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // SMS Utilities Grouped Card
            item {
                com.example.ui.components.GroupedSectionCard(title = "پیامک‌های بانکی") {
                    com.example.ui.components.GroupedListRow(
                        title = "الگوهای پیامک بانکی",
                        subtitle = "تعریف و آموزش الگوی پیامک برای حساب‌ها",
                        icon = Icons.Default.AutoFixHigh,
                        iconTint = MaterialTheme.colorScheme.primary,
                        onClick = { onNavigateToPatternLearner(null) }
                    )
                    com.example.ui.components.GroupedRowDivider()
                    com.example.ui.components.GroupedListRow(
                        title = "اسکن پیامک‌های بانکی",
                        subtitle = "شناسایی پیامک‌های بانکی و ثبت سریع تراکنش",
                        icon = Icons.Default.Sms,
                        iconTint = MaterialTheme.colorScheme.primary,
                        onClick = onNavigateToScanSms
                    )
                }
            }

            // Periodic Automatic SMS Scan Card
            item {
                PeriodicSmsScanCard(
                    isEnabled = state.isPeriodicSmsScanEnabled,
                    intervalHours = state.periodicSmsScanIntervalHours,
                    onToggleEnabled = { targetEnabled ->
                        if (!targetEnabled) {
                            viewModel.setPeriodicSmsScanEnabled(context, false)
                        } else {
                            val missing = mutableListOf<String>()
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
                                missing.add(Manifest.permission.READ_SMS)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                missing.add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            if (missing.isEmpty()) {
                                viewModel.setPeriodicSmsScanEnabled(context, true)
                            } else {
                                periodicSmsPermissionsLauncher.launch(missing.toTypedArray())
                            }
                        }
                    },
                    onSelectIntervalHours = { hours ->
                        viewModel.setPeriodicSmsScanIntervalHours(context, hours)
                    }
                )
            }

            // Cheque & Recurring Installment Reminders Card
            item {
                FinancialRemindersCard(
                    isEnabled = state.isFinancialRemindersEnabled,
                    daysBefore = state.reminderDaysBefore,
                    onToggleEnabled = { targetEnabled ->
                        if (!targetEnabled) {
                            viewModel.setFinancialRemindersEnabled(context, false)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            remindersNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            viewModel.setFinancialRemindersEnabled(context, true)
                        }
                    },
                    onSelectDaysBefore = { days ->
                        viewModel.setReminderDaysBefore(context, days)
                    }
                )
            }

            // Security & App Lock Card
            item {
                val hostActivity = remember(context) { context.findFragmentActivity() }
                SecuritySettingsCard(
                    isLockEnabled = state.isBiometricEnabled,
                    lockGraceMs = state.lockGraceMs,
                    isSecureScreenEnabled = state.isSecureScreenEnabled,
                    onToggleLock = { targetEnabled ->
                        val status = BiometricHelper.checkBiometricStatus(context)
                        if (targetEnabled) {
                            if (status != BiometricAuthStatus.AVAILABLE) {
                                viewModel.showSecurityError(
                                    "ابتدا در تنظیمات دستگاه، رمز صفحه یا اثر انگشت فعال کنید."
                                )
                            } else if (hostActivity != null) {
                                BiometricHelper.authenticate(
                                    activity = hostActivity,
                                    title = "فعال‌سازی قفل جیب‌بان",
                                    subtitle = "برای فعال‌سازی قفل، هویت خود را تأیید کنید",
                                    onSuccess = { viewModel.setBiometricEnabled(true) },
                                    onError = { err -> viewModel.showSecurityError(err) }
                                )
                            } else {
                                viewModel.setBiometricEnabled(true)
                            }
                        } else {
                            if (status == BiometricAuthStatus.AVAILABLE && hostActivity != null) {
                                BiometricHelper.authenticate(
                                    activity = hostActivity,
                                    title = "غیرفعال‌سازی قفل جیب‌بان",
                                    subtitle = "برای غیرفعال‌سازی قفل، هویت خود را تأیید کنید",
                                    onSuccess = { viewModel.setBiometricEnabled(false) },
                                    onError = { err -> viewModel.showSecurityError(err) }
                                )
                            } else {
                                viewModel.setBiometricEnabled(false)
                            }
                        }
                    },
                    onSelectGraceMs = { viewModel.setLockGraceMs(it) },
                    onToggleSecureScreen = { viewModel.setSecureScreenEnabled(it) }
                )
            }

            // Theme Mode Card
            item {
                ThemeSelectionCard(
                    selectedThemeMode = state.themeMode,
                    onThemeSelected = { viewModel.setThemeMode(it) }
                )
            }

            // Backup & Restore Card
            item {
                BackupRestoreCard(
                    lastBackupFormatted = state.lastBackupTimeFormatted,
                    isLoading = state.isLoading,
                    onExportBackup = { showExportOptionsDialog = true },
                    onImportBackup = { showRestoreOptionsDialog = true },
                    hasAutoBackup = state.hasAutoBackup,
                    lastAutoBackupFormatted = state.lastAutoBackupFormatted,
                    onRollbackAutoBackup = { viewModel.requestRollbackAutoBackup() }
                )
            }

            // About Application Card
            item {
                AboutAppCard()
            }
        }
    }

    if (showRestoreOptionsDialog) {
        RestoreOptionsDialog(
            onPickFile = {
                showRestoreOptionsDialog = false
                try {
                    openDocumentLauncher.launch(arrayOf("*/*"))
                } catch (e: android.content.ActivityNotFoundException) {
                    try {
                        getContentFallbackLauncher.launch("*/*")
                    } catch (e2: android.content.ActivityNotFoundException) {
                        try {
                            val fallbackIntent = android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
                                type = "*/*"
                            }
                            chooserFallbackLauncher.launch(
                                android.content.Intent.createChooser(fallbackIntent, "انتخاب فایل پشتیبان")
                            )
                        } catch (e3: android.content.ActivityNotFoundException) {
                            showMessage("برنامه مدیریت فایل یافت نشد. می‌توانید متن فایل را مستقیماً وارد کنید.")
                            showPasteJsonDialog = true
                        }
                    }
                } catch (e: Exception) {
                    showMessage("خطا در باز کردن انتخابگر فایل: ${e.message}")
                }
            },
            onPasteText = {
                showRestoreOptionsDialog = false
                jsonInputText = ""
                showPasteJsonDialog = true
            },
            onDismiss = { showRestoreOptionsDialog = false }
        )
    }

    if (showPasteJsonDialog) {
        PasteBackupTextDialog(
            jsonInputText = jsonInputText,
            onInputChange = { jsonInputText = it },
            onConfirm = {
                val text = jsonInputText.trim()
                if (text.isNotBlank()) {
                    showPasteJsonDialog = false
                    viewModel.onTextSelectedForRestore(text)
                } else {
                    showMessage("لطفاً متن فایل پشتیبان را وارد کنید")
                }
            },
            onDismiss = { showPasteJsonDialog = false }
        )
    }

    if (showExportOptionsDialog) {
        ExportBackupOptionsDialog(
            onSaveEncryptedFile = {
                showExportOptionsDialog = false
                try {
                    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    createFtbDocumentLauncher.launch("jeebban_backup_$timestamp.ftb")
                } catch (e: Exception) {
                    showMessage("خطا در باز کردن ذخیره‌ساز: ${e.message}")
                }
            },
            onShareEncryptedBackup = {
                showExportOptionsDialog = false
                coroutineScope.launch {
                    try {
                        val encrypted = withContext(Dispatchers.IO) { viewModel.createEncryptedBackupBytes() }
                        val b64 = com.example.data.backup.BackupCrypto.bytesToBase64(encrypted)
                        val sendIntent = android.content.Intent().apply {
                            action = android.content.Intent.ACTION_SEND
                            putExtra(android.content.Intent.EXTRA_TEXT, b64)
                            type = "text/plain"
                        }
                        val shareIntent = android.content.Intent.createChooser(sendIntent, "اشتراک‌گذاری بک‌آپ امن (.ftb)")
                        context.startActivity(shareIntent)
                        viewModel.recordBackupCompleted("نسخه پشتیبان امن (.ftb) آماده اشتراک‌گذاری شد")
                    } catch (e: Exception) {
                        snackbarHostState.showSnackbar("خطا در اشتراک‌گذاری: ${e.message}")
                    }
                }
            },
            onSelectPortablePlain = {
                showExportOptionsDialog = false
                showPlainExportOptionsDialog = true
            },
            onDismiss = { showExportOptionsDialog = false }
        )
    }

    if (showPlainExportOptionsDialog) {
        PlainBackupExportActionsDialog(
            onSaveJsonFile = {
                showPlainExportOptionsDialog = false
                try {
                    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val defaultFileName = "jeebban_backup_$timestamp.json"
                    createJsonDocumentLauncher.launch(defaultFileName)
                } catch (e: Exception) {
                    showMessage("برنامه ذخیره فایل در دسترس نیست: ${e.message}")
                }
            },
            onCopyJsonToClipboard = {
                showPlainExportOptionsDialog = false
                coroutineScope.launch {
                    try {
                        val json = withContext(Dispatchers.IO) { viewModel.createPlainBackupJsonRaw() }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("JeebBan Portable Backup", json).apply {
                            val sensitiveKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                android.content.ClipDescription.EXTRA_IS_SENSITIVE
                            } else {
                                "android.content.extra.IS_SENSITIVE"
                            }
                            description.extras = android.os.PersistableBundle().apply {
                                putBoolean(sensitiveKey, true)
                            }
                        }
                        clipboard?.setPrimaryClip(clip)
                        viewModel.recordBackupCompleted("متن پشتیبان با موفقیت در کلیپ‌بورد کپی شد")
                    } catch (e: Exception) {
                        snackbarHostState.showSnackbar("خطا در کپی: ${e.message}")
                    }
                }
            },
            onShareJsonText = {
                showPlainExportOptionsDialog = false
                coroutineScope.launch {
                    try {
                        val json = withContext(Dispatchers.IO) { viewModel.createPlainBackupJsonRaw() }
                        val sendIntent = android.content.Intent().apply {
                            action = android.content.Intent.ACTION_SEND
                            putExtra(android.content.Intent.EXTRA_TEXT, json)
                            type = "text/plain"
                        }
                        val shareIntent = android.content.Intent.createChooser(sendIntent, "اشتراک‌گذاری نسخه پشتیبان JSON")
                        context.startActivity(shareIntent)
                        viewModel.recordBackupCompleted("نسخه پشتیبان قابل حمل (JSON) آماده اشتراک‌گذاری شد")
                    } catch (e: Exception) {
                        snackbarHostState.showSnackbar("خطا در اشتراک‌گذاری: ${e.message}")
                    }
                }
            },
            onDismiss = { showPlainExportOptionsDialog = false }
        )
    }

    if (state.showRestoreDialog) {
        RestoreConfirmWarningDialog(
            onConfirm = { viewModel.confirmRestore() },
            onDismiss = { viewModel.dismissRestoreDialog() }
        )
    }

    if (state.showRollbackAutoBackupDialog) {
        RollbackAutoBackupConfirmDialog(
            autoBackupDateFormatted = state.lastAutoBackupFormatted,
            onConfirm = { viewModel.confirmRollbackAutoBackup() },
            onDismiss = { viewModel.dismissRollbackAutoBackupDialog() }
        )
    }
}

private tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}

private fun readBytesBounded(inputStream: java.io.InputStream, maxBytes: Int): ByteArray {
    val buffer = ByteArray(8 * 1024)
    val output = java.io.ByteArrayOutputStream()
    var totalRead = 0
    while (totalRead < maxBytes) {
        val toRead = minOf(buffer.size, maxBytes - totalRead)
        val read = inputStream.read(buffer, 0, toRead)
        if (read <= 0) break
        output.write(buffer, 0, read)
        totalRead += read
    }
    return output.toByteArray()
}
