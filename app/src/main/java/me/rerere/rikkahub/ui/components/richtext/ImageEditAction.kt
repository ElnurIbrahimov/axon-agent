package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * SOTA round - chat-level "edit this image with a prompt" action. Provided once per chat
 * screen (the handler opens the prompt dialog and sends the edit message), consumed by every
 * [ZoomableAsyncImage] beneath it via long-press: message images, tool-result images and the
 * fullscreen viewer all get the action without threading callbacks through every renderer.
 */
val LocalImageEditAction = staticCompositionLocalOf<((imageUrl: String) -> Unit)?> { null }
