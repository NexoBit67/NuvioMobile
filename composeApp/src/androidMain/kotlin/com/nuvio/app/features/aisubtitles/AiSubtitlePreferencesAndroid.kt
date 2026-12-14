package com.nuvio.app.features.aisubtitles

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val androidSecureRandom = SecureRandom()

internal actual fun platformSecureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "Random byte length must be non-negative" }
    return ByteArray(size).also(androidSecureRandom::nextBytes)
}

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
                override fun hasSecret(key: String): Boolean {
                    val enc = prefs.getString(key, null) ?: return false
                    return !AndroidKeystoreCrypto.decrypt(enc).isNullOrBlank()
                }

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
                        clearTempSubtitleFiles(keepFileName = name)
                        file.toURI().toString()
                    }.getOrNull()

                override fun clearTempSubtitleFiles(keepFileName: String?) {
                    runCatching {
                        liveDir.listFiles { f ->
                            f.name.startsWith("ai_") && f.name.endsWith(".srt") && f.name != keepFileName
                        }.orEmpty().forEach { it.delete() }
                    }
                }

                override fun secureRandomBytes(size: Int): ByteArray = platformSecureRandomBytes(size)

                override fun encryptVaultEnvelope(plaintext: String, passphrase: String): String {
                    val salt = secureRandomBytes(16)
                    val iv = secureRandomBytes(12)
                    val key = derivePbkdf2HmacSha256(
                        passphrase = passphrase,
                        salt = salt,
                        iterations = AiSubtitleEncryptedVault.DEFAULT_ITERATIONS,
                    )
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                    val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                    return buildJsonObject {
                        put("v", AiSubtitleEncryptedVault.VAULT_VERSION)
                        put("alg", AiSubtitleEncryptedVault.VAULT_ALG)
                        put("iter", AiSubtitleEncryptedVault.DEFAULT_ITERATIONS)
                        put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                        put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                        put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                    }.toString()
                }

                override fun decryptVaultEnvelope(envelopeJson: String, passphrase: String): String {
                    val env = Json { ignoreUnknownKeys = true; isLenient = true }
                        .parseToJsonElement(envelopeJson).jsonObject
                    val version = env["v"]?.jsonPrimitive?.intOrNull ?: error("Unsupported vault format")
                    require(version == AiSubtitleEncryptedVault.VAULT_VERSION) { "Unsupported vault version: $version" }
                    val alg = env["alg"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (!alg.isNullOrEmpty()) {
                        require(alg == AiSubtitleEncryptedVault.VAULT_ALG) { "Unsupported vault algorithm: $alg" }
                    }
                    val iter = (env["iter"]?.jsonPrimitive?.intOrNull ?: AiSubtitleEncryptedVault.DEFAULT_ITERATIONS)
                        .coerceIn(10_000, 600_000)
                    val salt = decodeAndroidBase64Field(env, "salt")
                    val iv = decodeAndroidBase64Field(env, "iv")
                    val ct = decodeAndroidBase64Field(env, "ct")
                    require(salt.isNotEmpty()) { "Invalid salt" }
                    require(iv.size == 12) { "Invalid IV length: ${iv.size}" }
                    require(ct.size >= 16) { "Invalid ciphertext" }
                    val key = derivePbkdf2HmacSha256(passphrase = passphrase, salt = salt, iterations = iter)
                    return try {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                        String(cipher.doFinal(ct), Charsets.UTF_8)
                    } catch (_: Exception) {
                        error("Wrong vault PIN or corrupted vault")
                    }
                }
            }
        )
    }

    private fun decodeAndroidBase64Field(env: JsonObject, field: String): ByteArray {
        val raw = env[field]?.jsonPrimitive?.contentOrNull
            ?.replace(Regex("\\s+"), "")
            ?.takeIf { it.isNotEmpty() }
            ?: error("Missing $field")
        return try {
            Base64.decode(raw, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 encoding for $field", e)
        }
    }

    private fun derivePbkdf2HmacSha256(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } catch (_: NoSuchAlgorithmException) {
                // Fall back to Mac-based PBKDF2-HMAC-SHA256 on older Android providers.
            } finally {
                spec.clearPassword()
            }
        }
        return pbkdf2HmacSha256WithMac(passphrase.toByteArray(Charsets.UTF_8), salt, iterations, 32)
    }

    private fun pbkdf2HmacSha256WithMac(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val saltBlock = ByteArray(salt.size + 4)
        salt.copyInto(saltBlock)
        for (b in 1..blocks) {
            saltBlock[salt.size] = (b ushr 24).toByte()
            saltBlock[salt.size + 1] = (b ushr 16).toByte()
            saltBlock[salt.size + 2] = (b ushr 8).toByte()
            saltBlock[salt.size + 3] = b.toByte()
            var u = mac.doFinal(saltBlock)
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in 0 until hLen) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            t.copyInto(out, (b - 1) * hLen)
        }
        return out.copyOf(dkLen)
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

    @Synchronized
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
        if (bytes.size <= IV_SIZE) return@runCatching null
        val iv = bytes.copyOfRange(0, IV_SIZE)
        val payload = bytes.copyOfRange(IV_SIZE, bytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(payload), Charsets.UTF_8)
    }.getOrNull()
}
