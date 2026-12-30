package com.shengmo.audioscribe.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.shengmo.audioscribe.ui.theme.SmColors

object Routes {
    const val HOME = "home"
    const val HISTORY = "history"
    const val MODELS = "models"
    const val SETTINGS = "settings"
    const val LOG = "log"
}

private data class TabItem(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    TabItem(Routes.HOME, "首页", Icons.Default.Home),
    TabItem(Routes.HISTORY, "历史", Icons.Default.List),
    TabItem(Routes.MODELS, "引擎与模型", Icons.Default.Build),
    TabItem(Routes.SETTINGS, "设置", Icons.Default.Settings),
)

/** 应用根：底部四个 Tab + 日志子页。 */
@Composable
fun AppRoot() {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: Routes.HOME
    val snackbar = remember { SnackbarHostState() }
    val showBottomBar = tabs.any { it.route == route }

    val navigateTab: (String) -> Unit = { target ->
        if (route != target) {
            nav.navigate(target) {
                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    Scaffold(
        containerColor = SmColors.Bg,
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                androidx.compose.material3.Snackbar(
                    snackbarData = data,
                    containerColor = SmColors.SurfaceHighest,
                    contentColor = SmColors.TextPrimary,
                    actionColor = SmColors.Primary,
                )
            }
        },
        bottomBar = {
            if (showBottomBar) {
                NavigationBar(containerColor = SmColors.Surface, tonalElevation = 0.dp) {
                    for (tab in tabs) {
                        val selected = route == tab.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateTab(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label, style = MaterialTheme.typography.labelSmall) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = SmColors.Primary,
                                selectedTextColor = SmColors.Primary,
                                indicatorColor = SmColors.Primary.copy(alpha = 0.14f),
                                unselectedIconColor = SmColors.TextFaint,
                                unselectedTextColor = SmColors.TextFaint,
                            ),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = nav,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.HOME) {
                HomeScreen(
                    snackbar = snackbar,
                    onOpenModels = { navigateTab(Routes.MODELS) },
                    onOpenLog = { nav.navigate(Routes.LOG) { launchSingleTop = true } },
                )
            }
            composable(Routes.HISTORY) {
                HistoryScreen(snackbar = snackbar)
            }
            composable(Routes.MODELS) {
                ModelsScreen(snackbar = snackbar)
            }
            composable(Routes.SETTINGS) {
                SettingsScreen(
                    snackbar = snackbar,
                    onOpenLog = { nav.navigate(Routes.LOG) { launchSingleTop = true } },
                )
            }
            composable(Routes.LOG) {
                LogScreen(snackbar = snackbar, onBack = { nav.popBackStack() })
            }
        }
    }
}
