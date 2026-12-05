package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5.3 pins: restore may only install the allowlisted preference stores. A crafted
 * archive must not be able to drop arbitrary files into `files/datastore/`, and the main
 * settings store (`settings.preferences_pb`) must never be restored directly — settings
 * travel as settings.json / secrets.json only.
 */
class PreferenceStoreRestoreAllowlistTest {

    @Test
    fun `archived stores are restorable by their zip names`() {
        for (store in BACKED_UP_STORE_FILES + CREDENTIAL_STORE_FILES) {
            assertTrue(store, isRestorablePreferenceStore(preferenceStoreZipName(store)))
        }
    }

    @Test
    fun `unknown store names are refused`() {
        assertFalse(isRestorablePreferenceStore("datastore/evil.preferences_pb"))
        assertFalse(isRestorablePreferenceStore("datastore/settings.preferences_pb"))
        assertFalse(isRestorablePreferenceStore("datastore/browser_prefs.not_prefs"))
        assertFalse(isRestorablePreferenceStore("upload/photo.jpg"))
    }

    @Test
    fun `traversal and backslash names are refused`() {
        assertFalse(isRestorablePreferenceStore("datastore/../shared_prefs/x.preferences_pb"))
        assertFalse(isRestorablePreferenceStore("datastore\\browser_prefs.preferences_pb"))
    }
}
