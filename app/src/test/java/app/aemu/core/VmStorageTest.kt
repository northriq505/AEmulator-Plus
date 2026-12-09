/* Added for AEmulator Plus, 2026-12-09: per-ROM storage location. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class VmStorageTest {
    private fun fixture(action: (File) -> Unit) {
        val dir = Files.createTempDirectory("vm-storage").toFile()
        try { action(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun registryPointerRoundTripsAndClears() = fixture { base ->
        val stub = File(base, "images/abc123").apply { mkdirs() }
        val external = File(base, "sd/AEmulatorPlus/ROM-abc123")
        assertNull(VmStorageLocation.read(stub))
        VmStorageLocation.write(stub, external)
        assertEquals(external.path, VmStorageLocation.read(stub)?.path)
        VmStorageLocation.write(stub, null)
        assertNull(VmStorageLocation.read(stub))
        // a relative or corrupt pointer is ignored, never followed
        File(stub, VmStorageLocation.LOCATION_FILE).writeText("../elsewhere\n")
        assertNull(VmStorageLocation.read(stub))
    }

    @Test fun destinationIsAContainerSubfolderWithSafeName() = fixture { base ->
        val dest = VmStorageLocation.destinationFor(base, "Pixel: ROM/2?.zip", "abc123")
        assertEquals(File(base, "AEmulatorPlus/Pixel_ ROM_2_-abc123").path, dest.path)
        // picking the container itself does not nest it again
        val again = VmStorageLocation.destinationFor(File(base, "AEmulatorPlus"), "ROM", "abc123")
        assertEquals(File(base, "AEmulatorPlus/ROM-abc123").path, again.path)
        assertEquals("ROM-abc123", VmStorageLocation.safeName("...", "abc123"))
    }

    @Test fun containmentChecks() = fixture { base ->
        val rom = File(base, "AEmulatorPlus/ROM-abc123").apply { mkdirs() }
        assertTrue(VmStorageLocation.isSameOrInside(rom, rom))
        assertTrue(VmStorageLocation.isSameOrInside(File(rom, "root/system"), rom))
        assertFalse(VmStorageLocation.isSameOrInside(base, rom))
        assertFalse(VmStorageLocation.isSameOrInside(File(base, "AEmulatorPlus/ROM2-abc123"), rom))
    }

    @Test fun copyTreePreservesSymlinksAndSkipsStub() = fixture { base ->
        val src = File(base, "src").apply { mkdirs() }
        File(src, "root/system/bin").mkdirs()
        File(src, "root/system/bin/mksh").writeText("shell")
        Files.createSymbolicLink(File(src, "root/system/bin/sh").toPath(),
            java.nio.file.Paths.get("mksh"))
        File(src, "boot.img").writeBytes(ByteArray(100))
        File(src, "image.json").writeText("{}")
        File(src, "run").mkdirs(); File(src, "run/binder.sock").writeText("stale")

        val stats = VmStorageLocation.treeStats(src, VmStorageLocation.STUB_NAMES)
        assertEquals(2, stats.files)
        assertEquals(105, stats.bytes)
        assertEquals(1, stats.links)

        val dst = File(base, "dst")
        var progress = 0L
        val copied = VmStorageLocation.copyTree(src, dst, VmStorageLocation.STUB_NAMES) { progress = it }
        assertEquals(stats.files, copied.files)
        assertEquals(stats.bytes, copied.bytes)
        assertEquals(stats.links, copied.links)
        assertEquals(stats.bytes, progress)
        assertEquals("shell", File(dst, "root/system/bin/sh").readText())
        assertTrue(Files.isSymbolicLink(File(dst, "root/system/bin/sh").toPath()))
        assertEquals("mksh", Files.readSymbolicLink(File(dst, "root/system/bin/sh").toPath()).toString())
        assertFalse(File(dst, "image.json").exists())
        assertFalse(File(dst, "run").exists())
    }

    @Test fun copyTreeHonoursCancellation() = fixture { base ->
        val src = File(base, "src").apply { mkdirs() }
        File(src, "big.bin").writeBytes(ByteArray(10_000))
        assertTrue(runCatching {
            VmStorageLocation.copyTree(src, File(base, "dst"), cancelled = { true })
        }.isFailure)
    }

    @Test fun markerMatchesOnlyItsOwnVm() = fixture { base ->
        VmStorageLocation.writeMarker(base, "abc123")
        assertTrue(VmStorageLocation.markerMatches(base, "abc123"))
        assertFalse(VmStorageLocation.markerMatches(base, "xyz789"))
    }
}
