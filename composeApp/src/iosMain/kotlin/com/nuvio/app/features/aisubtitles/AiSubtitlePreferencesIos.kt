package com.nuvio.app.features.aisubtitles

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecRandomDefault
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformSecureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "Random byte length must be non-negative" }
    if (size == 0) return ByteArray(0)
    val buf = ByteArray(size)
    val status = buf.usePinned { pinned ->
        SecRandomCopyBytes(kSecRandomDefault, size.convert(), pinned.addressOf(0))
    }
    check(status == errSecSuccess) { "SecRandomCopyBytes failed (OSStatus $status)" }
    return buf
}

/**
 * iOS device-local storage for AI subtitle settings, Keychain-backed API keys,
 * LRU-bounded disk cache, and temporary SRT output files.
 */
@OptIn(ExperimentalForeignApi::class)
internal object AiSubtitlePreferencesIos {
    private const val MAX_CACHE_FILES = 30
    private const val MAX_CACHE_BYTES = 8L * 1024 * 1024
    private var installed = false

    fun initialize() {
        if (installed) return
        installed = true
        val defaults = NSUserDefaults.standardUserDefaults
        val fm = NSFileManager.defaultManager
        val cachesRoot = (fm.URLsForDirectory(NSCachesDirectory, NSUserDomainMask).firstOrNull() as? NSURL)?.path
            ?: "/tmp"
        val cacheDir = "$cachesRoot/ai_subtitle_cache"
        val liveDir = "$cachesRoot/ai_subtitles_live"

        // One-time migration of legacy plaintext API keys from NSUserDefaults to iOS Keychain.
        val knownSecretKeys = AiProvider.entries.map { "ai_sub_key_${it.id}" } + "ai_sub_key_typesafe_jev"
        knownSecretKeys.forEach { migrateLegacySecretIfNeeded(defaults, it) }

        AiSubtitlePreferencesRepository.installStorage(
            object : AiSubtitlePlatformStorage {
                override fun getBoolean(key: String, default: Boolean): Boolean =
                    if (defaults.objectForKey(key) != null) defaults.boolForKey(key) else default

                override fun putBoolean(key: String, value: Boolean) {
                    defaults.setBool(value, forKey = key)
                }

                override fun getString(key: String): String? = defaults.stringForKey(key)

                override fun putString(key: String, value: String?) {
                    if (value == null) defaults.removeObjectForKey(key) else defaults.setObject(value, forKey = key)
                }

                override fun getSecret(key: String): String? {
                    migrateLegacySecretIfNeeded(defaults, key)
                    return IosAiKeychain.read(key)
                }

                override fun putSecret(key: String, value: String?) {
                    val trimmed = value?.trim().orEmpty().ifEmpty { null }
                    if (trimmed == null) {
                        IosAiKeychain.delete(key)
                        defaults.removeObjectForKey(key)
                    } else if (IosAiKeychain.write(key, trimmed)) {
                        defaults.removeObjectForKey(key)
                    }
                }

                override fun hasSecret(key: String): Boolean {
                    migrateLegacySecretIfNeeded(defaults, key)
                    return !IosAiKeychain.read(key).isNullOrBlank()
                }

                override fun readCacheFile(name: String): String? {
                    val path = "$cacheDir/$name"
                    if (!fm.fileExistsAtPath(path)) return null
                    fm.setAttributes(mapOf<Any?, Any>(NSFileModificationDate to NSDate()), ofItemAtPath = path, error = null)
                    return NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
                }

                override fun writeCacheFile(name: String, content: String) {
                    fm.createDirectoryAtPath(cacheDir, withIntermediateDirectories = true, attributes = null, error = null)
                    val path = "$cacheDir/$name"
                    NSString.create(string = content)
                        .writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
                    trimCache(fm, cacheDir)
                }

                override fun clearCacheFiles(): Int {
                    val items = fm.contentsOfDirectoryAtPath(cacheDir, error = null) ?: return 0
                    var count = 0
                    for (item in items) {
                        val name = item as? String ?: continue
                        if (fm.removeItemAtPath("$cacheDir/$name", error = null)) count++
                    }
                    return count
                }

                override fun writeTempSubtitleFile(name: String, srtContent: String): String? {
                    fm.createDirectoryAtPath(liveDir, withIntermediateDirectories = true, attributes = null, error = null)
                    val path = "$liveDir/$name"
                    val ok = NSString.create(string = srtContent)
                        .writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
                    if (!ok) return null
                    clearTempSubtitleFiles(keepFileName = name)
                    return NSURL.fileURLWithPath(path).absoluteString
                }

                override fun clearTempSubtitleFiles(keepFileName: String?) {
                    val items = fm.contentsOfDirectoryAtPath(liveDir, error = null) ?: return
                    for (item in items) {
                        val fileName = item as? String ?: continue
                        if (fileName.startsWith("ai_") && fileName.endsWith(".srt") && fileName != keepFileName) {
                            fm.removeItemAtPath("$liveDir/$fileName", error = null)
                        }
                    }
                }

                override fun secureRandomBytes(size: Int): ByteArray = platformSecureRandomBytes(size)
            }
        )
    }

