package me.rerere.rikkahub.ui.components.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import me.rerere.rikkahub.R
import java.util.Calendar

/** The greeting for an hour of the day: 5-11 morning, 12-17 afternoon, 18-22 evening, else night. */
@StringRes
internal fun namedGreetingRes(hour: Int): Int = when (hour) {
    in 5..11 -> R.string.chat_greeting_morning
    in 12..17 -> R.string.chat_greeting_afternoon
    in 18..22 -> R.string.chat_greeting_evening
    else -> R.string.chat_greeting_night
}

/** "Good evening, Sam", set in the serif, for the empty chat. */
@Composable
fun NamedGreeting(
    name: String,
    modifier: Modifier = Modifier,
    hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.headlineMedium,
    textAlign: TextAlign = TextAlign.Center,
) {
    Text(
        text = stringResource(namedGreetingRes(hour), name),
        style = style,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = textAlign,
        modifier = modifier,
    )
}
