package com.mobiinfer.demo

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RosaReleasesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun installed(vararg libs: String): String {
        val apk = temp.newFile()
        ZipOutputStream(apk.outputStream()).use { zip ->
            for (lib in listOf("llama") + libs) {
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/lib$lib.so"))
                zip.closeEntry()
            }
        }
        return apk.absolutePath
    }

    private fun asset(variant: String): JSONObject {
        val name = "Rosa-v0.5.19-arm64-v8a-$variant.apk"
        return JSONObject()
            .put("name", name)
            .put("browser_download_url", "https://github.com/kiraboshi/rosa/releases/download/v0.5.19/$name")
            .put("state", "uploaded")
            .put("size", 12345)
            .put("digest", "sha256:" + (if (variant == "cpu") "a" else "b").repeat(64))
    }

    private fun release(vararg assets: JSONObject) = JSONObject()
        .put("tag_name", "v0.5.19")
        .put("draft", false)
        .put("prerelease", false)
        .put("body", "Release notes")
        .put("assets", JSONArray(assets.toList()))

    @Test
    fun selectsByPackagedBackendsAndUsesTheMatchingDigest() {
        val json = release(asset("accelerated"), JSONObject().put("name", "SHA256SUMS"), asset("cpu")).toString()
        val cpu = requireNotNull(RosaReleases.parse(json, installed()))
        assertEquals("0.5.19", cpu.versionName)
        assertEquals("a".repeat(64), cpu.sha256)
        assertEquals(12345L, cpu.sizeBytes)
        assertEquals("Release notes", cpu.notes)
        val accelerated = requireNotNull(RosaReleases.parse(json, installed("ggml-hexagon", "ggml-vulkan")))
        assertEquals("b".repeat(64), accelerated.sha256)
        assertEquals("Rosa-v0.5.19-arm64-v8a-accelerated.apk", accelerated.apkUrls.single().substringAfterLast('/'))
        assertNull(RosaReleases.parse(json, installed("ggml-vulkan")))
        assertNull(RosaReleases.parse(json, temp.newFile().absolutePath))
    }

    @Test
    fun rejectsDraftsPreviewsMissingAndAmbiguousAssets() {
        val apk = installed()
        val cpu = asset("cpu")
        for (invalid in listOf(
            release(cpu).put("draft", true),
            release(cpu).put("prerelease", true),
            release(cpu).put("tag_name", "v0.5.19-beta"),
            release(asset("accelerated")),
            release(cpu, cpu),
            release(asset("cpu").put("state", "starter")),
            release(asset("cpu").put("size", 0)),
            release(asset("cpu").put("digest", "sha256:abcd")),
            release(asset("cpu").put("digest", JSONObject.NULL)),
            release(asset("cpu").put("browser_download_url", "https://example.org/cpu.apk")),
        )) assertNull(invalid.toString(), RosaReleases.parse(invalid.toString(), apk))
        assertNull(RosaReleases.parse("<html>", apk))
    }

    @Test
    fun comparesNumericComponentsAndRejectsInvalidVersions() {
        assertEquals(true, RosaReleases.isNewer("0.5.10", "0.5.9"))
        assertEquals(true, RosaReleases.isNewer("1.0.0", "0.99.99"))
        assertEquals(false, RosaReleases.isNewer("0.5.19", "0.5.19"))
        assertEquals(false, RosaReleases.isNewer("0.5.19", "0.6.0"))
        assertNull(RosaReleases.isNewer("0.5.9999999999999", "0.5.1"))
        assertNull(RosaReleases.isNewer("0.5.19", "0.5.18-debug"))
    }
}
