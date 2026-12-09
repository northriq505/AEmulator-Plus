package app.aemu.core

import app.aemu.R
import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File

/**
 * Расположение файлов одного образа.
 *
 * Modified for AEmulator Plus (2026-12-09): the big files may live in a folder the person picked
 * (SD card / USB / anywhere) — see [VmStorageLocation]. The registry stub ([internalDir]: image.json,
 * the location pointer and run/ with the host sockets and logs) always stays in internal storage, so
 * the library still lists the ROM when the card is out. [dir] is the storage directory, wherever it is.
 */
class VmPaths(val ctx: Context, val id: String) {
    val internalDir: File = File(ImageStore.imagesDir(ctx), id)
    val dir: File = VmStorageLocation.read(internalDir) ?: internalDir
    val isExternal: Boolean get() = VmStorageLocation.canonical(dir) != VmStorageLocation.canonical(internalDir)
    /** the picked folder is there and holds a guest tree (false: card out, folder deleted, ...) */
    val storageAvailable: Boolean get() = dir.isDirectory && File(dir, "root").isDirectory
    /** дерево гостя: сюда смотрит qemu через -L */
    val root: File = File(dir, "root")
    /** рабочий каталог: сокеты хоста, журналы, копии свойств (always internal) */
    val bin: File = File(internalDir, "run")
    val meta: File = File(internalDir, "image.json")
    val props: File get() = File(root, "dev/__properties__")
    val propsTemplate: File get() = File(dir, "props.base")
    val fb: File get() = File(root, "dev/graphics/fb0")
    val binderSock: File get() = File(bin, "binder.sock")
    // Added for AEmulator Plus (2026-11-28): the emulated TUN hub (native/tund). A per-VM setting (VmSettings.vpn, on by default);
    // while a VPN app's tunnel is up it changes how every guest connection leaves (docs/emulated-vpn.md).
    val tundSock: File get() = File(bin, "tund.sock")
    val tundBin: File get() = nativeBin("libtund64.so")
    /** this build has the hub (whether the VM uses it is the VM's setting, [VmSettings.vpn]) */
    val tunActive: Boolean get() = tundBin.isFile
    /** raised by tund while a tunnel with an address is up: the runner redirects the guest's connections only then */
    val tundFlag: File get() = File(bin, "tund.capture")
    /** "<connection door port> <DNS door port>", written by tund once it is ready */
    val tundPorts: File get() = File(bin, "tund.ports")
    /** optional: guest uids (comma separated) whose sockets are never captured, for a VPN app whose own connections loop back into its tunnel */
    val tunExempt: File get() = File(bin, "tun.exempt")
    /** optional: the resolver DNS queries go to through the tunnel (one IPv4 address); default 1.1.1.1 */
    val tunDns: File get() = File(bin, "tun.dns")
    /** optional: the IPv6 resolver for a tunnel that has only an IPv6 address (one IPv6 literal); default 2606:4700:4700::1111 */
    val tunDns6: File get() = File(bin, "tun.dns6")

    /**
     * The guest runner's environment for the emulated VPN, or null when it is not to be on: the hub must be up and the HTTP debugger
     * off (both use the runner's connect() redirect, AEMU64_NETDBG / AEMU64_NETDNS). Null leaves /dev/net/tun absent and every
     * connection direct, as before: a half-working VPN is worse than none.
     */
    fun tunEnv(debuggerOn: Boolean): Map<String, String>? {
        if (!tunActive || debuggerOn || !tundSock.exists()) return null
        val p = runCatching { tundPorts.readText().trim().split(" ").map { it.toInt() } }.getOrNull()
            ?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 } ?: return null
        val m = linkedMapOf(
            "AEMU64_TUND" to tundSock.absolutePath, "AEMU64_TUNFLAG" to tundFlag.absolutePath,
            "AEMU64_NETDBG" to p[0].toString(), "AEMU64_NETDNS" to p[1].toString(),
        )
        val ex = runCatching { tunExempt.readText().filter { it.isDigit() || it == ',' }.take(70) }.getOrDefault("")
        if (ex.isNotEmpty()) m["AEMU64_TUNEXEMPT"] = ex
        return m
    }
    val hwbinderSock: File get() = File(bin, "hwbinder.sock")
    val vndbinderSock: File get() = File(bin, "vndbinder.sock")
    val inputSock: File get() = File(bin, "input.sock")
    val frameSock: File get() = File(bin, "frame.sock")
    val glSock: File get() = File(root, "dev/socket/gl")
    val creds: File get() = File(bin, "creds")
    val owners: File get() = File(root, "dhd.owners")
    val snapshots: File get() = File(dir, "snapshots")
    fun socket(name: String) = File(root, "dev/socket/$name")
    fun log(name: String) = File(bin, "$name.log")

    fun nativeBin(name: String): File = File(ctx.applicationInfo.nativeLibraryDir, name)
}

