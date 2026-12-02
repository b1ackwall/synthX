package com.v1per.synthx.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.v1per.synthx.R
import com.v1per.synthx.navigation.Screen
import com.v1per.synthx.ui.components.DetailTopBar
import com.v1per.synthx.ui.screens.sxmic.SxmicScreen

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
