package io.github.mathumaker.yaps

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.mathumaker.yaps.core.designsystem.theme.YapsTheme
import io.github.mathumaker.yaps.core.model.AppSettings
import io.github.mathumaker.yaps.core.model.EditTab
import io.github.mathumaker.yaps.core.model.ThemePreference
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import io.github.mathumaker.yaps.ui.editor.UnifiedEditorScreen
import io.github.mathumaker.yaps.ui.home.ProjectsHomeScreen
import io.github.mathumaker.yaps.ui.navigation.YapsRoutes
import io.github.mathumaker.yaps.ui.onboarding.OnboardingScreen
import io.github.mathumaker.yaps.ui.project.ClearStorageScreen
import io.github.mathumaker.yaps.ui.project.ProjectDetailScreen
import io.github.mathumaker.yaps.ui.scanner.ScannerScreen
import io.github.mathumaker.yaps.ui.settings.SettingsScreen
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var projectRepository: ProjectRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val appSettings by settingsRepository.settings.collectAsStateWithLifecycle(
                initialValue = AppSettings(),
            )
            val systemDark = isSystemInDarkTheme()
            val themePreference = runCatching {
                ThemePreference.valueOf(appSettings.themePreference)
            }.getOrDefault(ThemePreference.SYSTEM)
            val darkTheme = when (themePreference) {
                ThemePreference.SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            val hostView = LocalView.current
            DisposableEffect(darkTheme, hostView) {
                val barStyle = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle,
                )
                WindowCompat.getInsetsController(window, hostView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
                onDispose {}
            }

            val startDestination by produceState<String?>(initialValue = null) {
                val initial = settingsRepository.getCurrentSettings()
                val masterReady = !initial.masterFolderUri.isNullOrBlank() &&
                    runCatching { projectRepository.isMasterFolderAccessible() }.getOrDefault(false)
                value = if (masterReady) YapsRoutes.HOME else YapsRoutes.ONBOARDING
            }

            val onToggleTheme: () -> Unit = {
                val nextTheme = if (darkTheme) ThemePreference.LIGHT else ThemePreference.DARK
                lifecycleScope.launch {
                    settingsRepository.setThemePreference(nextTheme)
                }
            }

            YapsTheme(darkTheme = darkTheme) {
                val resolvedStart = startDestination
                if (resolvedStart == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface),
                    )
                } else {
                    YapsNavGraph(
                        startDestination = resolvedStart,
                        onToggleTheme = onToggleTheme,
                    )
                }
            }
        }
    }
}