object ImageStore {
    // Modified for AEmulator Plus (2026-11-04): the canonical path. ctx.filesDir is /data/user/0/<pkg>/files, but the kernel
    // reports an open descriptor's target (readlink /proc/self/fd/N) as the real /data/data/<pkg>/files/... path. The guest
    // runner (run64) shows the guest only descriptors whose target is under AEMU64_ROOT and turns every other one into
    // /dev/null, so with the symlinked root every library the linker had opened looked like /dev/null: "library
    // libbase.so (/dev/null) is not accessible for the namespace", and every service exited with code 1.
    fun imagesDir(ctx: Context): File = File(ctx.filesDir.canonicalFile, "images").apply { mkdirs() }

    fun list(ctx: Context): List<GuestImage> =
        imagesDir(ctx).listFiles()?.mapNotNull { d ->
            val f = File(d, "image.json")
            if (!f.isFile) null else runCatching { GuestImage.fromJson(JSONObject(f.readText())) }.getOrNull()
        }?.sortedByDescending { it.createdAt } ?: emptyList()

    fun get(ctx: Context, id: String): GuestImage? {
        val f = VmPaths(ctx, id).meta
        return if (f.isFile) runCatching { GuestImage.fromJson(JSONObject(f.readText())) }.getOrNull() else null
    }

    @Synchronized fun save(ctx: Context, img: GuestImage) {
        val p = VmPaths(ctx, img.id)
        // only the internal stub: saving settings must not recreate a picked folder whose card is out
        p.internalDir.mkdirs()
        val tmp = File(p.internalDir, "image.json.tmp")
        tmp.writeText(img.toJson().toString(2))
        check(tmp.renameTo(p.meta)) { "Cannot save VM metadata" }
    }

    /**
     * Points a fresh VM [id] at a storage folder inside the picked [parent] (see [VmStorageLocation]),
     * after probing that the folder can hold a guest tree. Returns the storage directory. The caller
     * imports into it; on failure it deletes the VM, which removes both folders.
     */
    fun prepareExternal(ctx: Context, id: String, name: String, parent: File): File {
        if (!parent.isDirectory) localizedError(
            "The chosen folder is not available: ${parent.path}", R.string.err_storage_unavailable, parent.path)
        val probe = VmStorageLocation.probe(parent)
        if (!probe.ok) localizedError(
            "This folder cannot hold a ROM (no ${probe.failures.joinToString(", ")}). " +
                "A portable SD card or USB drive usually cannot; pick internal storage or another folder.",
            R.string.err_storage_probe, probe.failures.joinToString(", "))
        val dest = VmStorageLocation.destinationFor(parent, name, id)
        if (dest.exists()) localizedError(
            "The destination folder already exists: ${dest.path}", R.string.err_storage_destination_exists, dest.path)
        if (!dest.mkdirs() && !dest.isDirectory) localizedError(
            "Cannot create the ROM folder: ${dest.path}", R.string.err_storage_unavailable, dest.path)
        val stub = File(imagesDir(ctx), id).apply { mkdirs() }
        VmStorageLocation.write(stub, dest)
        VmStorageLocation.writeMarker(dest, id)
        return dest
    }

    @Synchronized internal fun update(ctx: Context, id: String, change: (GuestImage) -> GuestImage): GuestImage? =
        get(ctx, id)?.let { change(it).also { updated -> save(ctx, updated) } }

    fun newId(ctx: Context): String {
        val abc = "abcdefghijkmnpqrstuvwxyz23456789"
        while (true) {
            val id = (1..6).map { abc.random() }.joinToString("")
            if (!File(imagesDir(ctx), id).exists()) return id
        }
    }

