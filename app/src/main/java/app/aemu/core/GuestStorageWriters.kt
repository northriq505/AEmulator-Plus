/* AEmulator Sunset addition, 2026-10-02. GPL-3.0; see LICENSE. */
package app.aemu.core

import app.aemu.R
import android.content.Context
import android.os.Process
import android.system.Os
import java.io.File

/** A killed :vm can leave native children alive. Check only our UID;
 * unreadable same-UID process information fails closed. Caller holds storage lease. */
internal object GuestStorageWriters {
    fun requireIdle(ctx: Context) {
        val proc = File("/proc").listFiles() ?: localizedError("Cannot inspect guest processes", R.string.err_cannot_inspect_guest_processes)
        // Modified for AEmulator Plus (2026-12-09): a ROM may live in a picked folder, so its helpers'
        // command lines name that folder instead of the internal images directory.
        val roots = ArrayList<String>()
        roots += ImageStore.imagesDir(ctx).path
        roots += File(ctx.filesDir, "images").path
        ImageStore.imagesDir(ctx).listFiles()?.forEach { stub ->
            VmStorageLocation.read(stub)?.let { roots += it.path }
        }
        for (entry in proc) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == Process.myPid()) continue
            val uid = try { Os.stat(entry.path).st_uid } catch (t: Exception) {
                if (!entry.exists()) continue else throw t
            }
            if (uid != Process.myUid()) continue
            val command = try { File(entry, "cmdline").readBytes().toString(Charsets.ISO_8859_1).replace('\u0000', ' ') }
                catch (t: Exception) { if (!entry.exists()) continue else throw t }
            check(roots.none { GuestWriterPolicy.matches(command, ctx.packageName, it) }) {
                "Guest helper still running; shut down the VM first"
            }
        }
    }
}