    private fun migrateLegacySecretIfNeeded(defaults: NSUserDefaults, key: String) {
        val legacy = defaults.stringForKey(key) ?: return
        val trimmed = legacy.trim()
        if (trimmed.isNotEmpty() && IosAiKeychain.read(key).isNullOrBlank()) {
            if (!IosAiKeychain.write(key, trimmed)) {
                return
            }
        }
        defaults.removeObjectForKey(key)
    }

    private fun trimCache(fm: NSFileManager, dir: String) {
        val items = fm.contentsOfDirectoryAtPath(dir, error = null) ?: return
        data class CacheEntry(val path: String, val modified: Double, val size: Long)
        val entries = items.mapNotNull { item ->
            val fileName = item as? String ?: return@mapNotNull null
            if (!fileName.endsWith(".json")) return@mapNotNull null
            val path = "$dir/$fileName"
            val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return@mapNotNull null
            val modified = (attrs[NSFileModificationDate] as? NSDate)?.timeIntervalSince1970 ?: 0.0
            val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
            CacheEntry(path, modified, size)
        }.sortedByDescending { it.modified }
        var total = 0L
        entries.forEachIndexed { index, entry ->
            total += entry.size
            if (index >= MAX_CACHE_FILES || total > MAX_CACHE_BYTES) {
                fm.removeItemAtPath(entry.path, error = null)
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private object IosAiKeychain {
    private const val KEYCHAIN_SERVICE = "com.nuvio.media.aisubtitles"

    fun read(key: String): String? = withQuery(key) { query ->
        CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val result = alloc<CFTypeRefVar>()
            val status = SecItemCopyMatching(query, result.ptr)
            if (status == errSecItemNotFound || status != errSecSuccess) return@memScoped null
            val data: CFDataRef = result.value?.reinterpret() ?: return@memScoped null
            try {
                val bytes = CFDataGetBytePtr(data) ?: return@memScoped null
                val length = CFDataGetLength(data).toInt()
                ByteArray(length) { bytes[it].toByte() }.decodeToString()
            } finally {
                CFRelease(data)
            }
        }
    }

    fun write(key: String, value: String): Boolean = withQuery(key) { query ->
        val bytes = value.encodeToByteArray().toUByteArray()
        if (bytes.isEmpty()) return@withQuery false
        val data = CFDataCreate(null, bytes.refTo(0), bytes.size.toLong()) ?: return@withQuery false
        val attributes = createDictionary()
        try {
            CFDictionarySetValue(attributes, kSecValueData, data)
            CFDictionarySetValue(attributes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            val updateStatus = SecItemUpdate(query, attributes)
            if (updateStatus == errSecItemNotFound) {
                CFDictionarySetValue(query, kSecValueData, data)
                CFDictionarySetValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                SecItemAdd(query, null) == errSecSuccess
            } else {
                updateStatus == errSecSuccess
            }
        } finally {
            CFRelease(attributes)
            CFRelease(data)
        }
    }

    fun delete(key: String) {
        withQuery(key) { query ->
            SecItemDelete(query)
        }
    }

    private fun createDictionary(): CFMutableDictionaryRef =
        CFDictionaryCreateMutable(
            null,
            0L,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        ) ?: error("Unable to create Keychain dictionary")

    private inline fun <T> withQuery(key: String, block: (CFMutableDictionaryRef) -> T): T {
        val service = CFStringCreateWithCString(null, KEYCHAIN_SERVICE, kCFStringEncodingUTF8)
            ?: error("Unable to encode Keychain service")
        val account = CFStringCreateWithCString(null, key, kCFStringEncodingUTF8)
            ?: error("Unable to encode Keychain account")
        val query = createDictionary()
        try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, service)
            CFDictionarySetValue(query, kSecAttrAccount, account)
            return block(query)
        } finally {
            CFRelease(query)
            CFRelease(account)
            CFRelease(service)
        }
    }
}
