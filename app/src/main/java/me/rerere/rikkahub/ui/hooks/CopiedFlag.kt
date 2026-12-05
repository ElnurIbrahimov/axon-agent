package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay

/** A copy button's done moment: set it to true and it falls back to false after [holdMs]. */
@Composable
fun rememberCopiedFlag(holdMs: Long = 1_400L): MutableState<Boolean> {
    val flag = remember { mutableStateOf(false) }
    LaunchedEffect(flag.value) {
        if (flag.value) {
            delay(holdMs)
            flag.value = false
        }
    }
    return flag
}
