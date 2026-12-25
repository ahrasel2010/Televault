package app.televault.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ApiCredentials(val apiId: Int, val apiHash: String) {
    companion object {
        /** Returns an error message, or null when the input looks usable. Pure logic, unit-tested. */
        fun validate(apiIdText: String, apiHashText: String): String? {
            val id = apiIdText.trim().toIntOrNull()
                ?: return "api_id must be a number (from my.telegram.org)."
            if (id <= 0) return "api_id must be a positive number."
            val hash = apiHashText.trim()
            if (!Regex("[0-9a-fA-F]{32}").matches(hash)) {
                return "api_hash must be 32 hex characters (from my.telegram.org)."
            }
            return null
        }

        fun parse(apiIdText: String, apiHashText: String): ApiCredentials =
            ApiCredentials(apiIdText.trim().toInt(), apiHashText.trim().lowercase())

        /** Extracts the api_id from pasted text, or keeps typed digits. */
        fun cleanApiIdInput(text: String): String {
            val trimmed = text.trim()
            if (trimmed.all { it.isDigit() }) return trimmed.take(12)
            return Regex("\\d{4,12}").find(trimmed)?.value ?: trimmed.filter { it.isDigit() }.take(12)
        }

        /** Extracts a 32-char api_hash from pasted text, or keeps typed hex. */
        fun cleanApiHashInput(text: String): String {
            Regex("[0-9a-fA-F]{32}").find(text)?.let { return it.value.lowercase() }
            return text.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }.take(32)
        }
    }
}

/** AES-256-GCM helpers. Key source is injected so this is unit-testable off-device. */
object SecretCrypto {
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun encrypt(key: SecretKey, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_BYTES)
        return iv + cipher.doFinal(plaintext)
    }

    fun decrypt(key: SecretKey, blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "ciphertext too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_BYTES)),
        )
        return cipher.doFinal(blob.copyOfRange(IV_BYTES, blob.size))
    }
}

/**
 * Stores api_id/api_hash and the TDLib database encryption key, encrypted with an
 * Android Keystore key (hardware-backed where available). Values never touch logs,
 * and the app sets allowBackup=false so they are not extracted via backup.
 */
class SecretStore(context: Context, val slotId: String = AccountStore.MAIN_SLOT) {
    // Slot 1 keeps the original preference file (Phase 0-2 data);
    // every added account gets its own, so credentials, registry ids
    // and the TDLib database key never mix between accounts.
    private val prefs: SharedPreferences =
        context.getSharedPreferences(
            if (slotId == AccountStore.MAIN_SLOT) PREFS else PREFS + "_" + slotId,
            Context.MODE_PRIVATE,
        )

    /**
     * This slot's own Keystore key. Every account slot gets a
     * separate alias, so clearing one account can never destroy
     * another account's credentials/database key. Builds before
     * per-slot aliases encrypted every slot with one shared alias
     * ([LEGACY_KEY_ALIAS]); [getSecret] migrates such values to the
     * slot key on first read. The legacy alias itself is never
     * deleted here: another slot may still hold unmigrated values.
     */
    private fun keystoreKey(): SecretKey = keystoreKey(keyAlias, create = true)!!

