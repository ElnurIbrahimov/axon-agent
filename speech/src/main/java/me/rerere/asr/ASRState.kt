package me.rerere.asr

enum class ASRStatus {
    Idle,
    Connecting,
    Listening,
    Stopping,
    Error
}

data class ASRState(
    val status: ASRStatus = ASRStatus.Idle,
    val isAvailable: Boolean = false,
    val transcript: String = "",
    val errorMessage: String? = null,
    /** Changes on every [failed] and [warned] and never goes back, a new start included, so identical consecutive
     *  errors re-toast (a message-only key made the second occurrence invisible). */
    val errorNonce: Long = 0L,
    val amplitudes: List<Float> = emptyList(),
    val voiceTurn: ASRVoiceTurn = ASRVoiceTurn(),
) {
    val isRecording: Boolean
        get() = status == ASRStatus.Connecting || status == ASRStatus.Listening || status == ASRStatus.Stopping
}

/**
 * This state after a failure. The nonce makes the same message show again next time (the composer is
 * keyed on it). The one way into [ASRStatus.Error]: whoever calls it has stopped the microphone and
 * closed the connection first.
 */
fun ASRState.failed(message: String): ASRState =
    copy(status = ASRStatus.Error, errorMessage = message, errorNonce = errorNonce + 1)

/**
 * This state after something went wrong that does not end the session (one phrase could not be
 * understood): the message shows like an error's, and the microphone and the connection go on.
 */
internal fun ASRState.warned(message: String): ASRState =
    copy(errorMessage = message, errorNonce = errorNonce + 1)

/** A session that starts: nothing heard yet. The nonce stays, so the next error is a new one. */
internal fun ASRState.starting(status: ASRStatus): ASRState =
    ASRState(status = status, isAvailable = true, errorNonce = errorNonce)
