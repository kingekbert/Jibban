package com.example.ui.navigation

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.FinTrackApp
import com.example.MainActivity
import com.example.ui.screens.import_sms.SharedSmsHolder
import com.example.ui.screens.scan_sms.ScanSmsDataHolder
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.ui.screens.scan_sms.SharedScanViewModel
import com.example.util.SmsAccountMatcher
import com.example.util.SmsHashUtil

internal fun NavHostController.navigateSingleTop(route: String) {
    navigate(route) {
        launchSingleTop = true
    }
}

internal fun NavHostController.navigateToBottomTab(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

internal fun NavHostController.safePopBackStack() {
    if (currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
        popBackStack()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavGraph(
    app: FinTrackApp,
    isAppLocked: Boolean = false,
    pendingNavigationCommand: MainActivity.PendingNavigationCommand? = null,
    onNavigationCommandConsumed: (Long) -> Unit = {},
    navController: NavHostController = rememberNavController(),
    onThemeChanged: (String) -> Unit = {}
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val sharedScanViewModel: SharedScanViewModel = viewModel()
    var isFullscreenMode by remember { mutableStateOf(false) }

    LaunchedEffect(currentRoute) {
        if (currentRoute != Screen.Transactions.route && currentRoute != Screen.Reports.route) {
            isFullscreenMode = false
        }
    }

    LaunchedEffect(pendingNavigationCommand?.eventId, isAppLocked) {
        val cmd = pendingNavigationCommand ?: return@LaunchedEffect
        if (isAppLocked) return@LaunchedEffect

        val sharedSmsText = cmd.sharedSmsText
        when {
            !sharedSmsText.isNullOrBlank() -> {
                val allAccounts = try { app.appModule.accountRepository.getAllAccountsList() } catch (_: Exception) { emptyList() }
                val allSenders = try { app.appModule.accountSmsSenderRepository.getAllSendersList() } catch (_: Exception) { emptyList() }
                val patterns = try { app.appModule.smsPatternRepository.getActivePatternsList() } catch (_: Exception) { emptyList() }
                val sharedSender = SharedSmsHolder.sharedSender ?: ""
                val (parsed, senderAccount) = SmsAccountMatcher.parseSmsWithSenderPriority(
                    body = sharedSmsText,
                    smsSender = sharedSender,
                    allAccounts = allAccounts,
                    allSenders = allSenders,
                    patterns = patterns
                )
                if (parsed.amount != null && parsed.amount > 0 && parsed.transactionType != null) {
                    val effectiveParsed = parsed.copy(
                        bankName = if (parsed.bankName.isNullOrBlank()) senderAccount?.name else parsed.bankName,
                        accountIdentifier = if (parsed.accountIdentifier.isNullOrBlank()) (senderAccount?.cardNumber?.takeLast(4) ?: "") else parsed.accountIdentifier
                    )
                    val smsDate = parsed.date ?: System.currentTimeMillis()
                    val hash = SmsHashUtil.calculateHash(
                        sender = sharedSender,
                        amount = parsed.amount,
                        date = smsDate,
                        text = sharedSmsText,
                        transactionType = parsed.transactionType,
                        accountIdentifier = effectiveParsed.accountIdentifier
                    )
                    val item = ScannedSmsItem(
                        id = hash,
                        parsedSms = effectiveParsed,
                        rawText = sharedSmsText,
                        smsHash = hash,
                        date = smsDate,
                        isRecognized = true,
                        isRegistered = false,
                        sender = sharedSender
                    )
                    SharedSmsHolder.sharedText = null
                    SharedSmsHolder.sharedSender = null
                    sharedScanViewModel.setPendingScanItem(item)
                    ScanSmsDataHolder.selectedItem = item
                    navController.navigateSingleTop(Screen.PreConfirm.route)
                } else {
                    SharedSmsHolder.sharedText = null
                    navController.navigateSingleTop(Screen.ImportSms.createRoute(sharedSmsText))
                }
            }
            cmd.navigateToWidgetScan -> {
                navController.navigateSingleTop(Screen.WidgetScan.route)
            }
            cmd.navigateToScanSms -> {
                navController.navigateSingleTop(Screen.ScanSms.route)
            }
            cmd.navigateToRoute == "cheques" -> {
                navController.navigateSingleTop(Screen.Cheques.route)
            }
            cmd.navigateToRoute == "recurring" -> {
                navController.navigateSingleTop(Screen.Recurring.route)
            }
            cmd.navigateToRoute == "import_sms" -> {
                navController.navigateSingleTop(Screen.ImportSms.createRoute())
            }
        }
        onNavigationCommandConsumed(cmd.eventId)
    }

    val showBottomBar = (currentRoute in bottomNavRoutes) && !isFullscreenMode

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                AppBottomNavigationBar(
                    currentRoute = currentRoute,
                    navController = navController
                )
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Dashboard.route,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            enterTransition = {
                val isTabSwitch = initialState.destination.route in bottomNavRoutes &&
                    targetState.destination.route in bottomNavRoutes
                if (isTabSwitch) {
                    fadeIn(animationSpec = tween(190))
                } else {
                    slideInHorizontally(
                        animationSpec = tween(240, easing = FastOutSlowInEasing),
                        initialOffsetX = { fullWidth -> -fullWidth / 6 }
                    ) + fadeIn(animationSpec = tween(200))
                }
            },
            exitTransition = {
                val isTabSwitch = initialState.destination.route in bottomNavRoutes &&
                    targetState.destination.route in bottomNavRoutes
                if (isTabSwitch) {
                    fadeOut(animationSpec = tween(150))
                } else {
                    fadeOut(animationSpec = tween(160))
                }
            },
            popEnterTransition = {
                val isTabSwitch = initialState.destination.route in bottomNavRoutes &&
                    targetState.destination.route in bottomNavRoutes
                if (isTabSwitch) {
                    fadeIn(animationSpec = tween(190))
                } else {
                    fadeIn(animationSpec = tween(200))
                }
            },
            popExitTransition = {
                val isTabSwitch = initialState.destination.route in bottomNavRoutes &&
                    targetState.destination.route in bottomNavRoutes
                if (isTabSwitch) {
                    fadeOut(animationSpec = tween(150))
                } else {
                    slideOutHorizontally(
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                        targetOffsetX = { fullWidth -> -fullWidth / 6 }
                    ) + fadeOut(animationSpec = tween(180))
                }
            }
        ) {
            addCoreRoutes(
                app = app,
                navController = navController,
                onToggleFullscreen = { isFullscreenMode = it }
            )
            addSmsRoutes(
                app = app,
                navController = navController,
                sharedScanViewModel = sharedScanViewModel
            )
            addManagementRoutes(
                app = app,
                navController = navController,
                onThemeChanged = onThemeChanged
            )
            addPlanningRoutes(
                app = app,
                navController = navController
            )
        }
    }
}

@Composable
fun PlaceholderScreen(title: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
