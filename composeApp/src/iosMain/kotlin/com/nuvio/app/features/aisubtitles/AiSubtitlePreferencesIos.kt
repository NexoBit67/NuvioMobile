package com.nuvio.app.features.aisubtitles

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

/** iOS device-local storage for AI subtitle settings, disk cache, and temporary SRT output files. */
@OptIn(ExperimentalForeignApi::class)
internal object AiSubtitlePreferencesIos {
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

                override fun getSecret(key: String): String? = defaults.stringForKey(key)

                override fun putSecret(key: String, value: String?) {
                    if (value.isNullOrBlank()) defaults.removeObjectForKey(key)
                    else defaults.setObject(value, forKey = key)
                }

                override fun hasSecret(key: String): Boolean = defaults.objectForKey(key) != null

                override fun readCacheFile(name: String): String? {
                    val path = "$cacheDir/$name"
                    if (!fm.fileExistsAtPath(path)) return null
                    return NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
                }

                override fun writeCacheFile(name: String, content: String) {
                    fm.createDirectoryAtPath(cacheDir, withIntermediateDirectories = true, attributes = null, error = null)
                    val path = "$cacheDir/$name"
                    NSString.create(string = content).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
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
                    return if (ok) NSURL.fileURLWithPath(path).absoluteString else null
                }
            }
        )
    }
}
