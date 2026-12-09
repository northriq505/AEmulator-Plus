/* Modified for AEmulator Sunset, 2026-10-03: preserve restored VM settings.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import app.aemu.core.userMessage
import app.aemu.R
import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.aemu.core.GuestImage
import app.aemu.core.ImageStore
import app.aemu.core.VmPaths
import java.io.File
import app.aemu.core.VmSettings
import app.aemu.core.WifiEmu
import app.aemu.importer.Importer
import app.aemu.importer.PartitionChooser
import app.aemu.importer.PartitionPrompt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ImportState(
    val active: Boolean = false,
    val file: String = "",
    val step: String = "",
    val progress: Float = -1f,
    val log: List<String> = emptyList(),
    val error: String? = null,
    val done: GuestImage? = null,
    /** Several images of one partition were found: the import waits for [LibraryModel.answerChoice]. */
    val choice: PartitionPrompt? = null,
)

class LibraryModel(app: Application) : AndroidViewModel(app) {
    private val _images = MutableStateFlow<List<GuestImage>>(emptyList())
    val images: StateFlow<List<GuestImage>> = _images
    private val _import = MutableStateFlow(ImportState())
    val import: StateFlow<ImportState> = _import
    private var importer: Importer? = null
    /** The question the import thread is waiting on, if any (see [ask]). */
    @Volatile private var pendingChoice: java.util.concurrent.CompletableFuture<Int>? = null
    /** The application context does not know the language picked in the app; this one does. */
    private val lctx: android.content.Context get() = app.aemu.AppPrefs.wrap(getApplication())

    private fun failureText(t: Throwable): String =
        if (t.message == "cancelled") lctx.getString(R.string.import_cancelled) else t.userMessage(lctx)