    /** Удаляет каталог образа, не проходя по символьным ссылкам наружу. */
    fun delete(ctx: Context, id: String) {
        val p = VmPaths(ctx, id)
        if (p.isExternal) {
            // only wipe a picked folder that is really this VM's (marker), never a foreign folder a
            // stale pointer might name; a missing card simply leaves nothing to wipe
            if (VmStorageLocation.markerMatches(p.dir, id) ||
                (File(p.dir, "root").isDirectory && p.dir.name.endsWith("-$id"))) wipe(p.dir)
        }
        wipe(p.internalDir)
        CameraEmuStore.deleteFiles(ctx.filesDir, id)   // the camera manager's routes and imported pictures and videos
    }

    /**
     * New container of [src]'s firmware: a full own copy of the root including /system (flashing in one container
     * never touches another), a fresh /data (factory reset: apps, settings and accounts start empty; dalvik-cache is kept
     * so the first boot is quick) or a full copy of it, its own memory-card folder and settings.
     */
    fun clone(ctx: Context, src: GuestImage, name: String, copyData: Boolean, customSettings: VmSettings? = null, cancelled: () -> Boolean = { false }, progress: (String) -> Unit): GuestImage {
        val from = VmPaths(ctx, src.id)
        if (!from.storageAvailable) localizedError(
            "The ROM folder is not available: ${from.dir.path}", R.string.err_storage_unavailable, from.dir.path)
        val need = du(from.root) + du(File(from.root, "system").canonicalFile).takeIf { File(from.root, "system").canonicalPath != File(from.root, "system").path } .let { it ?: 0 }
        // a container of an external ROM is made next to it (same picked folder); it can be moved later
        val parent = if (from.isExternal) from.dir.parentFile?.parentFile else null
        val free = (parent ?: imagesDir(ctx)).usableSpace
        if (need + (200L shl 20) > free) localizedError("not enough space: need ${need shr 20} MB, free ${free shr 20} MB", R.string.err_not_enough_space_need_mb_free, need shr 20, free shr 20)
        val id = newId(ctx)
        if (parent != null) prepareExternal(ctx, id, name, parent)
        val to = VmPaths(ctx, id)
        try {
            to.root.mkdirs()
            val skipData = setOf("data", "system", "user", "property", "anr", "tombstones", "backup", "misc/wifi", "misc/keystore",
                "local/tmp", "app", "app-private", "app-asec")
            fun copy(a: File, b: File, rel: String) {
                if (cancelled()) error("cancelled")
                val st = runCatching { Os.lstat(a.path) }.getOrNull() ?: return
                when {
                    android.system.OsConstants.S_ISLNK(st.st_mode) -> runCatching { Os.symlink(Os.readlink(a.path), b.path) }
                    android.system.OsConstants.S_ISDIR(st.st_mode) -> {
                        b.mkdirs()
                        for (c in a.list().orEmpty()) {
                            val r = if (rel.isEmpty()) c else "$rel/$c"
                            if (rel.isEmpty() && (c == "dev" || c == "proc")) continue
                            if (rel.isEmpty() && c == "system") progress("system")
                            if (!copyData && r.startsWith("data/") && r.removePrefix("data/") in skipData) { File(b, c).mkdirs(); continue }
                            if (rel.isEmpty() && c == "data") progress("data")
                            copy(File(a, c), File(b, c), r)
                        }
                    }
                    android.system.OsConstants.S_ISREG(st.st_mode) -> {
                        a.inputStream().use { i -> b.outputStream().use { i.copyTo(it, 1 shl 16) } }
                        runCatching { Os.chmod(b.path, st.st_mode and 0xfff) }
                    }
                }
            }
            progress("root")
            // an older container's /system may be a link to its original: copy what it points to
            val sys = File(from.root, "system").canonicalFile
            copy(from.root, to.root, "")
            if (runCatching { android.system.OsConstants.S_ISLNK(Os.lstat(File(to.root, "system").path).st_mode) }.getOrDefault(false)) {
                File(to.root, "system").delete(); copy(sys, File(to.root, "system"), "system")
            }
            File(to.root, "dev").mkdirs()
            // ownership table is keyed by inode: the fresh copy gets its own on first boot
            if (!copyData) { File(to.root, "dhd.owners").delete(); File(to.root, "dhd.owners.seeded").delete() }
            (listOf("props.base", "system.base.img", SquashLayout.NAME) + SystemLayout.ALL_NAMES).forEach { n -> File(from.dir, n).takeIf { it.isFile }?.copyTo(File(to.dir, n), true) }
            val img = src.copy(id = id, name = name, baseId = src.baseId.ifEmpty { src.id },
                settings = customSettings ?: src.settings,
                createdAt = System.currentTimeMillis(),
                lastBootMs = 0, bootCount = 0, sizeBytes = du(to.dir))
            save(ctx, img)
            return img
        } catch (t: Throwable) {
            delete(ctx, id)
            throw t
        }
    }

