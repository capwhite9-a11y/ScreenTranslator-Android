package com.screentrans.app.ocr

import com.screentrans.app.ocr.comic.withOrtSessionOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrtXnnpackConfigTest {
    open class LegacyOptions : AutoCloseable {
        var threads = 0
        var xnnpack: Map<String, String>? = null
        var closed = false

        fun setIntraOpNumThreads(count: Int) { threads = count }
        fun addXnnpack(config: Map<String, String>) { xnnpack = config }
        override fun close() { closed = true }
    }

    class Options : LegacyOptions() {
        val entries = mutableMapOf<String, String>()

        fun addConfigEntry(key: String, value: String) { entries[key] = value }
    }

    @Test fun disablesSpinningAndPreservesBothThreadCounts() {
        val (provider, options) = withOrtSessionOptions(
            Options::class.java, 4, useNnapi = false, useXnnpack = true
        ) { name, opts -> name to opts }

        assertEquals("xnnpack", provider)
        assertEquals(mapOf("session.intra_op.allow_spinning" to "0"), options.entries)
        assertEquals(4, options.threads)
        assertEquals(mapOf("intra_op_num_threads" to "4"), options.xnnpack)
    }

    @Test fun missingConfigEntryLimitsOnlyOrtWorkers() {
        val (provider, options) = withOrtSessionOptions(
            LegacyOptions::class.java, 6, useNnapi = false, useXnnpack = true
        ) { name, opts -> name to opts }

        assertEquals("xnnpack", provider)
        assertEquals(1, options.threads)
        assertEquals(mapOf("intra_op_num_threads" to "6"), options.xnnpack)
    }

    @Test fun failedXnnpackSessionDoesNotLeakSpinConfigIntoCpu() {
        val (failed, cpu) = retryOnCpu(Options::class.java)
        assertEquals("0", failed.entries["session.intra_op.allow_spinning"])
        assertTrue(cpu.entries.isEmpty())
    }

    @Test fun failedLegacyXnnpackSessionRestoresCpuThreadCount() {
        val (failed, _) = retryOnCpu(LegacyOptions::class.java)
        assertEquals(1, failed.threads)
    }

    private fun <O : LegacyOptions> retryOnCpu(type: Class<O>): Pair<O, O> {
        val attempts = mutableListOf<Pair<String, O>>()
        val cpu = withOrtSessionOptions(type, 5, useNnapi = false, useXnnpack = true) { name, opts ->
            attempts.add(name to opts)
            if (name == "xnnpack") error("Simulated session creation failure")
            opts
        }

        assertEquals(listOf("xnnpack", "cpu"), attempts.map { it.first })
        val failed = attempts.first().second
        assertTrue(failed.closed)
        assertNotSame(failed, cpu)
        assertFalse(cpu.closed)
        assertEquals(5, cpu.threads)
        assertNull(cpu.xnnpack)
        return failed to cpu
    }
}