@Composable
private fun YapsNavGraph(
    startDestination: String,
    onToggleTheme: () -> Unit,
) {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = startDestination,
    ) {
        composable(route = YapsRoutes.ONBOARDING) {
            OnboardingScreen(
                onSetupComplete = {
                    navController.navigate(YapsRoutes.HOME) {
                        popUpTo(navController.graph.id) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onToggleTheme = onToggleTheme,
            )
        }

        composable(route = YapsRoutes.HOME) {
            ProjectsHomeScreen(
                onOpenProject = { projectId ->
                    navController.navigate(YapsRoutes.projectDetail(projectId))
                },
                onStartNewScan = { projectId ->
                    navController.navigate(YapsRoutes.scanner(projectId))
                },
                onOpenEditorAfterImport = { projectId ->
                    navController.navigate(
                        YapsRoutes.editor(projectId = projectId, tab = EditTab.CROP.name),
                    )
                },
                onOpenClearStorage = { projectId ->
                    navController.navigate(YapsRoutes.clearStorage(projectId))
                },
                onOpenSettings = {
                    navController.navigate(YapsRoutes.SETTINGS)
                },
                onOpenOnboarding = {
                    navController.navigate(YapsRoutes.ONBOARDING)
                },
                onToggleTheme = onToggleTheme,
            )
        }

        composable(route = YapsRoutes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onChangeMasterFolder = {
                    navController.navigate(YapsRoutes.ONBOARDING)
                },
            )
        }

        composable(
            route = YapsRoutes.PROJECT_DETAIL,
            arguments = listOf(
                navArgument("projectId") { type = NavType.StringType },
            ),
        ) { backStackEntry ->
            val projectId = backStackEntry.arguments?.getString("projectId").orEmpty()
            ProjectDetailScreen(
                projectId = projectId,
                onBack = { navController.popBackStack() },
                onEdit = { pid ->
                    navController.navigate(
                        YapsRoutes.editor(projectId = pid, tab = EditTab.CROP.name),
                    )
                },
                onAddScan = { pid ->
                    navController.navigate(YapsRoutes.scanner(pid))
                },
                onClearStorage = { pid ->
                    navController.navigate(YapsRoutes.clearStorage(pid))
                },
            )
        }

        composable(
            route = YapsRoutes.CLEAR_STORAGE,
            arguments = listOf(
                navArgument("projectId") { type = NavType.StringType },
            ),
        ) { backStackEntry ->
            val projectId = backStackEntry.arguments?.getString("projectId").orEmpty()
            ClearStorageScreen(
                projectId = projectId,
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = YapsRoutes.SCANNER,
            arguments = listOf(
                navArgument("projectId") { type = NavType.StringType },
                navArgument("replacePageId") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("insertAt") {
                    type = NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { backStackEntry ->
            val projectId = backStackEntry.arguments?.getString("projectId").orEmpty()
            val replacePageId = backStackEntry.arguments?.getString("replacePageId").orEmpty()
            val insertAt = backStackEntry.arguments?.getInt("insertAt") ?: -1
            ScannerScreen(
                projectId = projectId,
                replacePageId = replacePageId,
                insertAtIndex = insertAt,
                onClose = { navController.popBackStack() },
                onDoneToEditor = { pid, focusPageId ->
                    navController.navigate(
                        YapsRoutes.editor(projectId = pid, tab = EditTab.CROP.name, pageId = focusPageId),
                    ) {
                        popUpTo(backStackEntry.destination.id) { inclusive = true }
                    }
                },
                onRescanComplete = { navController.popBackStack() },
            )
        }

        composable(
            route = YapsRoutes.EDITOR,
            arguments = listOf(
                navArgument("projectId") { type = NavType.StringType },
                navArgument("tab") {
                    type = NavType.StringType
                    defaultValue = EditTab.CROP.name
                },
                navArgument("pageId") {
                    type = NavType.StringType
                    defaultValue = ""
                },
            ),
        ) { backStackEntry ->
            val projectId = backStackEntry.arguments?.getString("projectId").orEmpty()
            val tab = backStackEntry.arguments?.getString("tab") ?: EditTab.CROP.name
            val pageId = backStackEntry.arguments?.getString("pageId").orEmpty()
            UnifiedEditorScreen(
                projectId = projectId,
                initialTab = tab,
                initialPageId = pageId,
                onBackToHome = {
                    if (!navController.popBackStack(YapsRoutes.HOME, inclusive = false)) {
                        navController.navigate(YapsRoutes.HOME) {
                            popUpTo(navController.graph.id) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                },
                onBackToScanner = { pid ->
                    navController.navigate(YapsRoutes.scanner(pid)) {
                        popUpTo(backStackEntry.destination.id) { inclusive = true }
                    }
                },
                onInsertAtScanner = { pid, insertAt ->
                    navController.navigate(YapsRoutes.scanner(pid, insertAt = insertAt)) {
                        popUpTo(backStackEntry.destination.id) { inclusive = true }
                    }
                },
                onRescanPage = { pid, targetPageId ->
                    navController.navigate(YapsRoutes.scanner(pid, replacePageId = targetPageId))
                },
                onDiscardExit = { navController.popBackStack() },
            )
        }
    }
}
