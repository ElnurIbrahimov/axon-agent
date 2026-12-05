package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.material3.LocalContentColor
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/** The kit field's corner. */
private val FieldShape = RoundedCornerShape(12.dp)

/** The focus ring's width. */
private val FocusRing = 1.5.dp

/**
 * The kit text field: filled with the raised colour, no border at rest, a 1.5dp terracotta ring
 * while focused (red with an error), the label above the field rather than inside it.
 * Takes the same arguments as the stock OutlinedTextField, so a page switches by name only.
 */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    /** The label as text: drawn above the field and read out by TalkBack as the field's name. */
    labelText: String? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    suffix: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = FieldShape,
    colors: TextFieldColors? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    FieldFrame(modifier = modifier, label = label, labelText = labelText) { fieldModifier ->
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = fieldModifier.focusRing(focused, isError, shape).named(labelText),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            placeholder = placeholder,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            suffix = suffix,
            supportingText = supportingText,
            isError = isError,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            interactionSource = interaction,
            shape = shape,
            colors = colors ?: appTextFieldColors(),
        )
    }
}

/** The kit field over a [TextFieldState]. */
@Composable
fun AppTextField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    /** The label as text: drawn above the field and read out by TalkBack as the field's name. */
    labelText: String? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.Default,
    shape: Shape = FieldShape,
    colors: TextFieldColors? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    FieldFrame(modifier = modifier, label = label, labelText = labelText) { fieldModifier ->
        TextField(
            state = state,
            modifier = fieldModifier.focusRing(focused, isError, shape).named(labelText),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            placeholder = placeholder,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            supportingText = supportingText,
            isError = isError,
            keyboardOptions = keyboardOptions,
            lineLimits = lineLimits,
            interactionSource = interaction,
            shape = shape,
            colors = colors ?: appTextFieldColors(),
        )
    }
}

/** Raised fill, no indicator line; the ring is drawn by [focusRing]. */
@Composable
fun appTextFieldColors(): TextFieldColors {
    val raised = MaterialTheme.appSurfaces.raised
    return TextFieldDefaults.colors(
        focusedContainerColor = raised,
        unfocusedContainerColor = raised,
        disabledContainerColor = raised.copy(alpha = 0.5f),
        errorContainerColor = raised,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
        errorIndicatorColor = Color.Transparent,
    )
}

/**
 * The label sits above the field; the field takes the caller's width. A text label is the field's
 * own name for TalkBack: the label above is a separate node, so a field reached directly was read
 * as an unnamed edit box. The label above is then hidden from TalkBack, which would read it twice.
 */
@Composable
private fun FieldFrame(
    modifier: Modifier,
    label: @Composable (() -> Unit)?,
    labelText: String?,
    field: @Composable (Modifier) -> Unit,
) {
    val shown: (@Composable () -> Unit)? = label ?: labelText?.let { text -> { androidx.compose.material3.Text(text) } }
    if (shown == null) {
        field(modifier)
        return
    }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge) {
                val hidden = if (labelText != null) Modifier.clearAndSetSemantics {} else Modifier
                androidx.compose.foundation.layout.Box(Modifier.padding(start = 4.dp).then(hidden)) { shown() }
            }
        }
        field(Modifier.fillMaxWidth())
    }
}

/** The field's name for TalkBack. */
private fun Modifier.named(labelText: String?): Modifier =
    if (labelText == null) this else this.semantics { contentDescription = labelText }

@Composable
private fun Modifier.focusRing(focused: Boolean, isError: Boolean, shape: Shape, width: Dp = FocusRing): Modifier {
    val colors = MaterialTheme.colorScheme
    return when {
        isError -> this.border(width, colors.error, shape)
        focused -> this.border(width, colors.primary, shape)
        else -> this
    }
}
