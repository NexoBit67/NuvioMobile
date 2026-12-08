package com.nuvio.app.features.aisubtitles

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android device-local storage for AI subtitle settings, encrypted API keys (Android Keystore
 * AES-256-GCM), disk cache, and temporary SRT output files.
 */
internal object AiSubtitlePreferencesAndroid {
    private const val TAG = "AiSubPrefsAndroid"
    private const val PREFS_NAME = "nuvio_mobile_ai_subtitles"
    private const val CACHE_DIR = "ai_subtitle_cache"
    private const val TEMP_SUB_DIR = "ai_subtitles_live"
    private const val MAX_CACHE_FILES = 30
    private const val MAX_CACHE_BYTES = 8L * 1024 * 1024

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cacheDir = File(appContext.filesDir, CACHE_DIR)
        val liveDir = File(appContext.cacheDir, TEMP_SUB_DIR)

        AiSubtitlePreferencesRepository.installStorage(
            object : AiSubtitlePlatformStorage {
                override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
                override fun putBoolean(key: String, value: Boolean) {
                    prefs.edit().putBoolean(key, value).apply()
                }
                override fun getString(key: String): String? = prefs.getString(key, null)
                override fun putString(key: String, value: String?) {
                    val edit = prefs.edit()
                    if (value == null) edit.remove(key) else edit.putString(key, value)
                    edit.apply()
                }
                override fun getSecret(key: String): String? {
                    val enc = prefs.getString(key, null) ?: return null
                    return AndroidKeystoreCrypto.decrypt(enc)
                }
                override fun putSecret(key: String, value: String?) {
                    val edit = prefs.edit()
                    if (value.isNullOrBlank()) {
                        edit.remove(key)
                    } else {
                        val enc = AndroidKeystoreCrypto.encrypt(value)
                        if (enc == null) {
                            Log.w(TAG, "Failed to encrypt API key")
                            return
                        }
                        edit.putString(key, enc)
                    }
                    edit.apply()
                }
                override fun hasSecret(key: String): Boolean = prefs.contains(key)

                override fun readCacheFile(name: String): String? {
                    val file = File(cacheDir, name)
                    if (!file.exists()) return null
                    return runCatching {
                        file.setLastModified(System.currentTimeMillis())
                        file.readText(Charsets.UTF_8)
                    }.getOrNull()
                }

                override fun writeCacheFile(name: String, content: String) {
                    runCatching {
                        cacheDir.mkdirs()
                        val file = File(cacheDir, name)
                        val tmp = File(cacheDir, "$name.tmp")
                        tmp.writeText(content, Charsets.UTF_8)
                        if (!tmp.renameTo(file)) {
                            file.delete()
                            tmp.renameTo(file)
                        }
                        trimCache(cacheDir)
                    }
                }

                override fun clearCacheFiles(): Int {
                    val files = cacheDir.listFiles().orEmpty()
                    files.forEach { it.delete() }
                    return files.size
                }

                override fun writeTempSubtitleFile(name: String, srtContent: String): String? =
                    runCatching {
                        liveDir.mkdirs()
                        val file = File(liveDir, name)
                        file.writeText(srtContent, Charsets.UTF_8)
                        "file://${file.absolutePath}"
                    }.getOrNull()
            }
        )
    }

    private fun trimCache(dir: File) {
        val files = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .sortedByDescending { it.lastModified() }
        var total = 0L
        files.forEachIndexed { index, file ->
            total += file.length()
            if (index >= MAX_CACHE_FILES || total > MAX_CACHE_BYTES) file.delete()
        }
    }
}

private object AndroidKeystoreCrypto {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "nuvio_mobile_ai_subtitle_master_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }.getOrNull()

    fun decrypt(encoded: String): String? = runCatching {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = bytes.copyOfRange(0, IV_SIZE)
        val payload = bytes.copyOfRange(IV_SIZE, bytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(payload), Charsets.UTF_8)
    }.getOrNull()
}
