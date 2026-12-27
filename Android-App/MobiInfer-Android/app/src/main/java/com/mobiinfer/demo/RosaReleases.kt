package com.mobiinfer.demo

import org.json.JSONObject
import java.util.zip.ZipFile

/** Stable releases produced by the Rosa tag workflow. No token or upstream mirror is needed. */
internal object RosaReleases {
    private const val REPO = "kiraboshi/rosa"
    const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val LIB = "lib/arm64-v8a/"
    private val versionPattern = Regex("[0-9]+[.][0-9]+[.][0-9]+")

    // Use the packaged libraries, even when an accelerated device is currently running on CPU.
    fun variant(apk: String): String? = runCatching {
        ZipFile(apk).use { zip ->
            if (zip.getEntry("${LIB}libllama.so") == null) return null
            val vulkan = zip.getEntry("${LIB}libggml-vulkan.so") != null
            val hexagon = zip.getEntry("${LIB}libggml-hexagon.so") != null
            when {
                vulkan && hexagon -> "accelerated"
                !vulkan && !hexagon -> "cpu"
                else -> null
            }
        }
    }.getOrNull()

    private fun version(name: String): List<Int>? {
        if (!versionPattern.matches(name)) return null
        return name.split('.').map { it.toIntOrNull() ?: return null }
    }

    fun isNewer(candidate: String, installed: String): Boolean? {
        val next = version(candidate) ?: return null
        val current = version(installed) ?: return null
        for (i in next.indices) {
            if (next[i] != current[i]) return next[i] > current[i]
        }
        return false
    }

    fun parse(body: String, installedApk: String): UpdateInfo? = runCatching {
        val release = JSONObject(body)
        if (release.getBoolean("draft") || release.getBoolean("prerelease")) return null
        val tag = release.getString("tag_name")
        val name = tag.removePrefix("v")
        if (name == tag || version(name) == null) return null
        val variant = variant(installedApk) ?: return null
        val filename = "Rosa-$tag-arm64-v8a-$variant.apk"
        val url = "https://github.com/$REPO/releases/download/$tag/$filename"
        val assets = release.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
            .singleOrNull { it.getString("name") == filename } ?: return null
        if (apk.getString("state") != "uploaded" || apk.getString("browser_download_url") != url) return null
        val digest = apk.getString("digest")
        if (!digest.startsWith("sha256:")) return null
        val sha = digest.removePrefix("sha256:")
        if (sha.length != 64 || !ApkMirrorSelector.isValidSha256Hex(sha)) return null
        val size = apk.getLong("size")
        if (size <= 0) return null
        UpdateInfo(
            versionCode = null,
            versionName = name,
            sha256 = sha,
            sizeBytes = size,
            apkUrls = listOf(url),
            notes = if (release.isNull("body")) "" else release.optString("body").trim().take(2000),
            minSupportedVersionCode = 0,
        )
    }.getOrNull()
}
