package me.rerere.rikkahub.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** chips and inline code 8 · rows and menu items 12 · code blocks and small cards 16 · cards 20 · sheets, composer, dialogs 28 */
val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** The user's bubble: round everywhere except the corner under the sender. */
val UserBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)

/** The assistant's bubble: the user's mirrored, its small corner on the reply's side. */
val AssistantBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 6.dp)

/** Sheets round only their top edge. */
val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
