package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.ui.theme.expenseColor
import com.example.ui.theme.goldAccent
import com.example.ui.theme.incomeColor
import com.example.ui.theme.transferColor
import com.example.util.AmountFormatter
import com.example.util.BankLogoBadge
import com.example.util.DateFormatter

@Composable
fun TransactionCard(
    transactionWithDetails: TransactionWithDetails,
    onClick: () -> Unit = {},
    onToggleBookmark: (() -> Unit)? = null,
    showDate: Boolean = true,
    showBookmarkIndicator: Boolean = false,
    isAmountHidden: Boolean = false,
    modifier: Modifier = Modifier
) {
    val tx = transactionWithDetails.transaction
    val expenseTint = MaterialTheme.expenseColor
    val incomeTint = MaterialTheme.incomeColor
    val transferTint = MaterialTheme.transferColor
    val goldTint = MaterialTheme.goldAccent
    val (amountColor, amountPrefix, defaultIcon) = when (tx.type) {
        TransactionType.EXPENSE -> Triple(expenseTint, "-", transactionWithDetails.categoryIcon ?: "more_horiz")
        TransactionType.INCOME -> Triple(incomeTint, "+", transactionWithDetails.categoryIcon ?: "payments")
        TransactionType.TRANSFER -> Triple(transferTint, "", "swap_horiz")
    }

    val iconColor = transactionWithDetails.categoryColor?.let { Color(it) } ?: amountColor

    val titleText = when (tx.type) {
        TransactionType.EXPENSE, TransactionType.INCOME -> transactionWithDetails.categoryName ?: "بدون دسته‌بندی"
        TransactionType.TRANSFER -> "انتقال بین حساب‌ها"
    }

    val accountText = when (tx.type) {
        TransactionType.EXPENSE, TransactionType.INCOME -> transactionWithDetails.accountName ?: ""
        TransactionType.TRANSFER -> "${transactionWithDetails.accountName ?: ""} ← ${transactionWithDetails.toAccountName ?: ""}"
    }

    val cleanNote = remember(tx.note) {
        tx.note?.trim()?.takeIf { it.isNotBlank() && it != "برداشت" && it != "واریز" }
    }

    val secondaryLine = remember(accountText, cleanNote) {
        when {
            accountText.isNotBlank() && cleanNote != null -> "$accountText · $cleanNote"
            accountText.isNotBlank() -> accountText
            cleanNote != null -> cleanNote
            else -> ""
        }
    }

    val formattedAmount = remember(tx.amount) {
        AmountFormatter.format(tx.amount, includeCurrency = false)
    }
    val formattedDate = remember(tx.date) {
        DateFormatter.formatShort(tx.date)
    }

    val surfaceColor = MaterialTheme.colorScheme.surface

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = subtleCardBorder(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Unified composite icon: Category badge with subtle bank badge tucked at bottom-end
            Box(modifier = Modifier.size(44.dp)) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .align(Alignment.TopStart)
                        .clip(RoundedCornerShape(13.dp))
                        .background(iconColor.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    if (tx.type == TransactionType.TRANSFER) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = "انتقال",
                            tint = transferTint,
                            modifier = Modifier.size(21.dp)
                        )
                    } else {
                        Icon(
                            imageVector = getCategoryIcon(defaultIcon),
                            contentDescription = titleText,
                            tint = iconColor,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }

                if (accountText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(19.dp)
                            .align(Alignment.BottomEnd)
                            .clip(CircleShape)
                            .background(surfaceColor)
                            .border(1.5.dp, surfaceColor, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        BankLogoBadge(
                            bankId = transactionWithDetails.accountLogo,
                            accountName = transactionWithDetails.accountName,
                            cardNumber = transactionWithDetails.accountCardNumber,
                            size = 16.dp,
                            shapeRadius = 8.dp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Clean two-row layout giving full width to both title+amount and subtitle+actions
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Row(verticalAlignment = Alignment.Bottom) {
                        if (isAmountHidden) {
                            Text(
                                text = "••••••",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = amountColor,
                                maxLines = 1,
                                softWrap = false
                            )
                        } else {
                            Text(
                                text = if (amountPrefix.isNotEmpty()) "$amountPrefix$formattedAmount" else formattedAmount,
                                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Bold,
                                color = amountColor,
                                maxLines = 1,
                                softWrap = false
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "ریال",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = amountColor.copy(alpha = 0.78f),
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(bottom = 1.dp)
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = secondaryLine,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (showDate) {
                            Text(
                                text = formattedDate,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        if (onToggleBookmark != null) {
                            val bookmarkScale = remember { Animatable(1f) }
                            var previousBookmarked by remember { mutableStateOf(tx.isBookmarked) }
                            LaunchedEffect(tx.isBookmarked) {
                                if (previousBookmarked != tx.isBookmarked) {
                                    previousBookmarked = tx.isBookmarked
                                    bookmarkScale.snapTo(if (tx.isBookmarked) 1.32f else 0.82f)
                                    bookmarkScale.animateTo(
                                        targetValue = 1f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMedium
                                        )
                                    )
                                }
                            }
                            val bookmarkTint by animateColorAsState(
                                targetValue = if (tx.isBookmarked) {
                                    goldTint
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                                },
                                animationSpec = tween(180),
                                label = "bookmarkTint"
                            )
                            val interactionSource = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(
                                        interactionSource = interactionSource,
                                        indication = ripple(bounded = false, radius = 20.dp),
                                        role = Role.Button,
                                        onClick = onToggleBookmark
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (tx.isBookmarked) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                                    contentDescription = if (tx.isBookmarked) "حذف نشان" else "نشانه‌گذاری",
                                    tint = bookmarkTint,
                                    modifier = Modifier
                                        .size(17.dp)
                                        .scale(bookmarkScale.value)
                                )
                            }
                        } else if (showBookmarkIndicator && tx.isBookmarked) {
                            Icon(
                                imageVector = Icons.Filled.Bookmark,
                                contentDescription = "نشانه‌دار",
                                tint = goldTint,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