    private fun keystoreKey(alias: String, create: Boolean): SecretKey? {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private val keyAlias: String get() = keyAliasForSlot(slotId)

    private fun putSecret(name: String, value: ByteArray) {
        val blob = SecretCrypto.encrypt(keystoreKey(), value)
        prefs.edit().putString(name, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    private fun getSecret(name: String): ByteArray? {
        val encoded = prefs.getString(name, null) ?: return null
        val blob = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }
            .getOrNull() ?: return null
        runCatching { SecretCrypto.decrypt(keystoreKey(), blob) }
            .getOrNull()?.let { return it }
        // Pre-per-slot-alias value: decrypt with the old shared key
        // and re-encrypt under this slot's key, so the shared key is
        // needed only until every slot has been read once.
        val legacyKey = runCatching {
            keystoreKey(LEGACY_KEY_ALIAS, create = false)
        }.getOrNull() ?: return null
        val migrated = runCatching { SecretCrypto.decrypt(legacyKey, blob) }
            .getOrNull() ?: return null
        runCatching { putSecret(name, migrated) }
        return migrated
    }

    fun saveCredentials(credentials: ApiCredentials) {
        putSecret(KEY_API_ID, credentials.apiId.toString().toByteArray(Charsets.UTF_8))
        putSecret(KEY_API_HASH, credentials.apiHash.toByteArray(Charsets.UTF_8))
    }

    fun loadCredentials(): ApiCredentials? {
        val id = getSecret(KEY_API_ID)?.toString(Charsets.UTF_8)?.toIntOrNull() ?: return null
        val hash = getSecret(KEY_API_HASH)?.toString(Charsets.UTF_8) ?: return null
        if (ApiCredentials.validate(id.toString(), hash) != null) return null
        return ApiCredentials(id, hash)
    }

    /** Random 32-byte key encrypting the TDLib database at rest; created once. */
    fun databaseEncryptionKey(): ByteArray {
        getSecret(KEY_DB_KEY)?.let { if (it.size == 32) return it }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        putSecret(KEY_DB_KEY, key)
        return key
    }

    var testChatId: Long
        get() = prefs.getLong(KEY_TEST_CHAT, 0L)
        set(value) = prefs.edit().putLong(KEY_TEST_CHAT, value).apply()

    /** True when the user chose their own api_id/api_hash over the embedded one. */
    var useOwnApi: Boolean
        get() = prefs.getBoolean(KEY_USE_OWN_API, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_OWN_API, value).apply()

    var registryChatId: Long
        get() = prefs.getLong(KEY_REGISTRY_CHAT, 0L)
        set(value) = prefs.edit().putLong(KEY_REGISTRY_CHAT, value).apply()

    var registryMessageId: Long
        get() = prefs.getLong(KEY_REGISTRY_MESSAGE, 0L)
        set(value) = prefs.edit().putLong(KEY_REGISTRY_MESSAGE, value).apply()

    /** Message holding this account's Auto Backup config (TVCFG1). */
    var registryConfigMessageId: Long
        get() = prefs.getLong(KEY_REGISTRY_CONFIG_MESSAGE, 0L)
        set(value) =
            prefs.edit().putLong(KEY_REGISTRY_CONFIG_MESSAGE, value).apply()

    /**
     * Clears ids that belong to one Telegram account (registry/test
     * channel) when a different account logs in. Credentials and the
     * database key stay: Phase 3 will store these per account instead.
     */
    fun clearAccountScopedIds() {
        prefs.edit()
            .remove(KEY_TEST_CHAT)
            .remove(KEY_REGISTRY_CHAT)
            .remove(KEY_REGISTRY_MESSAGE)
            .remove(KEY_REGISTRY_CONFIG_MESSAGE)
            .apply()
    }

    /**
     * Wipes this slot's credentials and its own Keystore key. Other
     * slots' keys (and the legacy shared alias, which another slot
     * may still need for migration) are never touched. Caller must
     * also delete the TDLib database directory.
     */
    fun clearAll() {
        prefs.edit().clear().commit()
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(keyAlias)) keyStore.deleteEntry(keyAlias)
        }
    }

    companion object {
        private const val PREFS = "televault_secrets"

        /** Shared alias used by builds before per-slot keys. */
        private const val LEGACY_KEY_ALIAS = "televault_master_key"

        /** Keystore alias for one account slot (pure, unit-tested). */
        fun keyAliasForSlot(slotId: String): String {
            val clean = slotId.lowercase()
                .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                .take(40)
                .ifBlank { "main" }
            return "televault_master_key_$clean"
        }
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
        private const val KEY_DB_KEY = "tdlib_db_key"
        private const val KEY_TEST_CHAT = "test_chat_id"
        private const val KEY_USE_OWN_API = "use_own_api"
        private const val KEY_REGISTRY_CHAT = "registry_chat_id"
        private const val KEY_REGISTRY_MESSAGE = "registry_message_id"
        private const val KEY_REGISTRY_CONFIG_MESSAGE =
            "registry_config_message_id"
    }
}
