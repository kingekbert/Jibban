package com.example.ui.screens.pattern_learner

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterAltOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.entity.FieldType
import com.example.data.local.entity.SmsPatternEntity
import com.example.ui.components.EmptyState
import com.example.ui.components.subtleCardBorder
import com.example.ui.theme.ExpenseColor
import com.example.util.toPersianDigits
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsPatternLearnerScreen(
    viewModel: SmsPatternLearnerViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val clipboardManager = LocalClipboardManager.current

    var patternToDelete by remember { mutableStateOf<SmsPatternEntity?>(null) }
    var selectedTokenIndexForSheet by remember { mutableStateOf<Int?>(null) }
    var showAdvancedMeta by remember { mutableStateOf(false) }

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

    selectedTokenIndexForSheet?.let { idx ->
        val field = state.extractedFields.getOrNull(idx)
        if (field != null) {
            TokenRolePickerSheet(
                field = field,
                onRoleSelected = { role ->
                    viewModel.updateFieldType(idx, role)
                },
                onDismiss = { selectedTokenIndexForSheet = null }
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("یادگیری الگوی پیامک", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "بازگشت")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Edit Banner
            if (state.editingPatternId != null) {
                item(key = "edit_banner") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "در حال ویرایش الگوی ذخیره‌شده",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            OutlinedButton(
                                onClick = { viewModel.cancelEdit() },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("انصراف", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // Step 1: Account selector & Sample SMS paste
            item(key = "step_1_input") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = subtleCardBorder(),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Account selection
                        if (state.accounts.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "۱. انتخاب حساب (اختیاری)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(state.accounts, key = { it.id }) { acc ->
                                        val isSelected = state.selectedAccountId == acc.id
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = { viewModel.selectAccount(acc.id) },
                                            label = { Text(acc.name) }
                                        )
                                    }
                                }
                            }
                        }

                        // SMS header + 1-tap paste
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "۲. متن یک پیامک بانکی را وارد کنید",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Surface(
                                onClick = {
                                    val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                                    if (clip.isNotBlank()) {
                                        viewModel.setSampleSms(clip)
                                        viewModel.analyzeSms()
                                    } else {
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar("کلیپ‌بورد خالی است")
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                modifier = Modifier.testTag("pattern_paste_sms_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentPaste,
                                        contentDescription = "جای‌گذاری",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = "جای‌گذاری و تشخیص",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = state.sampleSms,
                            onValueChange = { viewModel.setSampleSms(it) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(118.dp)
                                .testTag("pattern_sample_sms_input"),
                            placeholder = {
                                Text("متن کامل یک پیامک واریز یا برداشت را اینجا بگذارید تا اجزای آن خودکار شناسایی شوند...")
                            },
                            shape = RoundedCornerShape(12.dp)
                        )

                        Button(
                            onClick = { viewModel.analyzeSms() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("pattern_analyze_button"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(imageVector = Icons.Default.AutoAwesome, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (state.extractedFields.isEmpty()) "تشخیص هوشمند اجزای پیامک" else "تحلیل مجدد خودکار",
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Collapsible bank name & account identifier settings
                        Surface(
                            onClick = { showAdvancedMeta = !showAdvancedMeta },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = buildString {
                                        append("مشخصات الگو")
                                        if (state.bankName.isNotBlank()) append(": ${state.bankName}")
                                        if (state.accountIdentifier.isNotBlank()) append(" (${state.accountIdentifier.takeLast(6)})")
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = if (showAdvancedMeta) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        AnimatedVisibility(visible = showAdvancedMeta) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = state.bankName,
                                    onValueChange = { viewModel.setBankName(it) },
                                    label = { Text("نام بانک") },
                                    placeholder = { Text("مثلاً تجارت") },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp)
                                )
                                OutlinedTextField(
                                    value = state.accountIdentifier,
                                    onValueChange = { viewModel.setAccountIdentifier(it) },
                                    label = { Text("شناسه حساب") },
                                    placeholder = { Text("شماره حساب یا کارت") },
                                    modifier = Modifier.weight(1.2f),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Step 2: Live Preview + Interactive SMS Bubble + Quick Brush + Save
            if (state.extractedFields.isNotEmpty()) {
                item(key = "step_2_preview") {
                    val hasAmountTagged = state.extractedFields.any { it.fieldType == FieldType.AMOUNT }
                    LiveParsedPreviewCard(
                        preview = state.previewParsedSms,
                        hasAmountTagged = hasAmountTagged,
                        autoDetectedCount = state.autoDetectedCount
                    )
                }

                item(key = "step_2_interactive_bubble") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "۳. بررسی و اصلاح برچسب‌ها",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            TextButton(
                                onClick = { viewModel.analyzeSms() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("تشخیص مجدد", style = MaterialTheme.typography.labelSmall)
                            }
                        }

                        QuickBrushRoleBar(
                            activeRole = state.activeBrushRole,
                            onSelectRole = { role -> viewModel.setActiveBrushRole(role) }
                        )

                        InteractiveSmsTokenBubble(
                            fields = state.extractedFields,
                            onTokenTap = { index ->
                                val brush = state.activeBrushRole
                                if (brush != null) {
                                    viewModel.updateFieldType(index, brush)
                                } else {
                                    selectedTokenIndexForSheet = index
                                }
                            }
                        )
                    }
                }

                item(key = "step_2_save") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state.editingPatternId != null) {
                            OutlinedButton(
                                onClick = { viewModel.cancelEdit() },
                                modifier = Modifier
                                    .weight(0.35f)
                                    .height(50.dp),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("انصراف")
                            }
                        }
                        Button(
                            onClick = { viewModel.savePattern() },
                            enabled = !state.isLoading,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("pattern_save_button"),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                        ) {
                            if (state.isLoading) {
                                androidx.compose.material3.CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                            } else {
                                Icon(imageVector = Icons.Default.Check, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (state.editingPatternId != null) "به‌روزرسانی الگوی هوشمند" else "تأیید و ذخیره الگو",
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Existing Saved Patterns (Searchable & Filterable)
            item(key = "saved_patterns_header") {
                val filteredCount = state.filteredPatterns.size
                val totalCount = state.existingPatterns.size

                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "الگوهای فعال ذخیره‌شده",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (totalCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        ) {
                            Text(
                                text = if (state.hasActivePatternFilters) {
                                    "${filteredCount.toPersianDigits()} از ${totalCount.toPersianDigits()} الگو"
                                } else {
                                    "${totalCount.toPersianDigits()} الگو"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            if (state.existingPatterns.isEmpty()) {
                item(key = "patterns_empty") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        )
                    ) {
                        EmptyState(
                            icon = Icons.Default.AutoAwesome,
                            title = "هنوز الگوی پیامکی ذخیره نشده است",
                            subtitle = "متن یک پیامک بانکی را در کادر بالا جای‌گذاری کنید تا اجزای آن خودکار تشخیص داده شوند و اولین الگوی شما ساخته شود.",
                            buttonText = null,
                            compact = true,
                            testTag = "patterns_empty_state"
                        )
                    }
                }
            } else {
                item(key = "patterns_search_filter") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.patternSearchQuery,
                            onValueChange = { viewModel.setPatternSearchQuery(it) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("pattern_search_input"),
                            placeholder = { Text("جستجو بر اساس بانک، شماره حساب یا متن پیامک...") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "جستجو در الگوها",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            trailingIcon = if (state.patternSearchQuery.isNotEmpty()) {
                                {
                                    IconButton(onClick = { viewModel.setPatternSearchQuery("") }) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "پاک کردن جستجو"
                                        )
                                    }
                                }
                            } else null,
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp)
                        )

                        val hasFilterOptions = state.selectedAccount != null || state.availableBankFilters.isNotEmpty()
                        if (hasFilterOptions) {
                            LazyRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("pattern_filter_chips"),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item(key = "filter_all") {
                                    FilterChip(
                                        selected = !state.filterOnlySelectedAccount && state.selectedBankFilter == null,
                                        onClick = {
                                            viewModel.setFilterOnlySelectedAccount(false)
                                            viewModel.setBankFilter(null)
                                        },
                                        label = { Text("همه (${state.existingPatterns.size.toPersianDigits()})") },
                                        modifier = Modifier.testTag("pattern_filter_all")
                                    )
                                }

                                state.selectedAccount?.let { selectedAcc ->
                                    item(key = "filter_selected_account") {
                                        FilterChip(
                                            selected = state.filterOnlySelectedAccount,
                                            onClick = {
                                                viewModel.setFilterOnlySelectedAccount(!state.filterOnlySelectedAccount)
                                            },
                                            label = { Text("حساب: ${selectedAcc.name}") },
                                            modifier = Modifier.testTag("pattern_filter_selected_account")
                                        )
                                    }
                                }

                                items(state.availableBankFilters, key = { "bank_$it" }) { bank ->
                                    val activeBankFilter = state.selectedBankFilter
                                    val isBankSelected = activeBankFilter != null &&
                                        SmsPatternLearnerViewModel.normalizeSearchText(activeBankFilter) ==
                                        SmsPatternLearnerViewModel.normalizeSearchText(bank)
                                    FilterChip(
                                        selected = isBankSelected,
                                        onClick = { viewModel.setBankFilter(bank) },
                                        label = { Text(bank) }
                                    )
                                }
                            }
                        }
                    }
                }

                if (state.filteredPatterns.isEmpty()) {
                    item(key = "patterns_filtered_empty") {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            )
                        ) {
                            EmptyState(
                                icon = Icons.Default.SearchOff,
                                title = "الگویی با این جستجو یا فیلتر پیدا نشد",
                                subtitle = "عبارت جستجو را تغییر دهید یا فیلترهای فعال را پاک کنید تا همه الگوهای ذخیره‌شده نمایش داده شوند.",
                                buttonText = "پاک کردن جستجو و فیلتر",
                                buttonIcon = Icons.Default.FilterAltOff,
                                onButtonClick = { viewModel.clearPatternSearchAndFilters() },
                                compact = true,
                                testTag = "patterns_filtered_empty_state"
                            )
                        }
                    }
                } else {
                    items(state.filteredPatterns, key = { it.id }) { pattern ->
                        val isCurrentlyEditing = state.editingPatternId == pattern.id
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.editPattern(pattern)
                                    coroutineScope.launch { listState.animateScrollToItem(0) }
                                },
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isCurrentlyEditing) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            ),
                            border = if (isCurrentlyEditing) {
                                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                subtleCardBorder()
                            },
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            pattern.bankName ?: "بانک نامشخص",
                                            fontWeight = FontWeight.Bold,
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        if (isCurrentlyEditing) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "در حال ویرایش",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                    if (pattern.accountIdentifier.isNotBlank()) {
                                        Text(
                                            "شناسه: ${pattern.accountIdentifier}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        pattern.sampleSms.replace("\n", " ").take(65) +
                                            if (pattern.sampleSms.length > 65) "..." else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = {
                                            viewModel.editPattern(pattern)
                                            coroutineScope.launch { listState.animateScrollToItem(0) }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "ویرایش",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    IconButton(onClick = { patternToDelete = pattern }) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "حذف",
                                            tint = MaterialTheme.colorScheme.error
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

    patternToDelete?.let { pattern ->
        val patternTitle = pattern.bankName?.takeIf { it.isNotBlank() } ?: "بانک نامشخص"
        AlertDialog(
            onDismissRequest = { patternToDelete = null },
            title = { Text("حذف الگوی پیامک", fontWeight = FontWeight.Bold) },
            text = {
                Text("آیا از حذف الگوی پیامک «$patternTitle» مطمئن هستید؟")
            },
            confirmButton = {
                Button(
                    onClick = {
                        val deletedPattern = pattern
                        viewModel.deletePattern(deletedPattern.id)
                        patternToDelete = null
                        coroutineScope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            val result = snackbarHostState.showSnackbar(
                                message = "الگوی «$patternTitle» حذف شد",
                                actionLabel = "بازگردانی",
                                duration = SnackbarDuration.Short
                            )
                            if (result == SnackbarResult.ActionPerformed) {
                                viewModel.restorePattern(deletedPattern)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ExpenseColor)
                ) {
                    Text("حذف")
                }
            },
            dismissButton = {
                TextButton(onClick = { patternToDelete = null }) {
                    Text("انصراف")
                }
            }
        )
    }
}
