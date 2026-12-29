package org.appdevforall.customidebuilder.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class CatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun entry(type: String, slug: String, min: String, sha: String = "a".repeat(64), size: Long = 10, url: String = "https://addons.appdevforall.org/dl/$slug.cgp") =
        """{"type":"$type","slug":"$slug","addonId":"id.$slug","name":"Name $slug","version":"1.0","summary":"s","minAppVersion":"$min","download":{"url":"$url","sha256":"$sha","size":$size}}"""

    private fun catalog(vararg entries: String) = """{"schemaVersion":2,"generated":"x","addons":[${entries.joinToString(",")}]}"""

    /** versionCode of a v8 build at hour 10 on [date] (`YYYY-MM-DD`): `10 * YYMMDDHH + 2`. */
    private fun code(date: String): Long = ("${date.substring(2).replace("-", "")}10".toLong()) * 10 + 2

    @Test
    fun filtersByMinAppVersionAndType() {
        val parsed = Catalog.parse(
            catalog(
                entry("plugin", "old", "26.17"),
                entry("plugin", "same", "26.45"),
                entry("plugin", "newer", "26.46"),
                entry("template", "tpl", "26.40"),
                entry("template", "tpl-new", "27.01"),
                entry("snippet", "snip", "26.01"),
                entry("code-action", "action", "26.01"),
                entry("plugin", "nomin", ""),
            ),
        )
        val offer = Catalog.offer(parsed.addons, code("2026-11-03"))
        assertTrue(offer.hostVersionKnown)
        assertEquals(listOf("nomin", "old", "same", "tpl"), offer.addons.map { it.slug }.sorted())
        assertEquals(listOf(AddonKind.PLUGIN, AddonKind.PLUGIN, AddonKind.PLUGIN, AddonKind.TEMPLATE), offer.addons.map { it.kind })
    }

    @Test
    fun thePublic2651ApkIsRead2651NotAsANewerVersion() {
        // versionName C-r-1215-0149, versionCode 261215122: the APK on the download page.
        assertEquals(listOf(26, 51), AppVersion.fromVersionCode(261215122L))
        val all = Catalog.parse(catalog(entry("plugin", "now", "26.51"), entry("plugin", "next", "26.52"), entry("plugin", "later", "27.01"))).addons
        assertEquals(listOf("now"), Catalog.offer(all, 261215122L).addons.map { it.slug })
    }

    @Test
    fun theReleaseIsTheIsoWeekOfTheBuildDate() {
        assertEquals(listOf(26, 45), AppVersion.fromVersionCode(code("2026-11-02")))
        assertEquals(listOf(26, 44), AppVersion.fromVersionCode(code("2026-11-01")))
        assertEquals(listOf(26, 1), AppVersion.fromVersionCode(code("2025-12-29")))
        assertEquals(listOf(26, 53), AppVersion.fromVersionCode(code("2027-01-01")))
        assertEquals(listOf(27, 1), AppVersion.fromVersionCode(code("2027-01-04")))
        assertEquals(listOf(26, 9), AppVersion.fromVersionCode(code("2026-02-24")))
    }

    @Test
    fun anUnreadableHostVersionOffersOnlyAddonsWithoutAMinimumAndSaysSo() {
        val all = Catalog.parse(catalog(entry("plugin", "p", "26.45"), entry("plugin", "nomin", ""))).addons
        for (v in listOf(null, 0L, 1234L, 261315122L, 261232102L, 261215252L, 2612151220L)) {
            val offer = Catalog.offer(all, v)
            assertFalse("$v", offer.hostVersionKnown)
            assertEquals("$v", listOf("nomin"), offer.addons.map { it.slug })
        }
    }

    @Test
    fun versionComparison() {
        assertTrue(AppVersion.compare(listOf(26, 9), listOf(26, 10)) < 0)
        assertEquals(0, AppVersion.compare(listOf(26, 45), listOf(26, 45, 0)))
        assertEquals(listOf(26, 45), AppVersion.parse("v26.45-abc"))
    }

    @Test
    fun entriesWithoutAVerifiableDownloadAreSkipped() {
        val parsed = Catalog.parse(
            catalog(
                entry("plugin", "good", ""),
                entry("plugin", "BadSlug", ""),
                entry("plugin", "shortsha", "", sha = "abc"),
                entry("plugin", "upper", "", sha = "A".repeat(64)),
                entry("plugin", "nosize", "", size = -1),
            ),
        )
        assertEquals(listOf("good"), parsed.addons.map { it.slug })
        assertEquals(4, parsed.skipped)
    }

    @Test
    fun anEntryOverTheSizeCeilingIsSkipped() {
        val parsed = Catalog.parse(
            catalog(
                entry("plugin", "atmax", "", size = AddonLimits.MAX_BYTES),
                entry("plugin", "toobig", "", size = AddonLimits.MAX_BYTES + 1),
                entry("template", "huge", "", size = Long.MAX_VALUE),
            ),
        )
        assertEquals(listOf("atmax"), parsed.addons.map { it.slug })
        assertEquals(2, parsed.skipped)
    }

    @Test
    fun aDownloadIsRefusedBeforeAnyByteWhenTheDiskLacksRoom() {
        val bytes = TestSupport.noise(1000)
        val dir = File(tmp.newFolder(), "n")
        var opened = false
        val full = AddonDownloader({ opened = true; ByteArrayInputStream(bytes) }, usableSpace = { AddonLimits.SPACE_MARGIN + 999 })
        try {
            full.download(addonFor(bytes), dir)
            org.junit.Assert.fail("expected the download to be refused")
        } catch (e: DownloadException) {
            assertTrue(e.message, e.message!!.contains("not enough free space"))
        }
        assertFalse("nothing was fetched", opened)
        assertFalse("the folder it made is gone", dir.exists())
        val enough = AddonDownloader({ ByteArrayInputStream(bytes) }, usableSpace = { AddonLimits.SPACE_MARGIN + 1000 })
        assertEquals("dl.cgp", enough.download(addonFor(bytes), dir).name)
    }

    @Test
    fun aDownloadOverTheCeilingIsRefusedEvenIfTheCatalogEntryGotThrough() {
        val addon = CatalogAddon(AddonKind.PLUGIN, "big", "id.big", "Big", "1", "", "", "https://addons.appdevforall.org/dl/big.cgp", "a".repeat(64), AddonLimits.MAX_BYTES + 1)
        var opened = false
        try {
            AddonDownloader({ opened = true; ByteArrayInputStream(ByteArray(0)) }, usableSpace = { Long.MAX_VALUE }).download(addon, tmp.newFolder())
            org.junit.Assert.fail("expected the download to be refused")
        } catch (e: DownloadException) {
            assertTrue(e.message, e.message!!.contains("at most 512 MB"))
        }
        assertFalse(opened)
    }

    @Test
    fun aCatalogOfTheWrongShapeIsAnError() {
        for (bad in listOf("nope", """{"schemaVersion":1,"addons":[]}""", """{"schemaVersion":2}""")) {
            try {
                Catalog.parse(bad)
                throw AssertionError("accepted: $bad")
            } catch (e: CatalogException) {
                // expected
            }
        }
    }

    @Test
    fun fileNameFollowsTheKind() {
        val a = Catalog.parse(catalog(entry("plugin", "p", ""), entry("template", "t", ""))).addons
        assertEquals(listOf("p.cgp", "t.cgt"), a.map { it.fileName })
    }

    private fun addonFor(bytes: ByteArray, size: Long = bytes.size.toLong(), sha: String = sha(bytes)) =
        Catalog.parse(catalog(entry("plugin", "dl", "", sha = sha, size = size))).addons.single()

    @Test
    fun aMatchingDownloadIsSavedAndVerified() {
        val bytes = TestSupport.noise(100_000)
        val addon = addonFor(bytes)
        val file = AddonDownloader { ByteArrayInputStream(bytes) }.download(addon, tmp.newFolder())
        assertEquals("dl.cgp", file.name)
        assertEquals(bytes.toList(), file.readBytes().toList())
        assertNull(Catalog.verifyDownload(file, addon))
    }

    @Test
    fun aWrongShaIsRejectedAndNothingIsLeftBehind() {
        val bytes = TestSupport.noise(1000)
        val dir = tmp.newFolder()
        val addon = addonFor(bytes, sha = "b".repeat(64))
        try {
            AddonDownloader { ByteArrayInputStream(bytes) }.download(addon, dir)
            throw AssertionError("accepted")
        } catch (e: DownloadException) {
            assertTrue(e.message, e.message!!.contains("SHA-256"))
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun aWrongSizeIsRejected() {
        val bytes = TestSupport.noise(1000)
        val dir = tmp.newFolder()
        for (promised in listOf(999L, 1001L)) {
            val addon = addonFor(bytes, size = promised)
            try {
                AddonDownloader { ByteArrayInputStream(bytes) }.download(addon, dir)
                throw AssertionError("accepted a promise of $promised")
            } catch (e: DownloadException) {
                // expected
            }
            assertEquals(0, dir.listFiles()!!.size)
        }
    }

    @Test
    fun aServerThatSendsMoreThanPromisedIsCutOff() {
        var read = 0L
        val endless = object : java.io.InputStream() {
            override fun read(): Int { read++; return 1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { read += len; return len }
        }
        val addon = addonFor(ByteArray(10), size = 10, sha = "c".repeat(64))
        try {
            AddonDownloader { endless }.download(addon, tmp.newFolder())
            throw AssertionError("accepted")
        } catch (e: DownloadException) {
            assertTrue(read < 1_000_000)
        }
    }

    @Test
    fun aNetworkErrorPropagatesAndLeavesNothing() {
        val dir = tmp.newFolder()
        try {
            AddonDownloader { throw IOException("offline") }.download(addonFor(ByteArray(3)), dir)
            throw AssertionError("accepted")
        } catch (e: IOException) {
            assertEquals("offline", e.message)
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun cancellingAtAnyCheckStopsTheDownloadAndLeavesNothing() {
        val bytes = TestSupport.noise(1000)
        val addon = addonFor(bytes)
        // Call 1 is after the only chunk is read, 2 before the verification, 3 before the rename.
        for (stopAt in 1..3) {
            val dir = tmp.newFolder()
            var calls = 0
            try {
                AddonDownloader { ByteArrayInputStream(bytes) }.download(addon, dir, checkCancelled = { if (++calls == stopAt) throw java.util.concurrent.CancellationException("stop") })
                throw AssertionError("finished although cancelled at check $stopAt")
            } catch (e: java.util.concurrent.CancellationException) {
                assertEquals(stopAt, calls)
            }
            assertEquals("check $stopAt", 0, dir.listFiles()!!.size)
        }
    }

    @Test
    fun cancellingStopsTheCatalogRead() {
        try {
            AddonDownloader { ByteArrayInputStream("hello".toByteArray()) }.fetchCatalog(checkCancelled = { throw java.util.concurrent.CancellationException("stop") })
            throw AssertionError("finished")
        } catch (e: java.util.concurrent.CancellationException) {
            // expected
        }
    }

    @Test
    fun aMalformedRedirectLocationIsADownloadExceptionWithItsCause() {
        try {
            resolveRedirect("https://addons.appdevforall.org/a", "/bad path")
            throw AssertionError("accepted")
        } catch (e: DownloadException) {
            assertTrue(e.cause is IllegalArgumentException || e.cause is java.net.URISyntaxException)
        }
        assertEquals("https://addons.appdevforall.org/b/c", resolveRedirect("https://addons.appdevforall.org/a", "/b/c"))
        assertEquals("https://addons.appdevforall.org/a/d", resolveRedirect("https://addons.appdevforall.org/a/x", "d"))
    }

    @Test
    fun verifyDownloadChecksSizeAndDigest() {
        val f = File(tmp.root, "x").apply { writeBytes(ByteArray(5) { 1 }) }
        assertTrue(Catalog.verifyDownload(f, addonFor(ByteArray(5) { 1 }, size = 6))!!.contains("bytes"))
        assertNull(Catalog.verifyDownload(f, addonFor(ByteArray(5) { 1 })))
    }

    @Test
    fun theCatalogTextIsCapped() {
        val big = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte()); return len }
        }
        try {
            AddonDownloader { big }.fetchCatalog()
            throw AssertionError("accepted")
        } catch (e: DownloadException) {
            // expected
        }
        assertEquals("hello", AddonDownloader { ByteArrayInputStream("hello".toByteArray()) }.fetchCatalog())
    }

    @Test
    fun onlyHttpsToTheAddonsHostIsAllowed() {
        assertTrue(DownloadPolicy.isAllowed("https://addons.appdevforall.org/v2/catalog.json"))
        assertTrue(DownloadPolicy.isAllowed("https://ADDONS.appdevforall.org:443/dl/x.cgp"))
        for (bad in listOf(
            "http://addons.appdevforall.org/dl/x.cgp",
            "https://evil.example/dl/x.cgp",
            "https://addons.appdevforall.org.evil.example/x",
            "https://user@addons.appdevforall.org/x",
            "https://addons.appdevforall.org:8443/x",
            "file:///etc/passwd",
            "not a url",
        )) assertFalse(bad, DownloadPolicy.isAllowed(bad))
    }
}
