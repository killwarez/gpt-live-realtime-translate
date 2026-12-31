package com.m15.gptlive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AppUpdatesTest {
    private val digest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private fun asset(code: Int) = JSONObject()
        .put("name", "GPT-Live-$code.apk")
        .put("size", 3)
        .put("digest", digest)
        .put("browser_download_url",
            "https://github.com/killwarez/gpt-live-realtime-translate/releases/download/v1/GPT-Live-$code.apk")

    private fun release(vararg items: JSONObject) = JSONObject().put("assets", JSONArray(items.toList()))

    @Test fun onlyNewStableBuilds() {
        val json = release(asset(10), asset(9))
        assertEquals(10L, latestApk(json, 8)?.code)
        assertNull(latestApk(json, 10))
        assertNull(latestApk(json, 11))
        assertNull(latestApk(json.put("prerelease", true), 8))
        assertNull(latestApk(release(asset(10)).put("draft", true), 8))
    }

    @Test fun rejectUntrustedOrIncompleteMetadata() {
        assertNull(latestApk(release(asset(5).put("browser_download_url", "https://example.org/GPT-Live-5.apk")), 4))
        assertNull(latestApk(release(asset(5).put("digest", "")), 4))
        assertNull(latestApk(release(asset(5).put("size", Long.MAX_VALUE)), 4))
    }

    @Test fun verifyCachedFile() {
        val apk = requireNotNull(latestApk(release(asset(5)), 4))
        val file = File.createTempFile("update", ".apk")
        try {
            file.writeText("abc")
            assertTrue(apk.matches(file))
            file.writeText("abd")
            assertFalse(apk.matches(file))
            file.writeText("ab")
            assertFalse(apk.matches(file))
        } finally {
            file.delete()
        }
    }
}
