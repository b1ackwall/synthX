package com.v1per.synthx.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** How many [SynthXAlertDialog]s are open, so that a dialog nobody asked for can wait until there is none. */
internal class OpenDialogs {
    private var count by mutableIntStateOf(0)

    val any: Boolean get() = count > 0

    fun opened() {
        count++
    }

    fun closed() {
        count--
    }
}

/** Null where nobody waits for dialogs. */
internal val LocalOpenDialogs = staticCompositionLocalOf<OpenDialogs?> { null }

@Composable
internal fun CountOpenDialog() {
    val dialogs = LocalOpenDialogs.current ?: return
    DisposableEffect(dialogs) {
        dialogs.opened()
        onDispose { dialogs.closed() }
    }
}
