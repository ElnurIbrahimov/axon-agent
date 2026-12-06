package me.rerere.rikkahub.data.datastore

/**
 * The weekly copy kept on this phone is switched on once, on an install from before and on a
 * fresh one alike (the stored default reads off). After the marker is set his choice stands.
 */
internal fun Settings.withAutoSnapshotOnce(): Settings =
    if (autoSnapshotDefaultApplied) this else copy(autoSnapshotEnabled = true, autoSnapshotDefaultApplied = true)
