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
    /** Changes on every setError so identical consecutive errors
     *  re-toast (a message-only key made the second occurrence invisible). */
    val errorNonce: Long = 0L,
    val amplitudes: List<Float> = emptyList(),
    val voiceTurn: ASRVoiceTurn = ASRVoiceTurn(),
) {
    val isRecording: Boolean
        get() = status == ASRStatus.Connecting || status == ASRStatus.Listening || status == ASRStatus.Stopping
}