    /**
     * Moves an installed ROM to another place: [destinationParent] is a folder the person picked (the
     * ROM lands in `AEmulatorPlus/<name>-<id>/` inside it), or null for internal storage.
     *
     * The copy goes to a staging folder first and is verified by file/byte/link counts; the registry
     * pointer is switched only once the copy is complete, and the old folder is removed last. Any
     * failure before the switch leaves the ROM exactly where it was. Refuses while any VM is running
     * (the storage lease), when the destination cannot hold a guest tree ([VmStorageLocation.probe]),
     * and when source and destination contain each other.
     */
    fun move(
        ctx: Context,
        img: GuestImage,
        destinationParent: File?,
        cancelled: () -> Boolean = { false },
        progress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): GuestImage {
        VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            val from = VmPaths(ctx, img.id)
            if (!from.storageAvailable) localizedError(
                "The ROM folder is not available: ${from.dir.path}", R.string.err_storage_unavailable, from.dir.path)
            val toInternal = destinationParent == null
            val finalDir = if (toInternal) from.internalDir
                else VmStorageLocation.destinationFor(destinationParent!!, img.name, img.id)
            if (VmStorageLocation.canonical(finalDir) == VmStorageLocation.canonical(from.dir)) return img
            if (!toInternal) {
                if (!destinationParent!!.isDirectory) localizedError(
                    "The chosen folder is not available: ${destinationParent.path}",
                    R.string.err_storage_unavailable, destinationParent.path)
                if (VmStorageLocation.isSameOrInside(finalDir, from.dir) ||
                    VmStorageLocation.isSameOrInside(from.dir, finalDir)) localizedError(
                    "The destination is inside the ROM folder (or the other way round): ${finalDir.path}",
                    R.string.err_storage_destination_exists, finalDir.path)
                if (finalDir.exists()) localizedError(
                    "The destination folder already exists: ${finalDir.path}",
                    R.string.err_storage_destination_exists, finalDir.path)
                val probe = VmStorageLocation.probe(destinationParent)
                if (!probe.ok) localizedError(
                    "This folder cannot hold a ROM (no ${probe.failures.joinToString(", ")}). " +
                        "A portable SD card or USB drive usually cannot; pick internal storage or another folder.",
                    R.string.err_storage_probe, probe.failures.joinToString(", "))
            }
            val exclude = if (from.isExternal) emptySet() else VmStorageLocation.STUB_NAMES
            val stats = VmStorageLocation.treeStats(from.dir, exclude)
            val free = (if (toInternal) imagesDir(ctx) else destinationParent!!).usableSpace
            if (stats.bytes + (200L shl 20) > free) localizedError(
                "not enough space: need ${stats.bytes shr 20} MB, free ${free shr 20} MB",
                R.string.err_not_enough_space_need_mb_free, stats.bytes shr 20, free shr 20)
            if (toInternal) {
                // the stub must not already hold a second copy of anything that is coming back
                val clash = from.dir.listFiles().orEmpty()
                    .map { it.name }.filter { it !in VmStorageLocation.STUB_NAMES }
                    .firstOrNull { File(from.internalDir, it).exists() }
                if (clash != null) localizedError(
                    "The destination folder already exists: ${File(from.internalDir, clash).path}",
                    R.string.err_storage_destination_exists, File(from.internalDir, clash).path)
            }

            val stagingParent = if (toInternal) imagesDir(ctx) else finalDir.parentFile!!
            stagingParent.mkdirs()
            val staging = File(stagingParent, ".aemu-move-${img.id}-${System.nanoTime().toString(36)}")
            try {
                val copied = VmStorageLocation.copyTree(from.dir, staging, exclude, cancelled) { progress(it, stats.bytes) }
                if (copied.files != stats.files || copied.bytes != stats.bytes || copied.links != stats.links)
                    throw java.io.IOException(
                        "Move verification failed: copied ${copied.files} files/${copied.bytes} bytes/${copied.links} links, " +
                            "expected ${stats.files}/${stats.bytes}/${stats.links}")
                if (cancelled()) throw java.io.IOException("cancelled")
                if (toInternal) {
                    val moved = ArrayList<File>()
                    try {
                        staging.listFiles().orEmpty().forEach { child ->
                            val target = File(from.internalDir, child.name)
                            if (!child.renameTo(target))
                                throw java.io.IOException("Cannot move ${child.name} into internal storage")
                            moved += target
                        }
                        VmStorageLocation.write(from.internalDir, null)
                    } catch (t: Throwable) {
                        moved.forEach { wipe(it) }
                        runCatching { VmStorageLocation.write(from.internalDir, from.dir) }
                        throw t
                    }
                } else {
                    finalDir.parentFile?.mkdirs()
                    if (!staging.renameTo(finalDir)) {
                        // staging and final share a parent, so this is a plain rename; if the filesystem
                        // still refuses, copy once more rather than leaving a half-moved ROM
                        VmStorageLocation.copyTree(staging, finalDir, cancelled = cancelled)
                    }
                    VmStorageLocation.writeMarker(finalDir, img.id)
                    try {
                        VmStorageLocation.write(from.internalDir, finalDir)
                    } catch (t: Throwable) {
                        wipe(finalDir)
                        throw t
                    }
                }
            } finally {
                if (staging.exists()) wipe(staging)
            }
            // switched: the old folder goes last; a failure here leaves a spare copy, not a broken ROM
            if (from.isExternal) {
                if (VmStorageLocation.markerMatches(from.dir, img.id) ||
                    (File(from.dir, "root").isDirectory && from.dir.name.endsWith("-${img.id}"))) wipe(from.dir)
            } else {
                from.dir.listFiles().orEmpty()
                    .filter { it.name !in VmStorageLocation.STUB_NAMES }
                    .forEach { wipe(it) }
            }
            val updated = img.copy(sizeBytes = du(finalDir))
            save(ctx, updated)
            progress(stats.bytes, stats.bytes)
            return updated
        }
    }

    /**
     * Factory reset without a recovery: the user's part of /data (apps, settings, accounts) and /cache are emptied,
     * the rest of /data (dalvik-cache, what the import prepared) stays, like in a fresh container.
     */
    fun resetData(ctx: Context, id: String) {
        val root = VmPaths(ctx, id).root
        for (n in RESET_DIRS) {
            val d = File(root, "data/$n")
            if (!d.exists()) continue
            d.listFiles()?.forEach { wipe(it) }
        }
        File(root, "cache").listFiles()?.forEach { wipe(it) }
        get(ctx, id)?.let { save(ctx, it.copy(sizeBytes = du(VmPaths(ctx, id).dir))) }
    }

    private val RESET_DIRS = listOf("data", "system", "user", "property", "anr", "tombstones", "backup", "misc/wifi",
        "misc/keystore", "local/tmp", "app", "app-private", "app-asec", "media", "user_de", "system_de", "system_ce", "misc_de", "misc_ce")

    fun wipe(f: File) {
        val isLink = runCatching { android.system.OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)
        if (!isLink && f.isDirectory) { f.setWritable(true, true); f.listFiles()?.forEach { wipe(it) } }
        f.delete()
    }

    fun du(f: File): Long {
        var n = 0L
        val st = ArrayDeque<File>().apply { add(f) }
        while (st.isNotEmpty()) {
            val x = st.removeLast()
            val isLink = runCatching { android.system.OsConstants.S_ISLNK(Os.lstat(x.path).st_mode) }.getOrDefault(false)
            if (isLink) continue
            if (x.isDirectory) x.listFiles()?.forEach { st.add(it) } else n += x.length()
        }
        return n
    }
}
