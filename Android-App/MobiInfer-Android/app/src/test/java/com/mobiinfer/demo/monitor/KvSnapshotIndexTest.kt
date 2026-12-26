package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class KvSnapshotIndexTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val keyA = "a".repeat(64)
    private val keyB = "0123456789abcdef".repeat(4)

    private val first = Rec(keyA, contextSize = 16384, tokens = 7021, bytes = 150_000_000L, created = 1_700_000_000_000L, used = 1_700_000_100_000L)
    private val second = Rec(keyB, contextSize = 16384, tokens = 4096, bytes = 96_000_000L, created = 1_700_000_200_000L, used = 1_700_000_300_000L, draftBytes = 5_000_000L)

    @Test
    fun theIndexAsTheStoreWritesItNow() {
        val entries = KvSnapshotIndex.parse(index(2, listOf(first, second)))

        assertEquals(2, entries.size)
        val a = entries[0]
        assertEquals(keyA, a.key)
        assertEquals(16384, a.contextSize)
        assertEquals(7021, a.tokens)
        assertEquals(150_000_000L, a.bytes)
        // No draft model: the fields are there and empty.
        assertEquals(0L, a.draftBytes)
        assertEquals(150_000_000L, a.totalBytes)
        assertEquals(1_700_000_000_000L, a.createdMs)
        assertEquals(1_700_000_100_000L, a.lastUsedMs)
        val b = entries[1]
        assertEquals(keyB, b.key)
        assertEquals(5_000_000L, b.draftBytes)
        assertEquals(101_000_000L, b.totalBytes)
    }

    @Test
    fun theIndexOfTheFirstVersionHasNoDraftFields() {
        // 168 bytes a record, where the second version has 252.
        val entry = KvSnapshotIndex.parse(index(1, listOf(first.copy(contextSize = 8192, tokens = 1024, bytes = 12_000_000L)))).single()
        assertEquals(8192, entry.contextSize)
        assertEquals(1024, entry.tokens)
        assertEquals(12_000_000L, entry.bytes)
        assertEquals(0L, entry.draftBytes)
    }

    @Test
    fun onlyWholeRecordsAreListed() {
        // The header counts two; the second was cut off part-way.
        val out = header(version = 2, count = 2)
        out.write(record(first, version = 2))
        out.write(record(second, version = 2).copyOf(60))
        assertEquals(listOf(keyA), KvSnapshotIndex.parse(out.toByteArray()).map { it.key })
    }

    @Test
    fun whatTheStoreWouldNotLoadIsNotListed() {
        assertTrue(KvSnapshotIndex.parse(index(2, listOf(first.copy(bytes = 0L)))).isEmpty())
        // A key that is not 64 hex characters.
        assertTrue(KvSnapshotIndex.parse(index(2, listOf(first.copy(key = "z".repeat(64))))).isEmpty())
    }

    @Test
    fun notAnIndex() {
        assertTrue(KvSnapshotIndex.parse(ByteArray(0)).isEmpty())
        assertTrue(KvSnapshotIndex.parse(ByteArray(47)).isEmpty())
        assertTrue(KvSnapshotIndex.parse("MKVSIDX2".toByteArray() + ByteArray(40)).isEmpty())
        // A version this build does not know.
        assertTrue(KvSnapshotIndex.parse(index(3, emptyList())).isEmpty())
    }

    @Test
    fun emptyStoreAndMissingFile() {
        assertTrue(KvSnapshotIndex.parse(index(2, emptyList())).isEmpty())
        assertTrue(KvSnapshotIndex.read(File(folder.root, "nothing.bin")).isEmpty())
        // A folder is not an index either.
        assertTrue(KvSnapshotIndex.read(folder.root).isEmpty())
    }

    @Test
    fun readFromDisk() {
        val file = folder.newFile(KvSnapshotIndex.FILE_NAME)
        file.writeBytes(index(2, listOf(second)))
        val entry = KvSnapshotIndex.read(file).single()
        assertEquals(keyB, entry.key)
        assertEquals(5_000_000L, entry.draftBytes)
    }

    @Test
    fun aCountTooLargeToBeTrue() {
        // The header claims 5,000 records, past the store's own limit; one is there.
        val out = header(version = 2, count = 5_000)
        out.write(record(first, version = 2))
        assertEquals(listOf(keyA), KvSnapshotIndex.parse(out.toByteArray()).map { it.key })
    }

    // ---- writing the file as the store does ----

    private data class Rec(
        val key: String,
        val contextSize: Int,
        val tokens: Int,
        val bytes: Long,
        val created: Long,
        val used: Long,
        val draftBytes: Long = 0L,
    )

    private fun index(version: Int, records: List<Rec>): ByteArray {
        val out = header(version, records.size)
        records.forEach { out.write(record(it, version)) }
        return out.toByteArray()
    }

    private fun header(version: Int, count: Int): ByteArrayOutputStream = ByteArrayOutputStream().apply {
        write("MKVSIDX1".toByteArray(Charsets.ISO_8859_1))
        u32(this, version.toLong())
        u32(this, count.toLong())
        write(ByteArray(32) { 0x5a })
    }

    private fun record(r: Rec, version: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(r.key.toByteArray(Charsets.ISO_8859_1))
        out.write("f".repeat(64).toByteArray(Charsets.ISO_8859_1))
        u32(out, r.contextSize.toLong())
        u32(out, 1) // type_k
        u32(out, 1) // type_v
        u32(out, r.tokens.toLong())
        u64(out, r.bytes)
        u64(out, r.created)
        u64(out, r.used)
        if (version == 2) {
            out.write("e".repeat(64).toByteArray(Charsets.ISO_8859_1))
            u32(out, 0)
            u32(out, 1)
            u32(out, 1)
            u64(out, r.draftBytes)
        }
        return out.toByteArray()
    }

    private fun u32(out: ByteArrayOutputStream, value: Long) {
        for (i in 0..3) out.write(((value shr (8 * i)) and 0xffL).toInt())
    }

    private fun u64(out: ByteArrayOutputStream, value: Long) {
        u32(out, value and 0xffffffffL)
        u32(out, value ushr 32)
    }
}
