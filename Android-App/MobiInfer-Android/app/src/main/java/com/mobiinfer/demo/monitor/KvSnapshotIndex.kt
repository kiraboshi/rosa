package com.mobiinfer.demo.monitor

import java.io.File

/** One KV cache snapshot the store keeps on disk. */
data class KvSnapshotEntry(
    /** 64 hex characters: the store's key over the context and the prompt's first tokens. */
    val key: String,
    val contextSize: Int,
    /** Prompt tokens the cache holds. */
    val tokens: Int,
    /** The cache itself; [draftBytes] is what a draft model's cache takes beside it. */
    val bytes: Long,
    val draftBytes: Long,
    val createdMs: Long,
    val lastUsedMs: Long,
) {
    val totalBytes: Long get() = bytes + draftBytes
}

/**
 * Reads the snapshot store's `index.bin`: which KV caches are kept, how
 * large, and for how many tokens. Reading never changes anything: a file that
 * is not as expected yields what is whole in it, or nothing.
 *
 * The file is little-endian: a 48-byte header (magic `MKVSIDX1`, version,
 * count, SHA-256), then one record per snapshot, 168 bytes in version 1 and
 * 252 in version 2, where the extra fields describe a draft model's cache.
 */
object KvSnapshotIndex {
    const val FILE_NAME = "index.bin"
    const val MAX_ENTRIES = 4096

    private const val HEADER_BYTES = 48
    private const val RECORD_V1_BYTES = 168
    private const val RECORD_V2_BYTES = 252
    private val MAGIC = "MKVSIDX1".toByteArray(Charsets.ISO_8859_1)

    fun read(file: File): List<KvSnapshotEntry> {
        val bytes = try {
            if (!file.isFile || file.length() > MAX_FILE_BYTES) return emptyList()
            file.readBytes()
        } catch (_: java.io.IOException) {
            return emptyList()
        }
        return parse(bytes)
    }

    fun parse(bytes: ByteArray): List<KvSnapshotEntry> {
        if (bytes.size < HEADER_BYTES || !bytes.copyOfRange(0, 8).contentEquals(MAGIC)) return emptyList()
        val version = u32(bytes, 8)
        val recordBytes = when (version) {
            1L -> RECORD_V1_BYTES
            2L -> RECORD_V2_BYTES
            else -> return emptyList()
        }
        val count = u32(bytes, 12).coerceAtMost(MAX_ENTRIES.toLong()).toInt()
        val entries = ArrayList<KvSnapshotEntry>(count)
        var at = HEADER_BYTES
        repeat(count) {
            if (at + recordBytes > bytes.size) return entries
            val key = hex(bytes, at, 64) ?: return entries
            val entry = KvSnapshotEntry(
                key = key,
                contextSize = u32(bytes, at + 128).toInt(),
                tokens = u32(bytes, at + 140).toInt(),
                bytes = u64(bytes, at + 144),
                draftBytes = if (version == 2L) u64(bytes, at + 244) else 0L,
                createdMs = u64(bytes, at + 152),
                lastUsedMs = u64(bytes, at + 160),
            )
            // What the store would not load is not listed either.
            if (entry.bytes > 0L && entry.tokens >= 0) entries += entry
            at += recordBytes
        }
        return entries
    }

    private const val MAX_FILE_BYTES = HEADER_BYTES + MAX_ENTRIES.toLong() * RECORD_V2_BYTES

    /** 64 hex characters at [at], or null when the record is not whole. */
    private fun hex(bytes: ByteArray, at: Int, length: Int): String? {
        for (i in at until at + length) {
            val c = bytes[i].toInt() and 0xff
            val isHex = c in 0x30..0x39 || c in 0x61..0x66 || c in 0x41..0x46
            if (!isHex) return null
        }
        return String(bytes, at, length, Charsets.ISO_8859_1)
    }

    private fun u32(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) value = value shl 8 or (bytes[at + i].toLong() and 0xffL)
        return value
    }

    private fun u64(bytes: ByteArray, at: Int): Long = u32(bytes, at) or (u32(bytes, at + 4) shl 32)
}
