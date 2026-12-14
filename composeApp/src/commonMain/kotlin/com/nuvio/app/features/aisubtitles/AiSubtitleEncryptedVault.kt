@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package com.nuvio.app.features.aisubtitles

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/**
 * Cross-platform E2EE AI API Vault (PBKDF2-HMAC-SHA256 + AES-256-GCM).
 * Wire-compatible with LG webOS (NuvioTVSmart) and Android TV (NuvioTV).
 * Uses platform hardware crypto when available (Android JDK), with a pure-Kotlin
 * RFC-compliant fallback for iOS / commonTest.
 */
internal object AiSubtitleEncryptedVault {
    const val VAULT_VERSION = 1
    const val VAULT_ALG = "PBKDF2-HMAC-SHA256+AES-256-GCM"
    const val DEFAULT_ITERATIONS = 100_000
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun uploadVault(passphrase: String): Result<Int> = withContext(Dispatchers.Default) {
        try {
            require(passphrase.length >= 4) { "Vault PIN must be at least 4 characters" }
            val authState = AuthRepository.state.value
            require(authState is AuthState.Authenticated && !authState.isAnonymous) {
                "Sign in to your Nuvio account first"
            }
            val (plaintext, keyCount) = buildPlaintextPayload()
            val storage = AiSubtitlePreferencesRepository.platformStorage()
            val envelopeJsonStr = storage?.encryptVaultEnvelope(plaintext, passphrase)
                ?: encryptEnvelopePure(plaintext, passphrase).toString()
            val envelope = json.parseToJsonElement(envelopeJsonStr).jsonObject
            SupabaseProvider.client.postgrest.rpc(
                "upsert_ai_encrypted_vault",
                buildJsonObject { put("p_vault_json", envelope) }
            )
            Result.success(keyCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun restoreVault(passphrase: String): Result<Int> = withContext(Dispatchers.Default) {
        try {
            require(passphrase.isNotEmpty()) { "Vault PIN is required" }
            val authState = AuthRepository.state.value
            require(authState is AuthState.Authenticated && !authState.isAnonymous) {
                "Sign in to your Nuvio account first"
            }
            val raw = SupabaseProvider.client.postgrest.rpc("get_ai_encrypted_vault").data.trim()
            if (raw.isEmpty() || raw == "null") {
                error("No encrypted vault found on your account yet")
            }
            val storage = AiSubtitlePreferencesRepository.platformStorage()
            val plaintext = storage?.decryptVaultEnvelope(raw, passphrase)
                ?: decryptEnvelopePure(json.parseToJsonElement(raw).jsonObject, passphrase)
            Result.success(applyPlaintextPayload(plaintext))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun buildPlaintextPayload(): Pair<String, Int> {
        val current = AiSubtitlePreferencesRepository.current()
        var keyCount = 0
        val payload = buildJsonObject {
            put("v", VAULT_VERSION)
            put("provider", current.provider.id)
            put("apiKeys", buildJsonObject {
                for (p in AiProvider.entries) {
                    val k = AiSubtitlePreferencesRepository.getApiKey(p).orEmpty()
                    if (k.isNotBlank()) keyCount++
                    put(p.id, k)
                }
            })
            put("models", buildJsonObject {
                for (p in AiProvider.entries) {
                    put(p.id, AiSubtitlePreferencesRepository.getModelForProvider(p))
                }
            })
            put("favoriteModels", buildJsonObject {
                for (p in AiProvider.entries) {
                    put(p.id, JsonArray(AiSubtitlePreferencesRepository.getFavoritesForProvider(p).map(::JsonPrimitive)))
                }
            })
            put("customPrices", buildJsonObject {
                for ((k, pair) in current.customPrices) {
                    put(k, buildJsonObject {
                        put("in", pair.first)
                        put("out", pair.second)
                    })
                }
            })
            put("customBaseUrl", current.customBaseUrl)
            put("targetLanguage", current.targetLanguage)
            put("mode", current.mode.id)
            put("cloudUploadEnabled", current.cloudUploadEnabled)
            val jevKey = AiSubtitlePreferencesRepository.getJevApiKey().orEmpty()
            if (jevKey.isNotBlank()) keyCount++
            put("typesafeJevApiKey", jevKey)
            put("jevRecommendationsEnabled", current.jevRecommendationsEnabled)
        }
        return payload.toString() to keyCount
    }

    private fun applyPlaintextPayload(plaintext: String): Int {
        val root = json.parseToJsonElement(plaintext).jsonObject
        val apiKeys = mutableMapOf<AiProvider, String>()
        (root["apiKeys"] as? JsonObject)?.forEach { (k, v) ->
            val keyVal = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (keyVal.isNotEmpty()) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) apiKeys[provider] = keyVal
            }
        }
        val models = mutableMapOf<AiProvider, String>()
        (root["models"] as? JsonObject)?.forEach { (k, v) ->
            val modelVal = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (modelVal.isNotEmpty()) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) models[provider] = modelVal
            }
        }
        val favorites = mutableMapOf<AiProvider, List<String>>()
        (root["favoriteModels"] as? JsonObject)?.forEach { (k, v) ->
            val arr = (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            if (arr != null) {
                val provider = AiProvider.entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
                if (provider != null) favorites[provider] = arr
            }
        }
        val customPrices = mutableMapOf<String, Pair<Double, Double>>()
        (root["customPrices"] as? JsonObject)?.forEach { (k, v) ->
            val obj = v as? JsonObject ?: return@forEach
            val inP = obj["in"]?.jsonPrimitive?.doubleOrNull
            val outP = obj["out"]?.jsonPrimitive?.doubleOrNull
            if (inP != null && outP != null && inP >= 0.0 && outP >= 0.0) {
                customPrices[k.trim().lowercase()] = inP to outP
            }
        }
        AiSubtitlePreferencesRepository.applyVaultSnapshot(
            provider = root["provider"]?.jsonPrimitive?.contentOrNull?.let(AiProvider::fromId),
            apiKeys = apiKeys,
            models = models,
            favorites = favorites,
            customPrices = customPrices,
            customBaseUrl = root["customBaseUrl"]?.jsonPrimitive?.contentOrNull,
            targetLanguage = root["targetLanguage"]?.jsonPrimitive?.contentOrNull,
            mode = root["mode"]?.jsonPrimitive?.contentOrNull?.let(AiTranslationMode::fromId),
            cloudUploadEnabled = root["cloudUploadEnabled"]?.jsonPrimitive?.booleanOrNull,
            typesafeJevApiKey = root["typesafeJevApiKey"]?.jsonPrimitive?.contentOrNull?.trim(),
            jevRecommendationsEnabled = root["jevRecommendationsEnabled"]?.jsonPrimitive?.booleanOrNull,
        )
        val hasJev = !root["typesafeJevApiKey"]?.jsonPrimitive?.contentOrNull?.trim().isNullOrEmpty()
        return apiKeys.size + if (hasJev) 1 else 0
    }

    // =========================================================================
    // Pure-Kotlin PBKDF2-HMAC-SHA256 + AES-256-GCM (used on iOS / tests)
    // =========================================================================
    internal fun encryptEnvelopePure(plaintext: String, passphrase: String): JsonObject {
        val storage = AiSubtitlePreferencesRepository.platformStorage()
        val salt = storage?.secureRandomBytes(16) ?: platformSecureRandomBytes(16)
        val iv = storage?.secureRandomBytes(12) ?: platformSecureRandomBytes(12)
        val key = pbkdf2HmacSha256(passphrase.encodeToByteArray(), salt, DEFAULT_ITERATIONS, 32)
        val ct = aes256GcmEncrypt(key, iv, plaintext.encodeToByteArray())
        return buildJsonObject {
            put("v", VAULT_VERSION)
            put("alg", VAULT_ALG)
            put("iter", DEFAULT_ITERATIONS)
            put("salt", Base64.encode(salt))
            put("iv", Base64.encode(iv))
            put("ct", Base64.encode(ct))
        }
    }

    private fun decodeBase64Field(envelope: JsonObject, field: String): ByteArray {
        val raw = envelope[field]?.jsonPrimitive?.contentOrNull
            ?.replace(Regex("\\s+"), "")
            ?.takeIf { it.isNotEmpty() }
            ?: error("Missing $field")
        return try {
            Base64.decode(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 encoding for $field", e)
        }
    }

    internal fun decryptEnvelopePure(envelope: JsonObject, passphrase: String): String {
        val version = envelope["v"]?.jsonPrimitive?.intOrNull ?: error("Unsupported vault format")
        require(version == VAULT_VERSION) { "Unsupported vault version: $version" }
        val alg = envelope["alg"]?.jsonPrimitive?.contentOrNull?.trim()
        if (!alg.isNullOrEmpty()) {
            require(alg == VAULT_ALG) { "Unsupported vault algorithm: $alg" }
        }
        val iter = (envelope["iter"]?.jsonPrimitive?.intOrNull ?: DEFAULT_ITERATIONS).coerceIn(10_000, 600_000)
        val salt = decodeBase64Field(envelope, "salt")
        val iv = decodeBase64Field(envelope, "iv")
        val ct = decodeBase64Field(envelope, "ct")
        require(salt.isNotEmpty()) { "Invalid salt" }
        require(iv.size == 12) { "Invalid IV length: ${iv.size}" }
        require(ct.size >= 16) { "Invalid ciphertext" }
        val key = pbkdf2HmacSha256(passphrase.encodeToByteArray(), salt, iter, 32)
        val plain = aes256GcmDecrypt(key, iv, ct)
        return plain.decodeToString()
    }

    private val sha256K = intArrayOf(
        0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
        -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
        -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
        -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e
    )

    private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

    private fun sha256(data: ByteArray): ByteArray {
        val len = data.size
        val bitLen = len.toLong() * 8L
        val paddedLen = ((len + 9 + 63) ushr 6) shl 6
        val buf = ByteArray(paddedLen)
        data.copyInto(buf)
        buf[len] = 0x80.toByte()
        for (i in 0 until 8) buf[paddedLen - 8 + i] = ((bitLen ushr (56 - i * 8)) and 0xffL).toByte()

        var h0 = 0x6a09e667; var h1 = -0x4498517b; var h2 = 0x3c6ef372; var h3 = -0x5ab00ac6
        var h4 = 0x510e527f; var h5 = -0x64fa9774; var h6 = 0x1f83d9ab; var h7 = 0x5be0cd19
        val w = IntArray(64)

        var off = 0
        while (off < paddedLen) {
            for (i in 0 until 16) {
                val p = off + i * 4
                w[i] = ((buf[p].toInt() and 0xff) shl 24) or
                    ((buf[p + 1].toInt() and 0xff) shl 16) or
                    ((buf[p + 2].toInt() and 0xff) shl 8) or
                    (buf[p + 3].toInt() and 0xff)
            }
            for (i in 16 until 64) {
                val w15 = w[i - 15]; val w2 = w[i - 2]
                val s0 = rotr(w15, 7) xor rotr(w15, 18) xor (w15 ushr 3)
                val s1 = rotr(w2, 17) xor rotr(w2, 19) xor (w2 ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h0; var b = h1; var c = h2; var d = h3
            var e = h4; var f = h5; var g = h6; var h = h7
            for (i in 0 until 64) {
                val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = h + s1 + ch + sha256K[i] + w[i]
                val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                h = g; g = f; f = e; e = d + t1
                d = c; c = b; b = a; a = t1 + t2
            }
            h0 += a; h1 += b; h2 += c; h3 += d; h4 += e; h5 += f; h6 += g; h7 += h
            off += 64
        }
        val out = ByteArray(32)
        val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
        for (i in 0 until 8) {
            val v = hs[i]
            out[i * 4] = (v ushr 24).toByte()
            out[i * 4 + 1] = (v ushr 16).toByte()
            out[i * 4 + 2] = (v ushr 8).toByte()
            out[i * 4 + 3] = v.toByte()
        }
        return out
    }

    private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val k = if (key.size > 64) sha256(key) else key
        val ipad = ByteArray(64 + msg.size)
        val opad = ByteArray(64 + 32)
        for (i in 0 until 64) {
            val kb = if (i < k.size) k[i].toInt() and 0xff else 0
            ipad[i] = (kb xor 0x36).toByte()
            opad[i] = (kb xor 0x5c).toByte()
        }
        msg.copyInto(ipad, 64)
        sha256(ipad).copyInto(opad, 64)
        return sha256(opad)
    }

    private fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val blocks = (dkLen + 31) / 32
        val out = ByteArray(blocks * 32)
        val saltBlock = ByteArray(salt.size + 4)
        salt.copyInto(saltBlock)
        for (b in 1..blocks) {
            saltBlock[salt.size] = (b ushr 24).toByte()
            saltBlock[salt.size + 1] = (b ushr 16).toByte()
            saltBlock[salt.size + 2] = (b ushr 8).toByte()
            saltBlock[salt.size + 3] = b.toByte()
            var u = hmacSha256(password, saltBlock)
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = hmacSha256(password, u)
                for (j in 0 until 32) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            t.copyInto(out, (b - 1) * 32)
        }
        return out.copyOf(dkLen)
    }

    private val aesSbox = intArrayOf(
        0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
        0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
        0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
        0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
        0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
        0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
        0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
        0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
        0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
        0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
        0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
        0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
        0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
        0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
        0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
        0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
    )
    private val aesRcon = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80)

    private fun aes256ExpandKey(key: ByteArray): IntArray {
        val rk = IntArray(240)
        for (i in 0 until 32) rk[i] = key[i].toInt() and 0xff
        var gen = 32
        var rconIdx = 0
        val temp = IntArray(4)
        while (gen < 240) {
            for (i in 0 until 4) temp[i] = rk[gen - 4 + i]
            if (gen % 32 == 0) {
                val t = temp[0]
                temp[0] = aesSbox[temp[1]] xor aesRcon[rconIdx++]
                temp[1] = aesSbox[temp[2]]
                temp[2] = aesSbox[temp[3]]
                temp[3] = aesSbox[t]
            } else if (gen % 32 == 16) {
                for (i in 0 until 4) temp[i] = aesSbox[temp[i]]
            }
            for (i in 0 until 4) {
                rk[gen] = rk[gen - 32] xor temp[i]
                gen++
            }
        }
        return rk
    }

    private fun xtime(a: Int): Int = ((a shl 1) xor if ((a and 0x80) != 0) 0x1b else 0) and 0xff

    private fun aes256EncryptBlock(rk: IntArray, input: ByteArray): ByteArray {
        val s = IntArray(16) { (input[it].toInt() and 0xff) xor rk[it] }
        val t = IntArray(16)
        for (round in 1..14) {
            t[0] = aesSbox[s[0]]; t[4] = aesSbox[s[4]]; t[8] = aesSbox[s[8]]; t[12] = aesSbox[s[12]]
            t[1] = aesSbox[s[5]]; t[5] = aesSbox[s[9]]; t[9] = aesSbox[s[13]]; t[13] = aesSbox[s[1]]
            t[2] = aesSbox[s[10]]; t[6] = aesSbox[s[14]]; t[10] = aesSbox[s[2]]; t[14] = aesSbox[s[6]]
            t[3] = aesSbox[s[15]]; t[7] = aesSbox[s[3]]; t[11] = aesSbox[s[7]]; t[15] = aesSbox[s[11]]
            val off = round * 16
            if (round < 14) {
                for (c in 0 until 4) {
                    val i = c * 4
                    val a0 = t[i]; val a1 = t[i + 1]; val a2 = t[i + 2]; val a3 = t[i + 3]
                    val xr = a0 xor a1 xor a2 xor a3
                    s[i] = a0 xor xr xor xtime(a0 xor a1) xor rk[off + i]
                    s[i + 1] = a1 xor xr xor xtime(a1 xor a2) xor rk[off + i + 1]
                    s[i + 2] = a2 xor xr xor xtime(a2 xor a3) xor rk[off + i + 2]
                    s[i + 3] = a3 xor xr xor xtime(a3 xor a0) xor rk[off + i + 3]
                }
            } else {
                for (i in 0 until 16) s[i] = t[i] xor rk[off + i]
            }
        }
        return ByteArray(16) { s[it].toByte() }
    }

    private fun gfMul(x: ByteArray, y: ByteArray): ByteArray {
        val z = IntArray(16)
        val v = IntArray(16) { y[it].toInt() and 0xff }
        for (i in 0 until 128) {
            val bit = ((x[i ushr 3].toInt() and 0xff) ushr (7 - (i and 7))) and 1
            if (bit != 0) {
                for (j in 0 until 16) z[j] = z[j] xor v[j]
            }
            val lsb = v[15] and 1
            for (j in 15 downTo 1) {
                v[j] = ((v[j] ushr 1) or ((v[j - 1] and 1) shl 7)) and 0xff
            }
            v[0] = (v[0] ushr 1) and 0xff
            if (lsb != 0) v[0] = v[0] xor 0xe1
        }
        return ByteArray(16) { z[it].toByte() }
    }

    private fun ghash(h: ByteArray, ct: ByteArray): ByteArray {
        var y = ByteArray(16)
        var off = 0
        while (off < ct.size) {
            val end = minOf(ct.size, off + 16)
            for (i in 0 until (end - off)) y[i] = (y[i].toInt() xor ct[off + i].toInt()).toByte()
            y = gfMul(y, h)
            off += 16
        }
        val lenBlock = ByteArray(16)
        val bitLen = ct.size.toLong() * 8L
        for (i in 0 until 8) lenBlock[8 + i] = ((bitLen ushr (56 - i * 8)) and 0xffL).toByte()
        for (i in 0 until 16) y[i] = (y[i].toInt() xor lenBlock[i].toInt()).toByte()
        return gfMul(y, h)
    }

    private fun gcmCtr(rk: IntArray, j0: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        val counter = j0.copyOf()
        var ctr = ((counter[12].toInt() and 0xff) shl 24) or
            ((counter[13].toInt() and 0xff) shl 16) or
            ((counter[14].toInt() and 0xff) shl 8) or
            (counter[15].toInt() and 0xff)
        var off = 0
        while (off < data.size) {
            ctr += 1
            counter[12] = (ctr ushr 24).toByte()
            counter[13] = (ctr ushr 16).toByte()
            counter[14] = (ctr ushr 8).toByte()
            counter[15] = ctr.toByte()
            val ks = aes256EncryptBlock(rk, counter)
            val len = minOf(16, data.size - off)
            for (i in 0 until len) out[off + i] = (data[off + i].toInt() xor ks[i].toInt()).toByte()
            off += 16
        }
        return out
    }

    private fun aes256GcmEncrypt(key: ByteArray, iv12: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == 32) { "Invalid key length: ${key.size}" }
        require(iv12.size == 12) { "Invalid IV length: ${iv12.size}" }
        val rk = aes256ExpandKey(key)
        val h = aes256EncryptBlock(rk, ByteArray(16))
        val j0 = ByteArray(16)
        iv12.copyInto(j0, 0, 0, 12)
        j0[15] = 1
        val ct = gcmCtr(rk, j0, plaintext)
        val s = ghash(h, ct)
        val e0 = aes256EncryptBlock(rk, j0)
        val out = ByteArray(ct.size + 16)
        ct.copyInto(out)
        for (i in 0 until 16) out[ct.size + i] = (s[i].toInt() xor e0[i].toInt()).toByte()
        return out
    }

    private fun aes256GcmDecrypt(key: ByteArray, iv12: ByteArray, ctWithTag: ByteArray): ByteArray {
        require(key.size == 32) { "Invalid key length: ${key.size}" }
        require(iv12.size == 12) { "Invalid IV length: ${iv12.size}" }
        require(ctWithTag.size >= 16) { "Invalid ciphertext" }
        val rk = aes256ExpandKey(key)
        val h = aes256EncryptBlock(rk, ByteArray(16))
        val j0 = ByteArray(16)
        iv12.copyInto(j0, 0, 0, 12)
        j0[15] = 1
        val ct = ctWithTag.copyOfRange(0, ctWithTag.size - 16)
        val tag = ctWithTag.copyOfRange(ctWithTag.size - 16, ctWithTag.size)
        val s = ghash(h, ct)
        val e0 = aes256EncryptBlock(rk, j0)
        var diff = 0
        for (i in 0 until 16) diff = diff or ((tag[i].toInt() and 0xff) xor ((s[i].toInt() xor e0[i].toInt()) and 0xff))
        if (diff != 0) error("Wrong vault PIN or corrupted vault")
        return gcmCtr(rk, j0, ct)
    }
}
