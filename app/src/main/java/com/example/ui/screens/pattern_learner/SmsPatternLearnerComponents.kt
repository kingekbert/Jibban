package com.example.ui.screens.pattern_learner

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.entity.ExtractedField
import com.example.data.local.entity.FieldType
import com.example.data.local.entity.TransactionType
import com.example.ui.components.subtleCardBorder
import com.example.ui.theme.expenseColor
import com.example.ui.theme.incomeColor
import com.example.util.AmountFormatter
import com.example.util.DateFormatter
import com.example.util.ParsedSms
import com.example.util.toPersianDigits

internal data class QuickRoleOption(
    val fieldType: FieldType,
    val shortLabel: String,
    val description: String,
    val icon: ImageVector
)

internal val ESSENTIAL_ROLES = listOf(
    QuickRoleOption(
        fieldType = FieldType.AMOUNT,
        shortLabel = "مبلغ",
        description = "عدد اصلی تراکنش (واریز یا برداشت)",
        icon = Icons.Default.AttachMoney
    ),
    QuickRoleOption(
        fieldType = FieldType.SIGN,
        shortLabel = "علامت (+/-)",
        description = "علامت منفی یا مثبت کنار مبلغ",
        icon = Icons.Default.SwapVert
    ),
    QuickRoleOption(
        fieldType = FieldType.TRANSACTION_TYPE,
        shortLabel = "کلمه نوع",
        description = "کلماتی مثل برداشت، واریز یا خرید",
        icon = Icons.Default.SwapVert
    ),
    QuickRoleOption(
        fieldType = FieldType.BALANCE,
        shortLabel = "مانده",
        description = "موجودی باقی‌مانده پس از تراکنش",
        icon = Icons.Default.AccountBalanceWallet
    ),
    QuickRoleOption(
        fieldType = FieldType.ACCOUNT_IDENTIFIER,
        shortLabel = "شماره حساب",
        description = "شماره حساب یا ۴ رقم کارت برای تشخیص حساب",
        icon = Icons.Default.CreditCard
    ),
    QuickRoleOption(
        fieldType = FieldType.DESCRIPTION,
        shortLabel = "توضیحات",
        description = "شرح یا نام پذیرنده (اختیاری)",
        icon = Icons.Default.Description
    ),
    QuickRoleOption(
        fieldType = FieldType.BANK_NAME,
        shortLabel = "نام بانک",
        description = "نام بانک در متن پیامک (اختیاری)",
        icon = Icons.Default.AccountBalance
    )
)

internal val DATETIME_ROLES = listOf(
    QuickRoleOption(FieldType.DATE_YEAR, "سال", "سال تاریخ شمسی (مثلاً ۱۴۰۵)", Icons.Default.Schedule),
    QuickRoleOption(FieldType.DATE_MONTH, "ماه", "ماه تاریخ شمسی (۱ تا ۱۲)", Icons.Default.Schedule),
    QuickRoleOption(FieldType.DATE_DAY, "روز", "روز ماه (۱ تا ۳۱)", Icons.Default.Schedule),
    QuickRoleOption(FieldType.TIME_HOUR, "ساعت", "ساعت انجام تراکنش", Icons.Default.Schedule),
    QuickRoleOption(FieldType.TIME_MINUTE, "دقیقه", "دقیقه انجام تراکنش", Icons.Default.Schedule)
)

@Composable
internal fun roleAccentColor(fieldType: FieldType?): Color {
    return when (fieldType) {
        FieldType.AMOUNT -> MaterialTheme.incomeColor
        FieldType.SIGN, FieldType.TRANSACTION_TYPE -> MaterialTheme.colorScheme.primary
        FieldType.BALANCE -> MaterialTheme.colorScheme.tertiary
        FieldType.ACCOUNT_IDENTIFIER -> MaterialTheme.colorScheme.secondary
        FieldType.BANK_NAME -> MaterialTheme.colorScheme.secondary
        FieldType.DESCRIPTION -> MaterialTheme.colorScheme.primary
        FieldType.DATE_YEAR, FieldType.DATE_MONTH, FieldType.DATE_DAY,
        FieldType.TIME_HOUR, FieldType.TIME_MINUTE -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.outline
    }
}

internal fun shortRoleLabel(fieldType: FieldType?): String {
    return when (fieldType) {
        FieldType.AMOUNT -> "مبلغ"
        FieldType.SIGN -> "علامت"
        FieldType.TRANSACTION_TYPE -> "نوع"
        FieldType.BALANCE -> "مانده"
        FieldType.ACCOUNT_IDENTIFIER -> "حساب"
        FieldType.BANK_NAME -> "بانک"
        FieldType.DESCRIPTION -> "توضیح"
        FieldType.DATE_YEAR -> "سال"
        FieldType.DATE_MONTH -> "ماه"
        FieldType.DATE_DAY -> "روز"
        FieldType.TIME_HOUR -> "ساعت"
        FieldType.TIME_MINUTE -> "دقیقه"
        else -> ""
    }
}

