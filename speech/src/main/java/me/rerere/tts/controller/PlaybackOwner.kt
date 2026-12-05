package me.rerere.tts.controller

/**
 * Which screen started the current speech. The controller is shared by every screen, and a screen
 * leaving (the assist panel closing) stopped speech another screen had started; now a screen only
 * stops its own. Speech the app starts without a screen (streaming replies) belongs to none.
 */
class PlaybackOwner {
    @Volatile
    private var owner: Any? = null

    fun claim(by: Any?) {
        owner = by
    }

    fun release() {
        owner = null
    }

    fun ownedBy(by: Any): Boolean = owner === by
}
