/* Added for AEmulator Plus, 2026-12-09: per-ROM storage location (SD card / USB / any folder) and moving an
 * installed ROM between locations. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * Where one VM's big files live.
 *
 * The registry stub always stays in internal storage (`files/images/<id>/`): `image.json`, the
 * [LOCATION_FILE] pointer and `run/` (sockets and logs). The storage directory itself — `root/`,
 * `boot.img`, partition layouts, snapshots and the other per-VM files — may be that same internal
 * directory (the default, no pointer file) or a folder the person picked on an SD card, a USB drive
 * or anywhere else. A picked folder gets an `AEmulatorPlus/<name>-<id>/` subfolder, so several ROMs
 * can share one picked folder and nothing is mixed into the person's own files.
 */
object VmStorageLocation {
    const val LOCATION_FILE = "storage-location.txt"
    const val MARKER_FILE = ".aemu-vm-id"
    const val CONTAINER_DIR = "AEmulatorPlus"

    /** Top-level names that belong to the internal stub and never move to (or from) a picked folder. */
    val STUB_NAMES = setOf("image.json", "image.json.tmp", LOCATION_FILE, "run")

    private data class Cached(val stamp: Long, val length: Long, val path: String?)
    private val cache = ConcurrentHashMap<String, Cached>()

    /** The picked storage directory recorded in [internalDir], or null for the internal default. */
    fun read(internalDir: File): File? {
        val f = File(internalDir, LOCATION_FILE)
        val stamp = if (f.isFile) f.lastModified() else -1L
        val length = if (f.isFile) f.length() else -1L
        cache[internalDir.path]?.let { if (it.stamp == stamp && it.length == length) return it.path?.let(::File) }
        val path = runCatching { f.takeIf { it.isFile }?.readText()?.trim() }
            .getOrNull()?.takeIf { it.startsWith("/") }
        cache[internalDir.path] = Cached(stamp, length, path)
        return path?.let(::File)
    }

    /** Records [storageDir] as the VM's home; null clears the pointer (back to internal). Atomic. */
    fun write(internalDir: File, storageDir: File?) {
        internalDir.mkdirs()
        val f = File(internalDir, LOCATION_FILE)
        if (storageDir == null) {
            f.delete()
        } else {
            val tmp = File(internalDir, "$LOCATION_FILE.tmp")
            tmp.writeText(storageDir.absolutePath + "\n")
            if (!tmp.renameTo(f)) {
                tmp.delete()
                throw IOException("Cannot record the VM storage location")
            }
        }
        cache.remove(internalDir.path)
    }

    /** Marks a picked storage directory as belonging to [id], so delete/move can refuse a foreign folder. */
    fun writeMarker(storageDir: File, id: String) {
        runCatching { File(storageDir, MARKER_FILE).writeText(id + "\n") }
    }

    fun markerMatches(storageDir: File, id: String): Boolean {
        val f = File(storageDir, MARKER_FILE)
        if (!f.isFile) return false
        return runCatching { f.readText().trim() == id }.getOrDefault(false)
    }

    /** A folder name that is safe on FAT/exFAT and still recognisable. */
    fun safeName(name: String, id: String): String {
        val base = name.substringBeforeLast('.', name)
            .replace(Regex("[^\\p{L}\\p{N} ._-]"), "_")
            .trim(' ', '.')
            .take(48)
            .trim(' ', '.')
            .ifBlank { "ROM" }
        return "$base-$id"
    }

    /** The storage directory created inside a picked [parent] folder for one ROM. */
    fun destinationFor(parent: File, name: String, id: String): File {
        val container = if (parent.name.equals(CONTAINER_DIR, ignoreCase = true)) parent else File(parent, CONTAINER_DIR)
        return File(container, safeName(name, id))
    }

    fun canonical(f: File): File = runCatching { f.canonicalFile }.getOrDefault(f.absoluteFile)

    /** True when [child] is [parent] itself or sits below it (canonical paths, no symlink tricks). */
    fun isSameOrInside(child: File, parent: File): Boolean {
        val c = canonical(child).path
        val p = canonical(parent).path
        return c == p || c.startsWith(p.trimEnd('/') + "/")
    }

    data class ProbeResult(val failures: List<String>) {
        val ok: Boolean get() = failures.isEmpty()
    }

