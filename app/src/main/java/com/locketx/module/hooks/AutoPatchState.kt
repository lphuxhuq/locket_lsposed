package com.locketx.module.hooks

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Tracks the Hermes sources seen by the loader, per bundle.
 *
 * Android replaces and restarts an installed package during an APK update. On the first
 * bundle load after that restart, a new Hermes source hash is remembered here, and only
 * LocketX-owned caches that no remembered source will ever ask for again are removed. The
 * new bundle is then discovered and patched by name; no app version code or byte offset
 * participates in the decision.
 *
 * ## Why a set and not one hash
 *
 * An app may load more than one bundle (a secondary/localised asset, a feature bundle).
 * Remembering a single hash made those two files delete each other's cache on every
 * launch: the ~10 MB read, the SHA-1 pass and the 58k-function walk then ran on every
 * start, and the cache never converged. The state therefore keeps up to [MAX_ENTRIES]
 * `(schema, hash)` pairs, most recently seen first, and prunes only caches that are in
 * none of them. A schema bump still invalidates the whole previous generation, because
 * files written by an older patch set must never be reused.
 */
internal object AutoPatchState {
    data class Observation(
        val sourceHash: String,
        val initialized: Boolean,
        val changed: Boolean,
        val previousHash: String?,
        val removedFiles: Int,
    )

    private const val STATE_FILE = ".lx_gold_auto_patch"

    /** First line of the state file. Anything else is treated as unreadable and rebuilt. */
    private const val MAGIC = "#locketx-auto-patch/1"

    /**
     * How many distinct sources the state remembers. Locket loads one bundle today; the
     * headroom is what keeps a second one from evicting the first every launch, and the
     * cap is what keeps a build-time hash churn from growing this file without bound.
     */
    private const val MAX_ENTRIES = 4

    private data class Entry(val schema: String, val hash: String)

    @Synchronized
    fun observe(
        directory: File,
        cachePrefix: String,
        schema: String,
        sourceHead: ByteArray,
    ): Observation {
        val sourceHash = requireNotNull(HermesBundle.sourceHashHex(sourceHead)) {
            "Unsupported Hermes bundle header"
        }
        check(directory.isDirectory || directory.mkdirs()) { "Cache directory unavailable" }

        val stateFile = File(directory, STATE_FILE)
        val remembered = read(stateFile)?.toMutableList() ?: mutableListOf()
        val before = remembered.toList()
        val current = Entry(schema, sourceHash)
        val known = remembered.isNotEmpty()
        val isNew = remembered.none { it == current }
        val previousHash = remembered.firstOrNull { it.schema == schema }?.hash

        if (isNew) {
            // A new patch set cannot reuse anything the old one wrote, so the whole
            // previous generation goes; within one schema only the LRU tail is evicted.
            remembered.removeAll { it.schema != schema }
        }
        remembered.removeAll { it == current }
        remembered.add(0, current)
        while (remembered.size > MAX_ENTRIES) remembered.removeAt(remembered.size - 1)
        if (remembered != before) publish(stateFile, remembered)

        // Only caches some remembered source can still ask for are kept. Entries are
        // `prefix + hash + "_" + schema`, so the stem prefix is unambiguous.
        val keep = remembered.map { "$cachePrefix${it.hash}_${it.schema}" }
        var removed = 0
        directory.listFiles()?.forEach { file ->
            val owned = file.name.startsWith(cachePrefix) &&
                (file.name.endsWith(".bundle") || file.name.endsWith(".tmp"))
            if (owned && keep.none { file.name.startsWith(it) } && file.delete()) removed++
        }

        return Observation(
            sourceHash = sourceHash,
            initialized = !known,
            changed = isNew && known,
            previousHash = previousHash,
            removedFiles = removed,
        )
    }

    private fun read(file: File): List<Entry>? = try {
        val lines = file.readLines(Charsets.US_ASCII)
        if (lines.firstOrNull() != MAGIC) null
        else lines.drop(1)
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size != 2) return@mapNotNull null
                val (schema, hash) = parts
                if (schema.isBlank() || schema.contains('\t')) return@mapNotNull null
                if (hash.length != 40 || hash.any { it !in "0123456789abcdef" }) return@mapNotNull null
                Entry(schema, hash)
            }
            .take(MAX_ENTRIES)
            .ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    private fun publish(file: File, entries: List<Entry>) {
        val temporary = File.createTempFile("$STATE_FILE-", ".tmp", file.parentFile)
        try {
            FileOutputStream(temporary).use { stream ->
                val text = buildString {
                    append(MAGIC).append('\n')
                    for (entry in entries) append(entry.schema).append('\t').append(entry.hash).append('\n')
                }
                stream.write(text.toByteArray(Charsets.US_ASCII))
                stream.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }
}
