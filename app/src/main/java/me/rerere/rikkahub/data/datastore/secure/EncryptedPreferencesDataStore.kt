package me.rerere.rikkahub.data.datastore.secure

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.okio.OkioSerializer
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.first
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

private const val TAG = "EncryptedPrefs"

/**
 * 2026-10-03 security pass. Wraps an [OkioSerializer] (the preferences DataStore's own
 * [PreferencesSerializer] in practice) with [PrefsFileCipher]:
 *
 *  - reads: wrapped bytes are decrypted; legacy plaintext (no MAGIC) is passed through so
 *    an upgraded app reads its pre-upgrade data; an undecryptable file fires
 *    [onUndecryptable] (rename-aside + log, wired by the store helper) and serves the
 *    delegate's default value so the app degrades to fresh settings instead of crashing;
 *  - writes: the delegate serializes, the result is wrapped before it reaches the disk.
 */
class EncryptingOkioSerializer<T>(
    private val delegate: OkioSerializer<T>,
    private val keyProvider: SecretKeyProvider,
    private val onUndecryptable: (() -> Unit)? = null,
) : OkioSerializer<T> {

    override val defaultValue: T get() = delegate.defaultValue

    override suspend fun readFrom(source: BufferedSource): T {
        val raw = source.readByteArray()
        if (raw.isEmpty()) return delegate.defaultValue
        val plain = try {
            PrefsFileCipher.unwrap(raw, keyProvider)
        } catch (e: UndecryptableStoreException) {
            runCatching { onUndecryptable?.invoke() }
            runCatching { Log.w(TAG, "preferences store undecryptable; moved aside, serving defaults", e) }
            return delegate.defaultValue
        }
        return delegate.readFrom(Buffer().apply { write(plain) })
    }

    override suspend fun writeTo(t: T, sink: BufferedSink) {
        val buffer = Buffer()
        delegate.writeTo(t, buffer)
        sink.write(PrefsFileCipher.wrap(buffer.readByteArray(), keyProvider))
    }
}

/**
 * Builds an encrypted preferences DataStore over [file]. Test seam: JVM unit tests call
 * this directly with a fake [SecretKeyProvider] (no Context, no AndroidKeyStore).
 */
internal fun encryptedPreferencesDataStoreAt(
    file: File,
    keyProvider: SecretKeyProvider,
    migrations: List<DataMigration<Preferences>> = emptyList(),
): DataStore<Preferences> {
    restoreSetAsideStore(file, keyProvider)
    return DataStoreFactory.create(
        storage = OkioStorage(
            fileSystem = FileSystem.SYSTEM,
            serializer = EncryptingOkioSerializer(PreferencesSerializer, keyProvider) {
                moveStoreAside(file)
            },
            producePath = { file.toOkioPath() },
        ),
        migrations = migrations,
    )
}

/**
 * A store moved aside earlier comes back when nothing has replaced it (no live file) and the
 * key that is there now opens it - newest first. Settings changed since then are never touched.
 */
private fun restoreSetAsideStore(file: File, keyProvider: SecretKeyProvider) {
    if (file.exists()) return
    val setAside = file.parentFile?.listFiles { candidate -> candidate.name.startsWith("${file.name}.undecryptable-") }
        ?.sortedByDescending { it.name.substringAfterLast('-').toLongOrNull() ?: 0L }
        .orEmpty()
    for (candidate in setAside) {
        val readable = runCatching { PrefsFileCipher.unwrap(candidate.readBytes(), keyProvider) }.isSuccess
        if (readable && candidate.renameTo(file)) {
            runCatching { Log.i(TAG, "restored preferences store set aside as ${candidate.name}") }
            return
        }
    }
}

private fun moveStoreAside(file: File) {
    val stamp = System.currentTimeMillis()
    runCatching {
        file.renameTo(File(file.parentFile, "${file.name}.undecryptable-$stamp"))
    }.onFailure {
        runCatching { Log.w(TAG, "could not move undecryptable store aside", it) }
    }
}

/**
 * `by`-delegate equivalent of `preferencesDataStore(name, produceMigrations)`, with the
 * file wrapped by [PrefsFileCipher] under the device-bound keystore key. One instance per
 * process, mirroring [androidx.datastore.preferences.preferencesDataStore] semantics.
 */
class EncryptedPreferencesDataStoreDelegate(
    private val name: String,
    private val produceMigrations: (Context) -> List<DataMigration<Preferences>>,
) : ReadOnlyProperty<Context, DataStore<Preferences>> {

    @Volatile
    private var instance: DataStore<Preferences>? = null

    override fun getValue(thisRef: Context, property: KProperty<*>): DataStore<Preferences> =
        instance ?: synchronized(this) {
            instance ?: encryptedPreferencesDataStoreAt(
                file = thisRef.preferencesDataStoreFile(name),
                keyProvider = AndroidKeystoreSecretKeyProvider,
                migrations = produceMigrations(thisRef),
            ).also { instance = it }
        }
}

internal fun encryptedPreferencesDataStore(
    name: String,
    produceMigrations: (Context) -> List<DataMigration<Preferences>> = { emptyList() },
): EncryptedPreferencesDataStoreDelegate = EncryptedPreferencesDataStoreDelegate(name, produceMigrations)

/**
 * One-time rewrite of legacy plaintext stores into wrapped form. Idempotent: the
 * [_ENC_V1_DONE] flag rides inside the store itself (encrypted along with everything else)
 * and only a missing flag triggers the touch-write that forces a full re-serialization
 * through [EncryptingOkioSerializer].
 */
object PreferencesEncryptionMigrator {
    internal val ENC_V1_DONE = booleanPreferencesKey("enc_v1")

    suspend fun migrateStoreEncryption(store: DataStore<Preferences>) {
        val prefs = store.data.first()
        if (prefs[ENC_V1_DONE] == true) return
        store.edit { it[ENC_V1_DONE] = true }
    }
}