    /**
     * Can this folder hold a guest tree? A portable SD card / USB drive (FAT/exFAT through Android's
     * FUSE layer) usually cannot: no symlinks, no real chmod, case-insensitive names, no sockets.
     * Importing there anyway would produce a ROM that never boots, so the folder is tested first and
     * the import/move stops with the list of what failed. Everything the probe makes is removed.
     */
    fun probe(dir: File): ProbeResult {
        val failures = ArrayList<String>()
        if (!dir.isDirectory && !dir.mkdirs()) return ProbeResult(listOf("folder cannot be created"))
        val work = File(dir, ".aemu-probe-${System.nanoTime().toString(36)}")
        try {
            if (!work.mkdirs()) return ProbeResult(listOf("folder is not writable"))

            // plain write/read
            val plain = File(work, "plain.bin")
            runCatching {
                plain.writeBytes(byteArrayOf(1, 2, 3, 4))
                check(plain.readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
            }.onFailure { failures += "write/read" }

            // symlink + readlink (the guest tree is full of them: /system/bin/sh -> mksh, ...)
            runCatching {
                Os.symlink("plain.bin", File(work, "link.bin").path)
                check(Os.readlink(File(work, "link.bin").path) == "plain.bin")
                check(File(work, "link.bin").readBytes().size == 4)
            }.onFailure { failures += "symlinks" }

            // chmod must stick, including the executable bits
            runCatching {
                Os.chmod(plain.path, 0x1ed) // 0755
                check(Os.stat(plain.path).st_mode and 0x1ff == 0x1ed)
            }.onFailure { failures += "file permissions (chmod)" }

            // case-sensitive names: the guest has both e.g. Makefile-style and lowercase names
            runCatching {
                File(work, "CaseName").writeText("upper")
                File(work, "casename").writeText("lower")
                check(File(work, "CaseName").readText() == "upper")
                check(File(work, "casename").readText() == "lower")
            }.onFailure { failures += "case-sensitive file names" }

            // rename inside the folder (atomic saves, OTA staging, ...)
            runCatching {
                check(File(work, "plain.bin").renameTo(File(work, "renamed.bin")))
                check(File(work, "renamed.bin").isFile)
            }.onFailure { failures += "rename" }

            // hard links (guest package manager and toolbox rely on them)
            runCatching {
                Os.link(File(work, "renamed.bin").path, File(work, "hard.bin").path)
                check(File(work, "hard.bin").readBytes().size == 4)
            }.onFailure { failures += "hard links" }

            // a unix socket inside the tree (root/dev/socket/*): the path must stay short
            runCatching {
                val sock = File(work, "s.sock")
                val server = LocalSocket()
                server.bind(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                server.close()
                sock.delete()
            }.onFailure { failures += "unix sockets" }
        } finally {
            ImageStore.wipe(work)
        }
        return ProbeResult(failures.distinct())
    }

    data class TreeStats(val files: Long, val bytes: Long, val links: Long, val dirs: Long)

    /** Counts what [copyTree] would copy; symlinks are counted, never followed. */
    fun treeStats(src: File, excludeTop: Set<String> = emptySet()): TreeStats {
        var files = 0L; var bytes = 0L; var links = 0L; var dirs = 0L
        fun walk(f: File, top: Boolean) {
            if (top && f.name in excludeTop) return
            when {
                Files.isSymbolicLink(f.toPath()) -> links++
                f.isDirectory -> { dirs++; f.listFiles()?.forEach { walk(it, false) } }
                f.isFile -> { files++; bytes += f.length() }
                // sockets/FIFOs/devices are runtime leftovers; they are not copied
            }
        }
        src.listFiles()?.forEach { walk(it, true) }
        return TreeStats(files, bytes, links, dirs)
    }

    /**
     * Copies the contents of [src] into [dst] (created if needed), preserving symlinks as symlinks
     * and permission bits as far as the destination allows. Special files (sockets, FIFOs) are
     * skipped. [progress] receives copied bytes. Throws on the first real failure; the caller owns
     * removing a half-copied [dst].
     */
    fun copyTree(
        src: File,
        dst: File,
        excludeTop: Set<String> = emptySet(),
        cancelled: () -> Boolean = { false },
        progress: (Long) -> Unit = {},
    ): TreeStats {
        var files = 0L; var bytes = 0L; var links = 0L; var dirs = 0L
        fun copyOne(a: File, b: File) {
            if (cancelled()) throw IOException("cancelled")
            when {
                Files.isSymbolicLink(a.toPath()) -> {
                    val target = Files.readSymbolicLink(a.toPath()).toString()
                    b.parentFile?.mkdirs()
                    if (b.exists() || Files.isSymbolicLink(b.toPath())) ImageStore.wipe(b)
                    runCatching { Os.symlink(target, b.path) }
                        .getOrElse { Files.createSymbolicLink(b.toPath(), java.nio.file.Paths.get(target)) }
                    links++
                }
                a.isDirectory -> {
                    if (!b.isDirectory && !b.mkdirs() && !b.isDirectory) throw IOException("Cannot create folder ${b.path}")
                    dirs++
                    a.listFiles()?.sortedBy { it.name }?.forEach { copyOne(it, File(b, it.name)) }
                    copyMode(a, b)
                }
                a.isFile -> {
                    b.parentFile?.mkdirs()
                    a.inputStream().use { input ->
                        b.outputStream().use { output ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                if (cancelled()) throw IOException("cancelled")
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                bytes += n
                                progress(bytes)
                            }
                        }
                    }
                    runCatching { b.setLastModified(a.lastModified()) }
                    copyMode(a, b)
                    files++
                }
                else -> Unit // socket/FIFO/device leftover: not part of the ROM
            }
        }
        if (!dst.isDirectory && !dst.mkdirs() && !dst.isDirectory) throw IOException("Cannot create folder ${dst.path}")
        src.listFiles()?.sortedBy { it.name }?.forEach { child ->
            if (child.name !in excludeTop) copyOne(child, File(dst, child.name))
        }
        return TreeStats(files, bytes, links, dirs)
    }

    private fun copyMode(a: File, b: File) {
        val mode = runCatching { Os.lstat(a.path).st_mode and 0xfff }.getOrNull() ?: return
        runCatching { Os.chmod(b.path, mode) }
    }
}
