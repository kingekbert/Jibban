package com.example.ui.screens.accounts

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.entity.AccountEntity
import com.example.data.local.relation.AccountWithBalance
import com.example.ui.components.subtleCardBorder
import com.example.util.AmountFormatter
import com.example.util.BalancePrivacyState
import com.example.util.BankLogoBadge
import com.example.util.BankLogos
import com.example.util.CardDisplayUtils
import com.example.util.toPersianDigits

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountsScreen(
    viewModel: AccountsViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToAddAccount: () -> Unit,
    onNavigateToEditAccount: (Long) -> Unit,
    onNavigateToAccountDetails: (Long) -> Unit,
    onNavigateToPatternLearner: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(Unit) {
        BalancePrivacyState.ensureInitialized(context)
    }
    val isBalanceHidden by BalancePrivacyState.isBalanceHidden.collectAsStateWithLifecycle()
    val accounts by viewModel.accountsWithBalance.collectAsStateWithLifecycle()
    val patterns by viewModel.allPatterns.collectAsStateWithLifecycle()
    var accountToDelete by remember { mutableStateOf<AccountEntity?>(null) }

    val listState = rememberLazyListState()
    var orderedAccounts by remember { mutableStateOf(accounts) }
    var draggedItemId by remember { mutableStateOf<Long?>(null) }
    var draggedItemOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(accounts, draggedItemId) {
        if (draggedItemId == null) {
            orderedAccounts = accounts
        }
    }

    if (accountToDelete != null) {
        AlertDialog(
            onDismissRequest = { accountToDelete = null },
            title = { Text("حذف حساب", fontWeight = FontWeight.Bold) },
            text = {
                Text("آیا از حذف حساب «${accountToDelete?.name}» اطمینان دارید؟ تراکنش‌های مرتبط حذف نخواهند شد.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        accountToDelete?.let { viewModel.deleteAccount(it) }
                        accountToDelete = null
                    }
                ) {
                    Text("حذف", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { accountToDelete = null }) {
                    Text("انصراف")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("حساب‌ها", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "بازگشت"
                        )
                    }
                },
                actions = {
                    if (accounts.isNotEmpty()) {
                        IconButton(
                            onClick = { BalancePrivacyState.toggle(context) },
                            modifier = Modifier.testTag("accounts_balance_visibility_toggle")
                        ) {
                            Icon(
                                imageVector = if (isBalanceHidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (isBalanceHidden) "نمایش موجودی حساب‌ها" else "مخفی کردن موجودی حساب‌ها"
                            )
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onNavigateToAddAccount,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("accounts_add_fab")
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "افزودن حساب"
                )
            }
        },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (orderedAccounts.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "هیچ حسابی یافت نشد. جهت افزودن، دکمه + را بزنید.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(orderedAccounts.size) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { offset ->
                                    if (orderedAccounts.size <= 1) return@detectDragGesturesAfterLongPress
                                    val hitItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
                                        info.key is Long &&
                                            offset.y.toInt() in info.offset..(info.offset + info.size)
                                    }
                                    val key = hitItem?.key as? Long
                                    if (key != null) {
                                        draggedItemId = key
                                        draggedItemOffsetY = 0f
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    val activeId = draggedItemId ?: return@detectDragGesturesAfterLongPress
                                    change.consume()
                                    draggedItemOffsetY += dragAmount.y

                                    val currentIndex = orderedAccounts.indexOfFirst { it.account.id == activeId }
                                    if (currentIndex == -1) return@detectDragGesturesAfterLongPress

                                    val currentVisible = listState.layoutInfo.visibleItemsInfo
                                        .firstOrNull { it.key == activeId }
                                        ?: return@detectDragGesturesAfterLongPress

                                    val draggedCenterY = currentVisible.offset + (currentVisible.size / 2f) + draggedItemOffsetY

                                    val targetVisible = listState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
                                        info.key is Long &&
                                            info.key != activeId &&
                                            draggedCenterY >= info.offset &&
                                            draggedCenterY <= (info.offset + info.size)
                                    }

                                    if (targetVisible != null) {
                                        val targetId = targetVisible.key as Long
                                        val targetIndex = orderedAccounts.indexOfFirst { it.account.id == targetId }
                                        if (targetIndex != -1 && targetIndex != currentIndex) {
                                            val updated = orderedAccounts.toMutableList()
                                            val moved = updated.removeAt(currentIndex)
                                            updated.add(targetIndex, moved)
                                            orderedAccounts = updated
                                            draggedItemOffsetY -= (targetVisible.offset - currentVisible.offset).toFloat()
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    if (draggedItemId != null) {
                                        val finalOrder = orderedAccounts
                                        draggedItemId = null
                                        draggedItemOffsetY = 0f
                                        viewModel.reorderAccounts(finalOrder)
                                    }
                                },
                                onDragCancel = {
                                    draggedItemId = null
                                    draggedItemOffsetY = 0f
                                    orderedAccounts = accounts
                                }
                            )
                        },
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(orderedAccounts, key = { _, it -> it.account.id }) { _, item ->
                        val isDragging = item.account.id == draggedItemId
                        val scale by animateFloatAsState(
                            targetValue = if (isDragging) 1.03f else 1f,
                            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                            label = "accountDragScale"
                        )
                        val elevation by animateDpAsState(
                            targetValue = if (isDragging) 10.dp else 0.dp,
                            label = "accountDragElevation"
                        )
                        val hasPattern = patterns.any { p ->
                            p.bankName.equals(item.account.name, ignoreCase = true) ||
                                (p.accountIdentifier.isNotBlank() && (
                                    item.account.cardNumber?.endsWith(p.accountIdentifier) == true ||
                                        item.account.shabaNumber?.contains(p.accountIdentifier) == true
                                    ))
                        }

                        AccountListItem(
                            accountWithBalance = item,
                            hasPattern = hasPattern,
                            isBalanceHidden = isBalanceHidden,
                            isDragging = isDragging,
                            elevation = elevation,
                            onClick = {
                                if (draggedItemId == null) {
                                    onNavigateToAccountDetails(item.account.id)
                                }
                            },
                            onEdit = { onNavigateToEditAccount(item.account.id) },
                            onDelete = { accountToDelete = item.account },
                            onPatternClick = {
                                onNavigateToPatternLearner?.invoke(item.account.id)
                            },
                            modifier = Modifier
                                .then(if (isDragging) Modifier else Modifier.animateItem())
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer {
                                    translationY = if (isDragging) draggedItemOffsetY else 0f
                                    scaleX = scale
                                    scaleY = scale
                                }
                        )
                    }

                    if (orderedAccounts.size > 1) {
                        item(key = "reorder_hint_footer") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DragIndicator,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "برای تغییر ترتیب حساب‌ها، کارت را نگه دارید و بکشید",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AccountListItem(
    accountWithBalance: AccountWithBalance,
    hasPattern: Boolean = false,
    isBalanceHidden: Boolean = false,
    isDragging: Boolean = false,
    elevation: androidx.compose.ui.unit.Dp = 0.dp,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPatternClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val account = accountWithBalance.account
    val detectedBank = BankLogos.getBankById(account.logoResName)
        ?: BankLogos.detectBank(account.cardNumber, account.name)
    val cardColor = detectedBank?.color?.let { Color(it) } ?: Color(account.color)
    var showMenu by remember { mutableStateOf(false) }

    val hasMaskedCard = !account.cardNumber.isNullOrBlank() && account.cardNumber.filter { it.isDigit() }.length >= 4
    val subtitleText = when {
        hasMaskedCard -> CardDisplayUtils.formatMaskedCard(account.cardNumber)
        !account.shabaNumber.isNullOrBlank() -> "شماره شبا ثبت شده"
        else -> null
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 82.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isDragging) {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.92f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        border = if (isDragging) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            subtleCardBorder()
        },
        elevation = CardDefaults.cardElevation(defaultElevation = elevation)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BankLogoBadge(
                bankId = account.logoResName,
                logoImage = account.logoImage,
                accountName = account.name,
                cardNumber = account.cardNumber,
                size = 50.dp,
                shapeRadius = 14.dp,
                fallbackColor = cardColor
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = account.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hasPattern) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "الگو",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                if (subtitleText != null) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                            textDirection = if (hasMaskedCard) TextDirection.Ltr else TextDirection.Content
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (isBalanceHidden) "•••••• ریال" else AmountFormatter.format(accountWithBalance.currentBalance),
                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = "${accountWithBalance.transactionCount} تراکنش".toPersianDigits(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(imageVector = Icons.Default.MoreVert, contentDescription = "عملیات")
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("ویرایش حساب") },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = "ویرایش") },
                        onClick = {
                            showMenu = false
                            onEdit()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("الگوی پیامک") },
                        leadingIcon = { Icon(Icons.Default.AutoFixHigh, contentDescription = "الگوی پیامک") },
                        onClick = {
                            showMenu = false
                            onPatternClick()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("حذف", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = "حذف", tint = MaterialTheme.colorScheme.error) },
                        onClick = {
                            showMenu = false
                            onDelete()
                        }
                    )
                }
            }
        }
    }
}