    @Volatile private var cloneCancelled = false
    @Volatile private var moveCancelled = false

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _images.value = withContext(Dispatchers.IO) { ImageStore.list(getApplication()) }
        }
    }

    /** [deleteWhenDone]: the file is a temporary download; it is removed once it was imported. */
    fun import(uri: Uri, deleteWhenDone: Boolean = false): Unit = import(listOf(uri), deleteWhenDone)

    /** Several files make ONE machine: a system image together with its boot image, say.
     * [destinationParent]: a folder the person picked for this ROM, or null for internal storage. */
    fun import(uris: List<Uri>, deleteWhenDone: Boolean = false, destinationParent: File? = null) {
        if (uris.isEmpty() || _import.value.active) return
        val ctx = getApplication<Application>()
        val names = uris.map { displayName(it) }
        _import.value = ImportState(active = true, file = names.joinToString(", "), step = lctx.getString(R.string.import_start))
        viewModelScope.launch(Dispatchers.IO) {
            val log = ArrayList<String>()
            val imp = Importer(ctx,
                onProgress = { step, p -> _import.value = _import.value.copy(step = step, progress = if (p >= 0) p else _import.value.progress.takeIf { it >= 0 } ?: -1f) },
                log = { s -> log.add(s); _import.value = _import.value.copy(log = log.takeLast(50)) },
                destinationParent = destinationParent)
            imp.chooser = PartitionChooser { prompt -> ask(prompt) }
            importer = imp
            try {
                // умолчания из настроек приложения поверх того, что подобрал анализатор (экран, частоты)
                val raw = imp.importAll(uris.zip(names) { u, n -> Importer.Source(u, n) })
                val d = app.aemu.AppPrefs.defaults(ctx)
                // A VM archive already contains the user's complete settings.
                val img = if (names.any { it.endsWith(".aessvm", true) }) raw else raw.copy(settings = raw.settings.copy(gpu = d.gpu, jit = d.jit && !(raw.arch.foreign.let { it && raw.arch != app.aemu.core.GuestArch.ARM }), netProxy = d.netProxy,
                    showNavBar = d.showNavBar, navButtons = d.navButtons, trackball = d.trackball,
                    trackballDpad = d.trackballDpad, trackballStepDp = d.trackballStepDp,
                    mouse = d.mouse, keyboard = d.keyboard, keypad = d.keypad, spen = d.spen,
                    keepScreenOn = d.keepScreenOn, showLed = d.showLed))
                if (img != raw) ImageStore.save(ctx, img)
                _import.value = _import.value.copy(active = false, done = img, step = lctx.getString(R.string.import_ready), progress = 1f)
                if (deleteWhenDone) uris.forEach { u -> if (u.scheme == "file") u.path?.let { java.io.File(it).delete() } }
            } catch (t: Throwable) {
                _import.value = _import.value.copy(active = false, error = failureText(t))
            } finally {
                importer = null
                refresh()
            }
        }
    }

    private fun displayName(uri: Uri): String {
        if (uri.scheme == "file") uri.path?.let { return java.io.File(it).name }
        val ctx = getApplication<Application>()
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: lctx.getString(R.string.import_default_name)
    }

    fun clone(src: GuestImage, name: String, copyData: Boolean, customSettings: app.aemu.core.VmSettings? = null) {
        if (_import.value.active) return
        val ctx = getApplication<Application>()
        cloneCancelled = false
        _import.value = ImportState(active = true, file = name, step = lctx.getString(R.string.import_copying))
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val img = ImageStore.clone(ctx, src, name, copyData, customSettings, { cloneCancelled }) { s -> _import.value = _import.value.copy(step = lctx.getString(R.string.import_copying_x, s)) }
                _import.value = _import.value.copy(active = false, done = img, step = lctx.getString(R.string.import_ready), progress = 1f)
            } catch (t: Throwable) {
                _import.value = _import.value.copy(active = false, error = failureText(t))
            } finally { refresh() }
        }
    }

    /**
     * Modified for AEmulator Plus (2026-12-09): move an installed ROM to another place — a picked
     * folder (SD card / USB / anywhere) or back to internal storage ([destinationParent] null).
     * Progress and cancellation ride on the same card as an import.
     */
    fun move(img: GuestImage, destinationParent: File?) {
        if (_import.value.active) return
        val ctx = getApplication<Application>()
        moveCancelled = false
        _import.value = ImportState(active = true, file = img.name, step = lctx.getString(R.string.storage_moving), progress = 0f)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val moved = ImageStore.move(ctx, img, destinationParent, { moveCancelled }) { copied, total ->
                    _import.value = _import.value.copy(
                        step = lctx.getString(R.string.storage_moving),
                        progress = if (total > 0) (copied.toFloat() / total).coerceIn(0f, 1f) else -1f)
                }
                _import.value = _import.value.copy(active = false, done = moved,
                    step = lctx.getString(R.string.storage_moved), progress = 1f)
            } catch (t: Throwable) {
                _import.value = _import.value.copy(active = false, error = failureText(t))
            } finally { refresh() }
        }
    }

    /** Runs on the import thread: shows the question and waits for the answer (the position of an option, or CANCEL). */
    private fun ask(prompt: PartitionPrompt): Int {
        val answer = java.util.concurrent.CompletableFuture<Int>()
        pendingChoice = answer
        _import.value = _import.value.copy(choice = prompt)
        // polled, not a bare get(): if the import was cancelled (or the screen that shows the question is gone) nothing would ever
        // complete the future, and the import thread would wait for ever with the import still marked active
        return try {
            var r: Int? = null
            while (r == null) {
                r = try { answer.get(250, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.TimeoutException) { null }
                if (r == null && importer?.cancelled == true) r = PartitionChooser.CANCEL
            }
            r!!
        } catch (_: InterruptedException) { PartitionChooser.CANCEL } finally {
            pendingChoice = null
            _import.value = _import.value.copy(choice = null)
        }
    }

    /** The answer to [ImportState.choice]: the position of the option picked, or [PartitionChooser.CANCEL] to stop the import. */
    fun answerChoice(index: Int) { pendingChoice?.complete(index) }

    fun cancelImport() { importer?.cancelled = true; cloneCancelled = true; moveCancelled = true; pendingChoice?.complete(PartitionChooser.CANCEL) }

    /** A machine is running (each lives in a process of its own, see VmSlots); its files must not be changed under it. */
    fun vmRunning(): Boolean = app.aemu.core.VmSlots.anyAlive(getApplication<Application>())

    fun resetData(img: GuestImage) {
        viewModelScope.launch(Dispatchers.IO) {
            ImageStore.resetData(getApplication(), img.id)
            refresh()
        }
    }
    fun dismissImport() { _import.value = ImportState() }

    fun delete(img: GuestImage) {
        viewModelScope.launch(Dispatchers.IO) {
            ImageStore.delete(getApplication(), img.id)
            refresh()
        }
    }

    fun rename(img: GuestImage, name: String) = update(img) { it.copy(name = name) }

    /** [name] is the new machine name from the settings sheet; null or blank keeps the current one. */
    fun updateSettings(img: GuestImage, s: VmSettings, name: String? = null) {
        runCatching {
            val off = File(VmPaths(getApplication(), img.id).bin, "folder-share.off")
            off.parentFile?.mkdirs()
            if (s.folderShare) off.delete() else off.writeText("")
        }
        pushWifi(img, s)
        updateImage(img, s, name)
    }

    /** A guest that booted with the emulated Wi-Fi picks the rewritten file up within a second (see guest-wifi WifiStub). */
    private fun pushWifi(img: GuestImage, s: VmSettings) {
        if (!s.wifi) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val root = app.aemu.core.VmPaths(getApplication(), img.id).root
                if (java.io.File(root, WifiEmu.FILE).isFile) WifiEmu.write(root, s, true, img.api)
            }
        }
    }

    // adbNet is the ADB dialog's choice, not the settings sheet's: a sheet opened before it changed must not undo it
    private fun updateImage(img: GuestImage, s: VmSettings, name: String?) =
        update(img) { it.copy(settings = s.copy(adbNet = it.settings.adbNet), name = name?.trim()?.takeIf { n -> n.isNotEmpty() } ?: it.name) }

    private fun update(img: GuestImage, f: (GuestImage) -> GuestImage) {
        viewModelScope.launch(Dispatchers.IO) {
            ImageStore.update(getApplication(), img.id, f)
            refresh()
        }
    }
}
