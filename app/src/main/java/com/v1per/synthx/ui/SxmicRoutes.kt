package com.v1per.synthx.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.v1per.synthx.R
import com.v1per.synthx.navigation.Screen
import com.v1per.synthx.ui.components.DetailTopBar
import com.v1per.synthx.ui.screens.sxmic.SxmicScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first

/** Opens the sXmic page once [requested] is set (a tapped notification) and the nav graph is there, and resets it. */
@Composable
internal fun OpenSxmicPageEffect(
    navController: NavHostController,
    requested: MutableStateFlow<Boolean>,
    onOpen: () -> Unit,
) {
    val open by rememberUpdatedState(onOpen)
    LaunchedEffect(navController, requested) {
        val shown = navController.currentBackStackEntryFlow.first()
        // The wizard is not left; there is no transfer yet.
        if (shown.destination.route == Screen.Onboarding.route) return@LaunchedEffect
        requested.filter { it }.collect {
            requested.value = false
            open()
            navController.navigate(Screen.Sxmic.route) { launchSingleTop = true }
        }
    }
}

/** The sXmic page, reached from Settings (its row is shown in debug builds only). */
fun NavGraphBuilder.sxmicRoutes(navController: NavHostController, chromeBottomPadding: Dp) {
    composable(Screen.Sxmic.route) {
        RouteContent(chromeBottomPadding) {
            SxmicScreen(
                topBar = {
                    DetailTopBar(
                        title = stringResource(R.string.screen_sxmic),
                        onBack = { navController.popBackStack() },
                    )
                },
            )
        }
    }
}
