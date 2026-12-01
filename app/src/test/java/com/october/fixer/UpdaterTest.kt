package com.october.fixer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class UpdaterTest {

    private val sha = "a".repeat(64)
    private val primary = "https://raw.githubusercontent.com/sanyavibecoder/sv-fixer/updates/"
    private val mirror = "https://gitflic.ru/project/id1099025136/sv-fixer/blob/raw?file="
    private val installed = Updater.ApkIdentity("com.sanyakiller111.fixer", 3)
    private val updated = installed.copy(versionCode = 4)

    @get:Rule
    val cache = TemporaryFolder()

    @Test
    fun deleteStaleDownloadsRemovesOnlyOldUpdateApks() {
        val dir = cache.newFolder()
        val now = 10 * 24 * 3600_000L
        val old = java.io.File(dir, "fixer-update-1.apk").apply { writeText("x"); setLastModified(now - 25 * 3600_000L) }
        val fresh = java.io.File(dir, "fixer-update-2.apk").apply { writeText("x"); setLastModified(now - 3600_000L) }
        val other = java.io.File(dir, "report.apk").apply { writeText("x"); setLastModified(now - 25 * 3600_000L) }
        Updater.deleteStaleDownloads(dir, now)
        assertTrue(!old.exists())
        assertTrue(fresh.exists())
        assertTrue(other.exists())
    }

    @Test
    fun parsesRelease() {
        val r = Updater.parse("""{"versionCode":4,"versionName":"1.3","apk":"Fixer-1.3.apk","sha256":"${sha.uppercase()}","notes":"x"}""")!!
        assertEquals(4, r.code)
        assertEquals("1.3", r.name)
        assertEquals("Fixer-1.3.apk", r.apk)
        assertEquals(sha, r.sha256)
    }

    @Test
    fun rejectsReleaseWithoutCodeOrHash() {
        assertNull(Updater.parse("""{"versionName":"1.3","sha256":"$sha"}"""))
        assertNull(Updater.parse("""{"versionCode":4,"sha256":"abc"}"""))
        assertNull(Updater.parse("""{"versionCode":4}"""))
        assertNull(Updater.parse("""{"versionCode":4,"sha256":"$sha","apk":"../Fixer.apk"}"""))
    }

    @Test
    fun distinguishesCurrentNewerAndInvalidReleaseMetadata() {
        val json = """{"versionCode":4,"versionName":"1.3","sha256":"$sha"}"""
        assertEquals(Updater.CheckResult.Current, Updater.versionResult(4, json))
        assertEquals(Updater.CheckResult.Current, Updater.versionResult(5, json))
        assertTrue(Updater.versionResult(3, json) is Updater.CheckResult.Available)
        assertEquals(Updater.CheckResult.InvalidResponse, Updater.versionResult(4, "{}"))
        assertEquals(Updater.CheckResult.InvalidResponse, Updater.versionResult(4, "<html>error</html>"))
    }

    @Test
    fun fallsBackWhenPrimaryManifestIsMissingInvalidOrRedirectedToHttp() {
        val metadata = """{"versionCode":4,"sha256":"$sha"}""".toByteArray()
        for (status in listOf(404, 200, 302)) {
            val requests = mutableListOf<String>()
            val result = Updater.check(3) { url ->
                requests += url.toString()
                if (url.host == "raw.githubusercontent.com") {
                    Reply(url, status, "{}".toByteArray(), location = "http://example.test/version.json")
                } else {
                    Reply(url, 200, metadata)
                }
            }
            assertTrue(result is Updater.CheckResult.Available)
            assertEquals(listOf("${primary}version.json", "${mirror}version.json&commit=updates"), requests)
        }
    }

    @Test
    fun validPrimaryManifestShortCircuitsMirror() {
        val requests = mutableListOf<String>()
        val metadata = """{"versionCode":4,"sha256":"$sha"}""".toByteArray()
        val result = Updater.check(4) { url ->
            requests += url.toString()
            Reply(url, 200, metadata)
        }
        assertEquals(Updater.CheckResult.Current, result)
        assertEquals(listOf("${primary}version.json"), requests)
    }

    @Test
    fun retriesApkWhenPrimaryIsMissingTruncatedOrHasWrongHash() {
        val apk = "verified apk".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        val release = Updater.Release(4, "1.3", "Fixer-4.apk", hash, "")
        val bad = "bad apk".toByteArray()
        for ((status, length) in listOf(404 to 0L, 200 to apk.size.toLong(), 200 to bad.size.toLong())) {
            val requests = mutableListOf<String>()
            val progress = mutableListOf<Int>()
            val directory = cache.newFolder()
            val file = Updater.download(directory, release, installed, { url ->
                requests += url.toString()
                if (url.host == "raw.githubusercontent.com") Reply(url, status, bad, length)
                else Reply(url, 200, apk, length = -1L)
            }, { archive ->
                assertArrayEquals(apk, archive.readBytes())
                updated
            }) { progress += it }

            assertArrayEquals(apk, file.readBytes())
            assertEquals(listOf(file), directory.listFiles()?.toList())
            assertEquals(listOf("${primary}Fixer-4.apk", "${mirror}Fixer-4.apk&commit=updates"), requests)
            assertEquals(100, progress.last())
            assertEquals(1, progress.count { it == 100 })
        }
    }

    @Test
    fun discardsUnverifiedFilesWhenBothHostsFail() {
        val release = Updater.Release(4, "1.3", "Fixer-4.apk", sha, "")
        assertThrows(IllegalStateException::class.java) {
            Updater.download(
                cache.root, release, installed,
                { url -> Reply(url, 200, "bad apk".toByteArray()) },
                { throw AssertionError("APK inspected before SHA-256 was verified") },
            ) {}
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test
    fun reportsIndeterminateProgressUntilLengthIsKnownAndCompletesAfterVerification() {
        val apk = "verified apk".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        val release = Updater.Release(4, "1.3", "Fixer-4.apk", hash, "")
        for ((length, expected) in listOf(-1L to listOf(-1, 100), apk.size.toLong() to listOf(-1, 0, 99, 100))) {
            val progress = mutableListOf<Int>()
            Updater.download(
                cache.newFolder(), release, installed,
                { url -> Reply(url, 200, apk, length) },
                { updated },
            ) { progress += it }
            assertEquals(expected, progress)
        }
    }

    @Test
    fun rejectsUnreadableWrongPackageAndWrongVersionArchivesWithValidHash() {
        val apk = "archive bytes".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        val release = Updater.Release(4, "1.3", "Fixer-4.apk", hash, "")
        for (identity in listOf(null, updated.copy(packageName = "other.app"), installed, updated.copy(versionCode = 5))) {
            val requests = mutableListOf<String>()
            val progress = mutableListOf<Int>()
            assertThrows(IllegalStateException::class.java) {
                Updater.download(cache.root, release, installed, { url ->
                    requests += url.toString()
                    Reply(url, 200, apk)
                }, { identity }) { progress += it }
            }
            assertEquals(listOf("${primary}Fixer-4.apk", "${mirror}Fixer-4.apk&commit=updates"), requests)
            assertTrue(cache.root.listFiles()!!.isEmpty())
            assertTrue(100 !in progress)
        }
    }

    @Test
    fun rejectsStaleManifestBeforeDownloading() {
        val release = Updater.Release(3, "1.3", "Fixer-3.apk", sha, "")
        assertThrows(IllegalStateException::class.java) {
            Updater.download(
                cache.root, release, installed,
                { throw AssertionError("stale update downloaded") },
                { throw AssertionError("stale update inspected") },
            ) {}
        }
    }

    private class Reply(
        url: URL,
        private val status: Int,
        private val body: ByteArray,
        private val length: Long = body.size.toLong(),
        private val location: String? = null,
    ) : HttpsURLConnection(url) {
        override fun getResponseCode() = status
        override fun getContentLengthLong() = length
        override fun getHeaderField(name: String?) = location.takeIf { name == "Location" }
        override fun getInputStream(): InputStream = body.inputStream()
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
