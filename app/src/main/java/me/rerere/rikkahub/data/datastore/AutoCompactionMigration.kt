package me.rerere.rikkahub.data.datastore

/**
 * Long chats shrink automatically by default; an install from before that default gets it
 * switched on once. After the marker is set the owner's choice is never touched again.
 */
internal fun Settings.withAutoCompactionOnce(): Settings =
    if (autoCompactionDefaultApplied) this else copy(enableAutoCompaction = true, autoCompactionDefaultApplied = true)
