package com.example.ui.screens.accounts

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.components.AccountIconDisplay
import com.example.ui.components.AmountInput
import com.example.ui.components.AppColorPalette
import com.example.ui.components.AppIconsList
import com.example.ui.components.BankIconInfo
import com.example.util.BankLogoBadge
import com.example.util.BankLogos
import com.example.util.CardDisplayUtils
import com.example.util.CardExpiryVisualTransformation
import com.example.util.CardNumberVisualTransformation
import com.example.util.ShabaVisualTransformation
import com.example.util.toPersianDigits
import java.io.ByteArrayOutputStream

val AccountColorPalette = AppColorPalette
val AccountIconsList = AppIconsList

private val GeneralAccountIcons = listOf(
    BankIconInfo("CASH", "نقدی", "نقد"),
    BankIconInfo("wallet", "کیف پول", "کیف‌پول"),
    BankIconInfo("credit_card", "کارت", "کارت"),
    BankIconInfo("account_balance", "بانکی", "بانک"),
    BankIconInfo("store", "فروشگاه", "فروشگاه"),
    BankIconInfo("savings", "پس‌انداز / صندوق", "پس‌انداز")
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AddAccountScreen(
    viewModel: AddAccountViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToPatternLearner: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current

    var cardDetailsExpanded by remember { mutableStateOf(false) }
    var smsSectionExpanded by remember { mutableStateOf(false) }
    var appearanceExpanded by remember { mutableStateOf(false) }
    var initializedExpandStates by remember { mutableStateOf(false) }

    LaunchedEffect(state.isEditing, state.cardNumber, state.shabaNumber, state.cardExpiry, state.smsSenders) {
        if (state.isEditing && !initializedExpandStates) {
            if (state.cardNumber.isNotBlank() || state.shabaNumber.isNotBlank() || state.cardExpiry.isNotBlank()) {
                cardDetailsExpanded = true
            }
            if (state.smsSenders.isNotEmpty()) {
                smsSectionExpanded = true
            }
            initializedExpandStates = true
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            try {
                val inputStream = context.contentResolver.openInputStream(uri)
                val bitmap = BitmapFactory.decodeStream(inputStream)
                inputStream?.close()
                if (bitmap != null) {
                    val maxDim = 256
                    val scaled = if (bitmap.width > maxDim || bitmap.height > maxDim) {
                        val ratio = bitmap.width.toFloat() / bitmap.height.toFloat()
                        if (ratio > 1) {
                            Bitmap.createScaledBitmap(bitmap, maxDim, (maxDim / ratio).toInt(), true)
                        } else {
                            Bitmap.createScaledBitmap(bitmap, (maxDim * ratio).toInt(), maxDim, true)
                        }
                    } else bitmap
                    val outputStream = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.PNG, 90, outputStream)
                    val base64 = Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
                    viewModel.setLogoImage(base64)
                }
            } catch (_: Exception) {
                // Ignore image read failure
            }
        }
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            viewModel.setShowConversationDialog(true, context.applicationContext)
        } else {
            Toast.makeText(context, "برای انتخاب از پیامک‌ها، مجوز خواندن پیامک لازم است", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(state.isSuccess) {
        if (state.isSuccess) {
            onNavigateBack()
        }
    }

    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val saveBtnContainer = MaterialTheme.colorScheme.primary
    val saveBtnContent = MaterialTheme.colorScheme.onPrimary

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (state.isEditing) "ویرایش حساب" else "افزودن حساب جدید",
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "بازگشت")
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 6.dp,
                color = MaterialTheme.colorScheme.surface
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = { viewModel.saveAccount() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("add_account_save_button"),
                        enabled = !state.isLoading,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = saveBtnContainer,
                            contentColor = saveBtnContent
                        )
                    ) {
                        Icon(imageVector = Icons.Default.Check, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (state.isEditing) "ذخیره تغییرات" else "ذخیره حساب",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Account Name
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("نام حساب", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = state.name,
                    onValueChange = { viewModel.setName(it) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("account_name_input"),
                    placeholder = { Text("مثال: بانک ملی، کیف پول") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) }
                    ),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            // 2. Initial Balance
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("موجودی اولیه (ریال)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                AmountInput(
                    amount = state.initialBalance,
                    onAmountChange = { viewModel.setInitialBalance(it) }
                )
            }

            // 3. Unified Collapsible Appearance Section (Logo / Icon + Color)
            val detectedBank = if (state.isNoLogo) null else (
                BankLogos.getBankById(state.logoResName)
                    ?: BankLogos.detectBank(state.cardNumber, state.name)
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                )
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { appearanceExpanded = !appearanceExpanded }
                            .padding(14.dp)
                            .testTag("account_appearance_toggle"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (!state.isNoLogo || state.logoImage != null) {
                            BankLogoBadge(
                                bankId = if (state.isNoLogo) null else state.logoResName,
                                logoImage = if (state.isNoLogo) null else state.logoImage,
                                accountName = state.name,
                                cardNumber = state.cardNumber,
                                size = 40.dp,
                                fallbackColor = Color(state.color)
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primary),
                                contentAlignment = Alignment.Center
                            ) {
                                AccountIconDisplay(
                                    iconName = state.icon,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Palette,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "لوگو و آیکون حساب",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            val appearanceSummary = when {
                                state.logoImage != null -> "تصویر سفارشی از گالری"
                                !state.isNoLogo && detectedBank != null -> "بانک ${detectedBank.namePersian}"
                                state.isNoLogo -> "آیکون انتخابی"
                                else -> "تشخیص هوشمند لوگو"
                            }
                            Text(
                                text = appearanceSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Icon(
                            imageVector = if (appearanceExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (appearanceExpanded) "بستن" else "باز کردن",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(
                        visible = appearanceExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Logo Actions (Gallery / No Logo / Auto)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        photoPickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    modifier = Modifier.weight(1.2f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AddPhotoAlternate,
                                        contentDescription = "انتخاب از گالری",
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("از گالری", fontSize = 12.sp)
                                }

                                FilterChip(
                                    selected = state.isNoLogo,
                                    onClick = { viewModel.setNoLogo(!state.isNoLogo) },
                                    label = { Text("بدون لوگو", fontSize = 12.sp) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Block,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                )

                                if (state.logoResName != null || state.logoImage != null || state.isNoLogo) {
                                    TextButton(
                                        onClick = {
                                            viewModel.setNoLogo(false)
                                            viewModel.setLogoResName(null)
                                            viewModel.setLogoImage(null)
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AutoAwesome,
                                            contentDescription = "خودکار",
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Text("خودکار", fontSize = 12.sp)
                                    }
                                }
                            }

                            // Bank Logos
                            Text(
                                text = "لوگوی بانک",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(BankLogos.banks, key = { it.id }) { bank ->
                                    val isSelected = !state.isNoLogo &&
                                        state.logoImage == null &&
                                        (state.logoResName == bank.id || (state.logoResName == null && detectedBank?.id == bank.id))
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = {
                                            viewModel.setLogoResName(bank.id)
                                        },
                                        label = { Text(bank.namePersian, fontSize = 12.sp) },
                                        leadingIcon = {
                                            BankLogoBadge(
                                                bankId = bank.id,
                                                size = 22.dp,
                                                shapeRadius = 5.dp
                                            )
                                        }
                                    )
                                }
                            }

                            // General Account Icons (when "بدون لوگو" is enabled)
                            if (state.isNoLogo) {
                                Text(
                                    text = "آیکون حساب",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(GeneralAccountIcons, key = { it.id }) { iconInfo ->
                                        val isSelected = state.icon == iconInfo.id
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = { viewModel.setIcon(iconInfo.id) },
                                            label = { Text(iconInfo.name, fontSize = 12.sp) },
                                            leadingIcon = {
                                                AccountIconDisplay(
                                                    iconName = iconInfo.id,
                                                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                                    fontSize = 11.sp
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Optional Bank / Card / SMS Collapsible Sections
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // Collapsible Card & Shaba Details
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { cardDetailsExpanded = !cardDetailsExpanded }
                                    .padding(14.dp)
                                    .testTag("account_card_details_toggle"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CreditCard,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column {
                                        Text(
                                            text = "اطلاعات کارت و شبا (اختیاری)",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        val filledHint = when {
                                            state.cardNumber.length >= 4 -> "کارت ${CardDisplayUtils.formatMaskedCard(state.cardNumber)}"
                                            state.shabaNumber.isNotBlank() -> "شماره شبا ثبت شده"
                                            else -> "شماره کارت، شبا و تاریخ انقضا"
                                        }
                                        Text(
                                            text = filledHint,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = if (cardDetailsExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = if (cardDetailsExpanded) "بستن" else "باز کردن",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            AnimatedVisibility(
                                visible = cardDetailsExpanded,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    val ltrTabularStyle = LocalTextStyle.current.copy(
                                        textDirection = TextDirection.Ltr,
                                        fontFeatureSettings = "tnum"
                                    )
                                    OutlinedTextField(
                                        value = state.cardNumber,
                                        onValueChange = { input ->
                                            val normalized = normalizeInputDigits(input).take(16)
                                            viewModel.setCardNumber(normalized)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("account_card_number_input"),
                                        label = { Text("شماره کارت (۱۶ رقم)") },
                                        placeholder = {
                                            Text(
                                                text = "۶۰۳۷ ۹۹۷۵ ۱۲۳۴ ۵۶۷۸",
                                                style = ltrTabularStyle
                                            )
                                        },
                                        textStyle = ltrTabularStyle,
                                        visualTransformation = remember { CardNumberVisualTransformation() },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(
                                            keyboardType = KeyboardType.Number,
                                            imeAction = ImeAction.Next
                                        ),
                                        keyboardActions = KeyboardActions(
                                            onNext = { focusManager.moveFocus(FocusDirection.Down) }
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = state.shabaNumber,
                                            onValueChange = { input ->
                                                val normalized = normalizeShabaInput(input).take(26)
                                                viewModel.setShabaNumber(normalized)
                                            },
                                            modifier = Modifier
                                                .weight(1.5f)
                                                .testTag("account_shaba_input"),
                                            label = { Text("شماره شبا") },
                                            placeholder = {
                                                Text(
                                                    text = "IR۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰۰",
                                                    style = ltrTabularStyle
                                                )
                                            },
                                            textStyle = ltrTabularStyle,
                                            visualTransformation = remember { ShabaVisualTransformation() },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Ascii,
                                                imeAction = ImeAction.Next
                                            ),
                                            keyboardActions = KeyboardActions(
                                                onNext = { focusManager.moveFocus(FocusDirection.Next) }
                                            ),
                                            shape = RoundedCornerShape(12.dp)
                                        )

                                        OutlinedTextField(
                                            value = state.cardExpiry,
                                            onValueChange = { input ->
                                                val normalized = normalizeInputDigits(input).take(4)
                                                viewModel.setCardExpiry(normalized)
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("account_card_expiry_input"),
                                            label = { Text("انقضا") },
                                            placeholder = {
                                                Text(
                                                    text = "۰۴/۰۸",
                                                    style = ltrTabularStyle
                                                )
                                            },
                                            textStyle = ltrTabularStyle,
                                            visualTransformation = remember { CardExpiryVisualTransformation() },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Number,
                                                imeAction = ImeAction.Done
                                            ),
                                            keyboardActions = KeyboardActions(
                                                onDone = { focusManager.clearFocus() }
                                            ),
                                            shape = RoundedCornerShape(12.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Collapsible SMS Senders & Patterns Section
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { smsSectionExpanded = !smsSectionExpanded }
                                    .padding(14.dp)
                                    .testTag("account_sms_section_toggle"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Sms,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column {
                                        Text(
                                            text = "سرشماره‌های پیامک بانکی",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = if (state.smsSenders.isNotEmpty()) {
                                                "${state.smsSenders.size.toPersianDigits()} سرشماره متصل است"
                                            } else {
                                                "اختیاری — اتصال مستقیم پیامک بانک به این حساب"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (state.smsSenders.isNotEmpty()) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = if (smsSectionExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = if (smsSectionExpanded) "بستن" else "باز کردن",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            AnimatedVisibility(
                                visible = smsSectionExpanded,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        "با اتصال سرشماره‌های بانک به این حساب، پیامک‌های این سرشماره مستقیماً با بالاترین اولویت به این حساب مرتبط می‌شوند.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                try {
                                                    val hasPermission = ContextCompat.checkSelfPermission(
                                                        context,
                                                        Manifest.permission.READ_SMS
                                                    ) == PackageManager.PERMISSION_GRANTED
                                                    if (hasPermission) {
                                                        viewModel.setShowConversationDialog(true, context.applicationContext)
                                                    } else {
                                                        smsPermissionLauncher.launch(Manifest.permission.READ_SMS)
                                                    }
                                                } catch (_: Throwable) {
                                                    Toast.makeText(
                                                        context,
                                                        "خطا در درخواست مجوز پیامک. می‌توانید سرشماره را دستی وارد کنید.",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1.3f),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Chat,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("انتخاب از پیامک‌ها", fontSize = 12.sp)
                                        }

                                        OutlinedButton(
                                            onClick = { viewModel.setShowManualSenderDialog(true) },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Add,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("افزودن دستی", fontSize = 12.sp)
                                        }
                                    }

                                    if (state.smsSenders.isEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f))
                                                .padding(10.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                "سرشماره‌ای ثبت نشده است (کل پیامک‌ها اسکن می‌شود)",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                                            )
                                        }
                                    } else {
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            state.smsSenders.forEach { sender ->
                                                InputChip(
                                                    selected = true,
                                                    onClick = { },
                                                    label = {
                                                        Text(
                                                            text = sender.toPersianDigits(),
                                                            fontWeight = FontWeight.Medium,
                                                            fontSize = 13.sp
                                                        )
                                                    },
                                                    trailingIcon = {
                                                        Icon(
                                                            imageVector = Icons.Default.Close,
                                                            contentDescription = "حذف $sender",
                                                            modifier = Modifier
                                                                .size(16.dp)
                                                                .clickable { viewModel.removeSender(sender) }
                                                        )
                                                    },
                                                    colors = InputChipDefaults.inputChipColors(
                                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    val editingAccountId = state.accountId
                                    if (state.isEditing && editingAccountId != null && onNavigateToPatternLearner != null) {
                                        OutlinedButton(
                                            onClick = { onNavigateToPatternLearner(editingAccountId) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("account_manage_patterns_button"),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AutoFixHigh,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("مدیریت الگوهای پیامک این حساب", fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (state.showConversationDialog) {
        ConversationSelectionDialog(
            conversations = state.conversationList,
            isLoading = state.isLoadingConversations,
            onDismiss = { viewModel.setShowConversationDialog(false) },
            onSelect = { conv ->
                viewModel.addSender(conv.address)
                viewModel.setShowConversationDialog(false)
            }
        )
    }

    if (state.showManualSenderDialog) {
        ManualSenderDialog(
            onDismiss = { viewModel.setShowManualSenderDialog(false) },
            onAdd = { sender ->
                viewModel.addSender(sender)
                viewModel.setShowManualSenderDialog(false)
            }
        )
    }
}

private fun normalizeInputDigits(input: String): String = buildString {
    for (ch in input) {
        when (ch) {
            in '0'..'9' -> append(ch)
            in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
            in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
        }
    }
}

private fun normalizeShabaInput(input: String): String = buildString {
    for (ch in input.uppercase()) {
        when (ch) {
            in '0'..'9', in 'A'..'Z' -> append(ch)
            in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
            in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
        }
    }
}
