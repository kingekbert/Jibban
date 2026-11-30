package com.example.ui.screens.accounts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.components.AppSurfaceCard
import com.example.ui.components.TransactionCard
import com.example.ui.theme.expenseColor
import com.example.ui.theme.incomeColor
import com.example.util.AmountFormatter
import com.example.util.BankLogoBadge
import com.example.util.BankLogos
import com.example.util.CardDisplayUtils
import com.example.util.DateFormatter
import com.example.util.toPersianDigits

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import com.example.data.local.entity.TransactionType
import com.example.ui.components.rememberAnimatedAmount
import com.example.util.BalancePrivacyState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountDetailScreen(
    viewModel: AccountDetailViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToEditAccount: (accountId: Long) -> Unit = {},
    onNavigateToEditPattern: (accountId: Long, patternId: Long) -> Unit = { _, _ -> },
    onNavigateToAddPattern: (accountId: Long) -> Unit = {},
    onNavigateToReconciliation: (accountId: Long) -> Unit = {},
    onNavigateToEditTransaction: (transactionId: Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val accountWithBalance = state.accountWithBalance
    val account = accountWithBalance?.account
    val detectedBank = account?.let {
        BankLogos.getBankById(it.logoResName) ?: BankLogos.detectBank(it.cardNumber, it.name)
    }
    val accountColor = detectedBank?.color?.let { Color(it) }
        ?: account?.color?.let { Color(it) }
        ?: MaterialTheme.colorScheme.primary
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val isBalanceHidden by BalancePrivacyState.isBalanceHidden.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        BalancePrivacyState.ensureInitialized(context)
    }

    val copyToClipboard: (label: String, text: String, feedback: String) -> Unit = { label, text, feedback ->
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = ClipData.newPlainText(label, text).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        clipboard?.setPrimaryClip(clip)
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(feedback)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(account?.name ?: "جزئیات حساب", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "بازگشت")
                    }
                },
                actions = {
                    IconButton(
                        onClick = { BalancePrivacyState.toggle(context) },
                        modifier = Modifier.testTag("account_detail_privacy_toggle")
                    ) {
                        Icon(
                            imageVector = if (isBalanceHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                            contentDescription = if (isBalanceHidden) "نمایش مبالغ" else "مخفی کردن مبالغ"
                        )
                    }
                    if (account != null) {
                        IconButton(onClick = { onNavigateToEditAccount(account.id) }) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = "ویرایش حساب"
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { innerPadding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else if (accountWithBalance == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                Text("اطلاعات حساب یافت نشد.")
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Large Balance Card with contrast-safe deep gradient scrim
                item {
                    val safeStartColor = if (accountColor.luminance() > 0.36f) {
                        lerp(accountColor, Color(0xFF102016), 0.48f)
                    } else {
                        lerp(accountColor, Color.Black, 0.22f)
                    }
                    val safeEndColor = if (accountColor.luminance() > 0.36f) {
                        lerp(accountColor, Color(0xFF0A140E), 0.62f)
                    } else {
                        accountColor
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    Brush.linearGradient(listOf(safeStartColor, safeEndColor))
                                )
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            val account = accountWithBalance.account
                            BankLogoBadge(
                                bankId = account.logoResName,
                                logoImage = account.logoImage,
                                accountName = account.name,
                                cardNumber = account.cardNumber,
                                size = 52.dp,
                                shapeRadius = 14.dp,
                                fallbackColor = Color.White
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "موجودی فعلی",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White.copy(alpha = 0.85f)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            val animatedBalance = rememberAnimatedAmount(
                                targetAmount = accountWithBalance.currentBalance,
                                durationMillis = 520
                            )
                            Text(
                                text = if (isBalanceHidden) "••••••••" else AmountFormatter.format(animatedBalance),
                                style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                                fontSize = 32.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )

                            if (!account.cardNumber.isNullOrBlank() || !account.shabaNumber.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(16.dp))
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color.Black.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
                                        .padding(12.dp)
                                ) {
                                    if (!account.cardNumber.isNullOrBlank()) {
                                        val formattedCard = CardDisplayUtils.formatFullCard(account.cardNumber)
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("شماره کارت:", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f))
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = formattedCard,
                                                    style = MaterialTheme.typography.bodyMedium.copy(
                                                        fontFeatureSettings = "tnum",
                                                        textDirection = TextDirection.Ltr
                                                    ),
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color.White
                                                )
                                                IconButton(
                                                    onClick = {
                                                        copyToClipboard(
                                                            "Card Number",
                                                            account.cardNumber,
                                                            "شماره کارت کپی شد"
                                                        )
                                                    }
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.ContentCopy,
                                                        contentDescription = "کپی شماره کارت",
                                                        tint = Color.White,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (!account.shabaNumber.isNullOrBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("شبا:", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f))
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.weight(1f),
                                                horizontalArrangement = Arrangement.End
                                            ) {
                                                Text(
                                                    text = CardDisplayUtils.formatShaba(account.shabaNumber),
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        textDirection = TextDirection.Ltr
                                                    ),
                                                    fontWeight = FontWeight.Medium,
                                                    color = Color.White,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false)
                                                )
                                                IconButton(
                                                    onClick = {
                                                        copyToClipboard(
                                                            "Shaba Number",
                                                            account.shabaNumber,
                                                            "شماره شبا کپی شد"
                                                        )
                                                    }
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.ContentCopy,
                                                        contentDescription = "کپی شماره شبا",
                                                        tint = Color.White,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (!account.cardExpiry.isNullOrBlank()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("انقضا:", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f))
                                            Text(account.cardExpiry.toPersianDigits(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = Color.White)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Stats Cards (Income, Expense, Count)
                item {
                    val incomeTint = MaterialTheme.incomeColor
                    val expenseTint = MaterialTheme.expenseColor
                    val animatedIncome = rememberAnimatedAmount(targetAmount = state.totalIncome, durationMillis = 480)
                    val animatedExpense = rememberAnimatedAmount(targetAmount = state.totalExpense, durationMillis = 480)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        StatBox(
                            title = "ورودی کل",
                            amountStr = if (isBalanceHidden) "••••••" else AmountFormatter.format(animatedIncome),
                            color = incomeTint,
                            modifier = Modifier.weight(1f)
                        )
                        StatBox(
                            title = "خروجی کل",
                            amountStr = if (isBalanceHidden) "••••••" else AmountFormatter.format(animatedExpense),
                            color = expenseTint,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // کارت تطبیق مانده (Balance Reconciliation Card)
                item {
                    val syncedColor = MaterialTheme.incomeColor
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = account != null) {
                                if (account != null) {
                                    onNavigateToReconciliation(account.id)
                                }
                            },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = when {
                                !state.hasSnapshots -> MaterialTheme.colorScheme.surface
                                state.isReconciliationSynced -> syncedColor.copy(alpha = 0.10f)
                                else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                            }
                        ),
                        border = when {
                            !state.hasSnapshots -> androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                            state.isReconciliationSynced -> androidx.compose.foundation.BorderStroke(1.dp, syncedColor.copy(alpha = 0.38f))
                            else -> androidx.compose.foundation.BorderStroke(1.2.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
                        }
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = when {
                                            !state.hasSnapshots -> Icons.Default.Info
                                            state.isReconciliationSynced -> Icons.Default.CheckCircle
                                            else -> Icons.Default.Warning
                                        },
                                        contentDescription = null,
                                        tint = when {
                                            !state.hasSnapshots -> MaterialTheme.colorScheme.onSurfaceVariant
                                            state.isReconciliationSynced -> syncedColor
                                            else -> MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "تطبیق مانده با بانک",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }

                                if (state.hasSnapshots && !state.isReconciliationSynced) {
                                    Button(
                                        onClick = { if (account != null) onNavigateToReconciliation(account.id) },
                                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text("بررسی اختلاف", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                    }
                                } else if (state.hasSnapshots) {
                                    TextButton(
                                        onClick = { if (account != null) onNavigateToReconciliation(account.id) }
                                    ) {
                                        Text("تاریخچه", style = MaterialTheme.typography.labelMedium)
                                    }
                                } else {
                                    TextButton(
                                        onClick = { if (account != null) onNavigateToReconciliation(account.id) }
                                    ) {
                                        Text("تراز دستی", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            when {
                                !state.hasSnapshots -> {
                                    Text(
                                        text = "برای بررسی یا تنظیم دستی موجودی با مانده بانک لمس کنید.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                state.isReconciliationSynced -> {
                                    val jalaliDate = state.latestSnapshot?.let {
                                        DateFormatter.formatDate(it.smsDate)
                                    } ?: ""
                                    Text(
                                        text = "مانده با بانک همخوان است — آخرین بررسی: $jalaliDate",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                else -> {
                                    val diffMessage = if (isBalanceHidden) {
                                        "اختلاف مانده با بانک ثبت شده است (مبالغ مخفی)"
                                    } else {
                                        val absDiff = kotlin.math.abs(state.reconciliationDiff)
                                        val diffSign = if (state.reconciliationDiff > 0L) "+" else "-"
                                        val diffStr = AmountFormatter.format(absDiff)
                                        val bankBalStr = AmountFormatter.format(state.latestSnapshot?.balance ?: 0L)
                                        val appBalStr = AmountFormatter.format(state.appBalanceAtSnapshot)
                                        "اختلاف $diffSign$diffStr با بانک (بانک: $bankBalStr / اپ: $appBalStr)"
                                    }
                                    Text(
                                        text = diffMessage,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }

                // الگوهای پیامک ذخیره‌شده این حساب (مورد ۵)
                if (account != null) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "الگوهای پیامک ذخیره‌شده (${state.patterns.size.toString().toPersianDigits()})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(
                                onClick = { onNavigateToAddPattern(account.id) }
                            ) {
                                Icon(imageVector = Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("افزودن الگو", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    if (state.patterns.isEmpty()) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onNavigateToAddPattern(account.id) },
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AutoFixHigh,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = "هنوز الگویی برای این حساب تعریف نشده است",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = "تعریف الگو",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    } else {
                        items(state.patterns, key = { it.id }) { pattern ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onNavigateToEditPattern(account.id, pattern.id) },
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AutoFixHigh,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = pattern.bankName?.ifBlank { "الگوی پیامک" } ?: "الگوی پیامک",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Bold
                                            )
                                            if (pattern.accountIdentifier.isNotBlank()) {
                                                Text(
                                                    text = "(${pattern.accountIdentifier.toPersianDigits()})",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = pattern.sampleSms,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = { onNavigateToEditPattern(account.id, pattern.id) }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "ویرایش الگو",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Transactions List Header + Search & Quick Filters
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val countLabel = if (state.hasActiveFilters) {
                                "${state.filteredTransactions.size} از ${state.transactionCount}".toPersianDigits()
                            } else {
                                "${state.transactionCount}".toPersianDigits()
                            }
                            Text(
                                text = "تراکنش‌های این حساب ($countLabel)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            if (state.hasActiveFilters) {
                                TextButton(onClick = { viewModel.clearFilters() }) {
                                    Text("پاک کردن فیلتر", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }

                        if (state.transactions.isNotEmpty()) {
                            OutlinedTextField(
                                value = state.searchQuery,
                                onValueChange = { viewModel.setSearchQuery(it) },
                                placeholder = { Text("جستجو در یادداشت، دسته یا مبلغ...") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Search,
                                        contentDescription = "جستجو"
                                    )
                                },
                                trailingIcon = {
                                    if (state.searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = "پاک کردن جستجو"
                                            )
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("account_detail_search_input")
                            )

                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val typeOptions = listOf(
                                    null to "همه انواع",
                                    TransactionType.EXPENSE to "هزینه",
                                    TransactionType.INCOME to "درآمد",
                                    TransactionType.TRANSFER to "انتقال"
                                )
                                items(typeOptions, key = { it.first?.name ?: "ALL_TYPE" }) { (type, label) ->
                                    FilterChip(
                                        selected = state.selectedTypeFilter == type,
                                        onClick = {
                                            if (type == null) {
                                                viewModel.setTypeFilter(null)
                                            } else {
                                                viewModel.setTypeFilter(type)
                                            }
                                        },
                                        label = { Text(label) },
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                }
                            }

                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(AccountDateRangeFilter.values().toList(), key = { it.name }) { period ->
                                    FilterChip(
                                        selected = state.selectedDateFilter == period,
                                        onClick = { viewModel.setDateFilter(period) },
                                        label = { Text(period.label) },
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (state.transactions.isEmpty()) {
                    item {
                        Text(
                            text = "تراکنشی برای این حساب ثبت نشده است.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else if (state.filteredTransactions.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "تراکنشی مطابق جستجو یا فیلتر فعلی یافت نشد.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { viewModel.clearFilters() }) {
                                    Text("نمایش همه تراکنش‌ها")
                                }
                            }
                        }
                    }
                } else {
                    items(state.filteredTransactions, key = { it.transaction.id }) { tx ->
                        TransactionCard(
                            transactionWithDetails = tx,
                            onClick = { onNavigateToEditTransaction(tx.transaction.id) },
                            isAmountHidden = isBalanceHidden,
                            modifier = Modifier.animateItem(
                                fadeInSpec = tween(220),
                                fadeOutSpec = tween(180),
                                placementSpec = spring(stiffness = Spring.StiffnessMediumLow)
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun StatBox(
    title: String,
    amountStr: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.1f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = amountStr,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = color
            )
        }
    }
}
