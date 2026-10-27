package com.savindu.slate

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.savindu.slate.ui.board.BoardScreen
import com.savindu.slate.ui.home.HomeScreen
import com.savindu.slate.ui.theme.SlateTheme
import com.savindu.slate.viewmodel.SlateViewModel

object SlateRoutes {
    const val ROUTE_HOME = "home"
    const val ROUTE_BOARD = "board/{slateId}"
    fun boardRoute(slateId: String) = "board/$slateId"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val slateViewModel: SlateViewModel = viewModel()
            val homeState by slateViewModel.homeState.collectAsStateWithLifecycle()

            LaunchedEffect(homeState.darkMode) {
                if (homeState.darkMode) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    )
                }
            }

            SlateTheme(darkTheme = homeState.darkMode) {
                SlateAppNavHost(viewModel = slateViewModel)
            }
        }
    }
}

@Composable
fun SlateAppNavHost(viewModel: SlateViewModel) {
    val navController = rememberNavController()
    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    val boardState by viewModel.boardState.collectAsStateWithLifecycle()

    NavHost(
        navController = navController,
        startDestination = SlateRoutes.ROUTE_HOME,
        enterTransition = {
            fadeIn(tween(240)) + scaleIn(initialScale = 0.96f, animationSpec = tween(240))
        },
        exitTransition = {
            fadeOut(tween(200))
        },
        popEnterTransition = {
            fadeIn(tween(220)) + scaleIn(initialScale = 0.98f, animationSpec = tween(220))
        },
        popExitTransition = {
            fadeOut(tween(200)) + scaleOut(targetScale = 0.96f, animationSpec = tween(200))
        }
    ) {
        composable(route = SlateRoutes.ROUTE_HOME) {
            HomeScreen(
                uiState = homeState,
                repository = viewModel.repository,
                onCreateNew = {
                    viewModel.createAndOpenSlate { newId ->
                        navController.navigate(SlateRoutes.boardRoute(newId))
                    }
                },
                onOpenSlate = { id ->
                    navController.navigate(SlateRoutes.boardRoute(id))
                },
                onRenameSlate = { id, newTitle ->
                    viewModel.renameSlateFromHome(id, newTitle)
                },
                onDeleteSlate = { id ->
                    viewModel.deleteSlateFromHome(id)
                },
                onToggleDarkMode = viewModel::toggleDarkMode,
                onToggleHandDraw = viewModel::toggleHandDraw
            )
        }

        composable(
            route = SlateRoutes.ROUTE_BOARD,
            arguments = listOf(navArgument("slateId") { type = NavType.StringType })
        ) { backStackEntry ->
            val slateId = backStackEntry.arguments?.getString("slateId").orEmpty()
            BoardScreen(
                slateId = slateId,
                uiState = boardState,
                viewModel = viewModel,
                onNavigateBack = {
                    navController.popBackStack()
                },
                onNavigateToNewSlate = { newId ->
                    navController.navigate(SlateRoutes.boardRoute(newId)) {
                        popUpTo(SlateRoutes.ROUTE_HOME)
                    }
                }
            )
        }
    }
}
