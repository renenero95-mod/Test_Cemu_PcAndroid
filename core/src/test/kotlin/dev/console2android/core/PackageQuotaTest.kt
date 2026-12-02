package dev.console2android.core

import dev.console2android.core.convert.ConvertedPackage
import dev.console2android.core.convert.Fx1Pipeline
import dev.console2android.core.convert.JobRunner
import dev.console2android.core.convert.PackageStore
import dev.console2android.core.job.ConversionMode
import dev.console2android.core.job.JobState
import dev.console2android.core.library.ImportResult
import dev.console2android.core.library.JobFactory
import dev.console2android.core.library.JobStore
import dev.console2android.core.library.SourceLibrary
import dev.console2android.core.report.DeviceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** LRU eviction of converted packages under a byte quota. */
class PackageQuotaTest {
    private lateinit var root: File
    private lateinit var lib: SourceLibrary
    private lateinit var pk: PackageStore
    private var n = 0
    @Before fun setUp() { root = Files.createTempDirectory("c2a-quota").toFile(); lib = SourceLibrary(root, { 1_000L }, 0L); pk = PackageStore(root) }
    @After fun tearDown() { root.deleteRecursively() }

    /** Three distinct packages from one source: the cache key includes the conversion mode. */
    private fun convert(i: Int): ConvertedPackage {
        val mode = ConversionMode.entries[i - 3]
        val e = (lib.importSource(ByteArrayInputStream(dev.console2android.core.fx1.Fx1Samples.sumAndDouble()), "s.fx1").let { r ->
            (r as? ImportResult.Added)?.entry ?: lib.list().single()
        })
        val o = JobRunner(lib, pk, JobStore(root), DeviceInfo("t", "0", "none"), Fx1Pipeline.stages()) { 1_000L }.run(JobFactory.create(e, mode, null) { "j${++n}" })
        assertEquals(o.events.map { it.event.code }.toString(), JobState.READY, o.job.state)
        return checkNotNull(pk.get(checkNotNull(o.packageId)))
    }

    @Test fun evictsLeastRecentlyUsedFirstAndKeepsProtectedPackages() {
        val a = convert(3); val b = convert(4); val c = convert(5)
        pk.markUsed(a.id, 10); pk.markUsed(b.id, 30); pk.markUsed(c.id, 20)
        val total = pk.totalBytes()
        // room for roughly two packages: the oldest-used (a) goes first
        val sizeA = pk.sizeOf(a)
        val ev = pk.enforceQuota(total - sizeA / 2)
        assertEquals(listOf(a.id), ev)
        assertTrue(pk.get(a.id) == null && pk.get(b.id) != null && pk.get(c.id) != null)
        // a kept package survives even when it is the least recently used
        val ev2 = pk.enforceQuota(0, keep = setOf(c.id))
        assertEquals(listOf(b.id), ev2) // c is protected and the only one left
        assertTrue(pk.get(c.id) != null)
    }

    @Test fun noEvictionWhenUnderQuotaAndUseTimeSurvivesReopen() {
        val a = convert(3)
        assertEquals(emptyList<String>(), pk.enforceQuota(Long.MAX_VALUE))
        pk.markUsed(a.id, 12345)
        assertEquals(12345L, PackageStore(root).lastUsed(checkNotNull(pk.get(a.id))))
        assertTrue(pk.get(a.id)!!.integrityProblems().isEmpty()) // the use marker is not part of the hash-bound files
    }

    @Test fun fallsBackToCreationTimeAndRejectsBadIds() {
        val a = convert(3)
        assertEquals(1_000L, pk.lastUsed(a))
        pk.markUsed("../x", 5); pk.markUsed("zz", 5) // ignored
        assertTrue(runCatching { pk.enforceQuota(-1) }.isFailure)
    }
}
