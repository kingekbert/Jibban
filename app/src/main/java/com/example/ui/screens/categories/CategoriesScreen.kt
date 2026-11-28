package com.example.ui.screens.categories

import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.ui.components.AppSegmentedControl
import com.example.ui.components.getCategoryIcon
import com.example.ui.components.subtleCardBorder
import com.example.ui.theme.expenseColor
import com.example.ui.theme.goldAccent
import com.example.ui.theme.incomeColor
import com.example.util.AmountFormatter
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoriesScreen(
    viewModel: CategoriesViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToAddCategory: (String) -> Unit,
    onNavigateToEditCategory: (Long, String) -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("دسته‌بندی‌ها", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "بازگشت"
                        )
                    }
                }
            )
        },
        modifier = modifier
    ) { innerPadding ->
        CategoriesScreenContent(
            viewModel = viewModel,
            onNavigateToAddCategory = onNavigateToAddCategory,
            onNavigateToEditCategory = onNavigateToEditCategory,
            modifier = Modifier.padding(innerPadding)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CategoriesScreenContent(
    viewModel: CategoriesViewModel,
    onNavigateToAddCategory: (String) -> Unit,
    onNavigateToEditCategory: (Long, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val allCategories by viewModel.categories.collectAsStateWithLifecycle()
    var selectedTab by remember { mutableStateOf(0) } // 0: Expense, 1: Income
    var categoryToDelete by remember { mutableStateOf<CategoryEntity?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    val currentType = if (selectedTab == 0) CategoryType.EXPENSE else CategoryType.INCOME
    val filteredFromDb = remember(allCategories, currentType) {
        allCategories
            .filter { it.type == currentType || it.type == CategoryType.BOTH }
            .sortedWith(
                compareBy<CategoryEntity> { it.sortOrder }
                    .thenByDescending { it.isFavorite }
                    .thenBy { it.name }
            )
    }

    var orderedCategories by remember { mutableStateOf(filteredFromDb) }
    var draggedItemId by remember { mutableStateOf<Long?>(null) }
    var draggedItemOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(filteredFromDb) {
        if (draggedItemId == null) {
            orderedCategories = filteredFromDb
        }
    }

    LaunchedEffect(selectedTab) {
        draggedItemId = null
        draggedItemOffsetY = 0f
        orderedCategories = filteredFromDb
    }

    if (categoryToDelete != null) {
        AlertDialog(
            onDismissRequest = { categoryToDelete = null },
            title = { Text("حذف دسته‌بندی", fontWeight = FontWeight.Bold) },
            text = {
                Text("آیا از حذف دسته‌بندی «${categoryToDelete?.name}» اطمینان دارید؟ تراکنش‌های مرتبط حذف نخواهند شد.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val deletedCategory = categoryToDelete
                        if (deletedCategory != null) {
                            viewModel.deleteCategory(deletedCategory)
                            categoryToDelete = null
                            coroutineScope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                val result = snackbarHostState.showSnackbar(
                                    message = "دسته‌بندی «${deletedCategory.name}» حذف شد",
                                    actionLabel = "بازگردانی",
                                    duration = SnackbarDuration.Short
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    viewModel.restoreCategory(deletedCategory)
                                }
                            }
                        } else {
                            categoryToDelete = null
                        }
                    }
                ) {
                    Text("حذف", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { categoryToDelete = null }) {
                    Text("انصراف")
                }
            }
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            AppSegmentedControl(
                items = listOf("دسته‌های هزینه", "دسته‌های درآمد"),
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )

            if (orderedCategories.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "هیچ دسته‌ای یافت نشد.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("categories_reorder_list")
                        .pointerInput(selectedTab, orderedCategories.size) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { offset ->
                                    if (orderedCategories.size <= 1) return@detectDragGesturesAfterLongPress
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

                                    val currentIndex = orderedCategories.indexOfFirst { it.id == activeId }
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
                                        val targetIndex = orderedCategories.indexOfFirst { it.id == targetId }
                                        if (targetIndex != -1 && targetIndex != currentIndex) {
                                            val updated = orderedCategories.toMutableList()
                                            val moved = updated.removeAt(currentIndex)
                                            updated.add(targetIndex, moved)
                                            orderedCategories = updated
                                            draggedItemOffsetY -= (targetVisible.offset - currentVisible.offset).toFloat()
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    if (draggedItemId != null) {
                                        val finalOrder = orderedCategories
                                        draggedItemId = null
                                        draggedItemOffsetY = 0f
                                        viewModel.reorderCategories(finalOrder)
                                    }
                                },
                                onDragCancel = {
                                    draggedItemId = null
                                    draggedItemOffsetY = 0f
                                    orderedCategories = filteredFromDb
                                }
                            )
                        },
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(orderedCategories, key = { it.id }) { cat ->
                        val isDragging = draggedItemId == cat.id
                        CategoryGridCard(
                            category = cat,
                            isDragging = isDragging,
                            showReorderHandle = orderedCategories.size > 1,
                            onClick = { onNavigateToEditCategory(cat.id, cat.type.name) },
                            onDelete = { categoryToDelete = cat },
                            onToggleFavorite = { viewModel.toggleFavorite(cat) },
                            modifier = Modifier
                                .then(if (!isDragging) Modifier.animateItem() else Modifier)
                                .zIndex(if (isDragging) 10f else 0f)
                                .graphicsLayer {
                                    translationY = if (isDragging) draggedItemOffsetY else 0f
                                    scaleX = if (isDragging) 1.025f else 1f
                                    scaleY = if (isDragging) 1.025f else 1f
                                    shadowElevation = if (isDragging) 14f else 0f
                                }
                        )
                    }

                    if (orderedCategories.size > 1) {
                        item(key = "categories_reorder_hint") {
                            Text(
                                text = "برای تغییر ترتیب دسته‌بندی‌ها، روی هر کارت نگه دارید و بکشید",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp, bottom = 4.dp)
                            )
                        }
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 80.dp)
        )

        FloatingActionButton(
            onClick = { onNavigateToAddCategory(if (selectedTab == 0) "EXPENSE" else "INCOME") },
            containerColor = if (selectedTab == 0) MaterialTheme.expenseColor else MaterialTheme.incomeColor,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("add_category_fab"),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(imageVector = Icons.Default.Add, contentDescription = "افزودن دسته", tint = Color.White)
        }
    }
}

@Composable
fun CategoryGridCard(
    category: CategoryEntity,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onToggleFavorite: () -> Unit,
    isDragging: Boolean = false,
    showReorderHandle: Boolean = false,
    modifier: Modifier = Modifier
) {
    val categoryColor = Color(category.color)

    Card(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = !isDragging, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        border = subtleCardBorder(),
        colors = CardDefaults.cardColors(
            containerColor = if (isDragging) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isDragging) 4.dp else 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showReorderHandle) {
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = "تغییر ترتیب",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(categoryColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = getCategoryIcon(category.icon),
                    contentDescription = category.name,
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = category.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = when (category.type) {
                        CategoryType.EXPENSE -> "هزینه"
                        CategoryType.INCOME -> "درآمد"
                        CategoryType.BOTH -> "هزینه و درآمد"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (category.monthlyBudget > 0L && category.type != CategoryType.INCOME) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "بودجه ماهانه: ${AmountFormatter.format(category.monthlyBudget)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (category.isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                    contentDescription = if (category.isFavorite) "حذف از علاقه‌مندی" else "افزودن به علاقه‌مندی",
                    tint = if (category.isFavorite) MaterialTheme.goldAccent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(22.dp)
                )
            }

            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "حذف دسته‌بندی",
                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.75f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
fun CategoriesScreen(
    viewModel: CategoriesViewModel,
    onNavigateToAddCategory: (String) -> Unit,
    onNavigateToEditCategory: (Long, String) -> Unit,
    modifier: Modifier = Modifier
) {
    CategoriesScreenContent(
        viewModel = viewModel,
        onNavigateToAddCategory = onNavigateToAddCategory,
        onNavigateToEditCategory = onNavigateToEditCategory,
        modifier = modifier
    )
}