@Composable
internal fun LiveParsedPreviewCard(
    preview: ParsedSms?,
    hasAmountTagged: Boolean,
    autoDetectedCount: Int
) {
    val incomeTint = MaterialTheme.incomeColor
    val expenseTint = MaterialTheme.expenseColor
    val isReady = preview != null && (preview.amount ?: 0L) > 0L

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pattern_live_preview_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isReady) {
                incomeTint.copy(alpha = 0.08f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isReady) incomeTint.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (isReady) Icons.Default.CheckCircle else Icons.Default.Info,
                        contentDescription = null,
                        tint = if (isReady) incomeTint else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (isReady) "تشخیص آماده ذخیره است" else "نیاز به انتخاب مبلغ",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (isReady) incomeTint else MaterialTheme.colorScheme.onSurface
                    )
                }

                if (autoDetectedCount > 0 && isReady) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = incomeTint.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = "تشخیص خودکار",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = incomeTint,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            if (isReady && preview != null) {
                val txType = preview.transactionType ?: TransactionType.EXPENSE
                val isIncome = txType == TransactionType.INCOME
                val typeColor = if (isIncome) incomeTint else expenseTint
                val typeLabel = if (isIncome) "واریز (درآمد)" else "برداشت (هزینه)"

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = typeColor.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = typeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = typeColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }

                    Text(
                        text = AmountFormatter.format(preview.amount ?: 0L),
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.ExtraBold,
                        color = typeColor,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                HorizontalDivider(
                    thickness = 0.6.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    preview.balance?.let { bal ->
                        Column {
                            Text(
                                text = "مانده حساب",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = AmountFormatter.format(bal),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    preview.date?.let { ts ->
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "تاریخ تراکنش",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = DateFormatter.formatDateTime(ts),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = if (!hasAmountTagged) {
                        "روی عدد مربوط به مبلغ در حباب پیامک زیر بزنید و برچسب «مبلغ» را انتخاب کنید."
                    } else {
                        "در صورت نیاز روی هر بخش از پیامک زیر بزنید تا برچسب آن را اصلاح کنید."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun QuickBrushRoleBar(
    activeRole: FieldType?,
    onSelectRole: (FieldType?) -> Unit
) {
    val quickRoles = remember {
        listOf(
            FieldType.AMOUNT to "مبلغ",
            FieldType.SIGN to "علامت +/-",
            FieldType.TRANSACTION_TYPE to "کلمه نوع",
            FieldType.BALANCE to "مانده",
            FieldType.ACCOUNT_IDENTIFIER to "شماره حساب",
            FieldType.DESCRIPTION to "توضیحات",
            FieldType.IGNORE to "پاک کردن"
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (activeRole != null) {
                "حالت انتخاب سریع فعال است — حالا روی بخش مورد نظر در پیامک بزنید"
            } else {
                "برای ویرایش، روی هر بخش پیامک بزنید یا ابتدا یک برچسب سریع انتخاب کنید:"
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (activeRole != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (activeRole != null) FontWeight.Bold else FontWeight.Normal
        )

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            items(quickRoles, key = { it.first.name }) { (role, label) ->
                val selected = activeRole == role
                val accent = if (role == FieldType.IGNORE) MaterialTheme.colorScheme.error else roleAccentColor(role)
                Surface(
                    onClick = { onSelectRole(role) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) accent else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = if (selected) null else subtleCardBorder(0.7f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InteractiveSmsTokenBubble(
    fields: List<ExtractedField>,
    onTokenTap: (index: Int) -> Unit
) {
    val groupedByLine = remember(fields) {
        fields.withIndex().groupBy { it.value.lineIndex }.toSortedMap()
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pattern_sms_token_bubble"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = subtleCardBorder(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            groupedByLine.forEach { (_, indexedTokens) ->
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    indexedTokens.forEach { (globalIndex, field) ->
                        val type = field.fieldType ?: FieldType.IGNORE
                        val isTagged = type != FieldType.IGNORE
                        val accent = roleAccentColor(type)
                        val roleBadge = shortRoleLabel(type)

                        Surface(
                            onClick = { onTokenTap(globalIndex) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isTagged) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(
                                width = if (isTagged) 1.2.dp else 0.7.dp,
                                color = if (isTagged) accent.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = field.text,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    fontWeight = if (isTagged) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isTagged) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (isTagged && roleBadge.isNotEmpty()) {
                                    Text(
                                        text = roleBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = accent
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TokenRolePickerSheet(
    field: ExtractedField,
    onRoleSelected: (FieldType) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentType = field.fieldType ?: FieldType.IGNORE
    var showDateTimeSection by remember {
        mutableStateOf(
            currentType in setOf(
                FieldType.DATE_YEAR,
                FieldType.DATE_MONTH,
                FieldType.DATE_DAY,
                FieldType.TIME_HOUR,
                FieldType.TIME_MINUTE
            )
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "این بخش از پیامک چیست؟",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "مقدار انتخاب‌شده: «${field.text}»",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (currentType != FieldType.IGNORE) {
                    Surface(
                        onClick = {
                            onRoleSelected(FieldType.IGNORE)
                            onDismiss()
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.RemoveCircleOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "حذف برچسب",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            ESSENTIAL_ROLES.forEach { option ->
                RoleSheetOptionRow(
                    option = option,
                    selected = currentType == option.fieldType,
                    onClick = {
                        onRoleSelected(option.fieldType)
                        onDismiss()
                    }
                )
            }

            Surface(
                onClick = { showDateTimeSection = !showDateTimeSection },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "بخش‌های تاریخ و ساعت (خودکار تشخیص داده می‌شود)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Icon(
                        imageVector = if (showDateTimeSection) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            AnimatedVisibility(visible = showDateTimeSection) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DATETIME_ROLES.forEach { option ->
                        RoleSheetOptionRow(
                            option = option,
                            selected = currentType == option.fieldType,
                            onClick = {
                                onRoleSelected(option.fieldType)
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleSheetOptionRow(
    option: QuickRoleOption,
    selected: Boolean,
    onClick: () -> Unit
) {
    val accent = roleAccentColor(option.fieldType)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = if (selected) BorderStroke(1.2.dp, accent) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = option.icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = option.shortLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (selected) accent else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = option.description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "انتخاب‌شده",
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
