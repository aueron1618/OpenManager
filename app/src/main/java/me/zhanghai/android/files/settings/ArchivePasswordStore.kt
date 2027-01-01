package me.zhanghai.android.files.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Ordered archive passwords, encrypted with a device-local, non-exportable key. */
object ArchivePasswordStore {
    private const val KEY_ALIAS = "openmanager_archive_passwords"
    private const val IV_LENGTH = 12

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        "archive_passwords", Context.MODE_PRIVATE
    )

    @Synchronized
    fun list(context: Context): List<String> {
        val encoded = prefs(context).getString("passwords", null) ?: return emptyList()
        // A restored preference file without its device key must not block extraction.
        return runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            require(bytes.size > IV_LENGTH)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            val plain = cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH)
            parse(String(plain, Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun save(context: Context, text: String) {
        val passwords = parse(text)
        val editor = prefs(context).edit()
        if (passwords.isEmpty()) {
            editor.remove("passwords")
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val sealed = cipher.doFinal(passwords.joinToString("\n").toByteArray(Charsets.UTF_8))
            editor.putString("passwords", Base64.encodeToString(cipher.iv + sealed, Base64.NO_WRAP))
        }
        check(editor.commit()) { "Cannot save archive passwords" }
    }

    internal fun parse(text: String): List<String> =
        text.lineSequence().filter { it.isNotEmpty() }.distinct().toList()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }
}
