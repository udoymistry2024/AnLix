package com.mobilelinux.storage

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.mobilelinux.util.StorageHelper
import java.io.File

/**
 * Enumerates every volume the phone exposes — internal storage, an SD card, and a
 * pendrive on the OTG port — and says honestly how AnLix can reach each one.
 *
 * On a non-rooted phone a removable volume is either readable because all-files
 * access happens to cover it (many OEMs say no), or it is not, and the only public
 * route left is a SAF picker, which yields a FUSE tree with no POSIX path. The two
 * cases need different advice, which is why this reports a mode instead of a bool.
 *
 * StorageVolume exposes metadata but no readable path, so mount points are recovered
 * from the app-specific dirs Android creates on every volume, and joined to the
 * metadata by the volume's UUID segment.
 */
class StorageVolumeScanner(private val context: Context) {

    companion object {
        private const val TAG = "StorageVolumeScanner"
        private const val APP_DATA_SEGMENT = "/Android/data/"
    }

    private data class Meta(
        val label: String?,
        val uuid: String,
        val primary: Boolean,
        val removable: Boolean,
        val state: String
    )

    fun scan(): List<VolumeDescriptor> {
        val allFiles = StorageHelper.hasFullStorageAccess(context)
        val mountRoots = discoverMountRoots()
        val metas = queryMetadata()
        val imported = importedLabels()

        val descriptors = mountRoots.map { root ->
            val segment = root.name
            val meta = metas.firstOrNull { candidate ->
                if (candidate.primary) root.absolutePath == primaryRoot()
                else candidate.uuid.isNotBlank() && candidate.uuid.equals(segment, ignoreCase = true)
            }
            describe(
                root = root,
                meta = meta,
                allFilesGranted = allFiles,
                importedLabels = imported
            )
        }

        val labels = VolumeNaming.dedupe(
            descriptors.map { VolumeNaming.normalize(it.label, if (it.primary) "internal" else "usb") }
        )
        return VolumeNaming.order(descriptors.mapIndexed { index, volume -> volume.copy(label = labels[index]) })
    }

    private fun primaryRoot(): String? =
        runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()

    /** One entry per mounted volume, with the app-specific suffix trimmed off. */
    private fun discoverMountRoots(): List<File> {
        val dirs = ContextCompat.getExternalFilesDirs(context, null) ?: return emptyList()
        val roots = LinkedHashSet<File>()
        dirs.filterNotNull().forEach { dir ->
            val path = dir.absolutePath
            val index = path.indexOf(APP_DATA_SEGMENT)
            if (index > 0) roots.add(File(path.substring(0, index)))
        }
        return roots.toList()
    }

    private fun queryMetadata(): List<Meta> {
        return try {
            val manager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                ?: return emptyList()
            manager.storageVolumes.orEmpty().mapNotNull { volume ->
                val uuid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    runCatching { volume.uuid }.getOrNull().orEmpty() else ""
                Meta(
                    label = runCatching { volume.getDescription(context) }.getOrNull(),
                    uuid = uuid,
                    primary = runCatching { volume.isPrimary }.getOrDefault(false),
                    removable = runCatching { volume.isRemovable }.getOrDefault(false),
                    state = stateName(runCatching { volume.state }.getOrNull())
                )
            }
        } catch (e: SecurityException) {
            // R+ withholds the list without all-files access; the mount roots above
            // are still enough to show the user what is plugged in.
            Log.d(TAG, "StorageManager volume list withheld: ${e.message}")
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "StorageManager query failed: ${e.message}")
            emptyList()
        }
    }

    private fun describe(
        root: File,
        meta: Meta?,
        allFilesGranted: Boolean,
        importedLabels: Set<String>
    ): VolumeDescriptor {
        val isPrimary = meta?.primary ?: (root.absolutePath == primaryRoot())
        val state = meta?.state ?: probeState(root)
        val readable = runCatching { root.isDirectory && root.listFiles() != null }.getOrDefault(false)
        val stat = runCatching { StatFs(root.absolutePath).let { it.totalBytes to it.availableBytes } }
            .getOrDefault(0L to 0L)
        val uuid = meta?.uuid.orEmpty().ifBlank { if (isPrimary) "" else root.name }
        val label = meta?.label ?: if (isPrimary) "Internal storage" else root.name
        val readOnly = state == "mounted_read_only"

        val guestPath = when {
            !readable || !allFilesGranted -> null
            isPrimary -> "/sdcard"
            else -> "/storage/${uuid.ifBlank { root.name }}"
        }
        val mode = when {
            guestPath != null -> AccessMode.ALL_FILES_BIND
            readOnly -> AccessMode.NONE
            !isPrimary -> AccessMode.SAF_TREE
            else -> AccessMode.APP_STAGING
        }
        val normalisedLabel = VolumeNaming.normalize(label, if (isPrimary) "internal" else root.name)
        val importedPath =
            if (normalisedLabel in importedLabels) VolumeNaming.importedPathFor(normalisedLabel) else null

        return VolumeDescriptor(
            uuid = uuid,
            label = normalisedLabel,
            state = state,
            primary = isPrimary,
            removable = meta?.removable ?: !isPrimary,
            totalBytes = stat.first,
            freeBytes = stat.second,
            guestPath = guestPath,
            accessMode = mode,
            readOnly = readOnly,
            importedPath = importedPath
        )
    }

    private fun probeState(root: File): String = when {
        !root.exists() -> "unmounted"
        runCatching { root.listFiles() != null }.getOrDefault(false) -> "mounted"
        else -> "inaccessible"
    }

    private fun importedLabels(): Set<String> {
        val dir = StorageHelper.getVolumesDir(context)
        return dir.listFiles()?.filter { it.isDirectory && it.list()?.isNotEmpty() == true }
            ?.map { it.name }?.toSet() ?: emptySet()
    }

    private fun stateName(state: String?): String = when (state) {
        Environment.MEDIA_MOUNTED -> "mounted"
        Environment.MEDIA_MOUNTED_READ_ONLY -> "mounted_read_only"
        Environment.MEDIA_UNMOUNTED -> "unmounted"
        Environment.MEDIA_CHECKING -> "checking"
        Environment.MEDIA_NOFS -> "no_filesystem"
        "formatting" -> "formatting" // Environment.MEDIA_FORMATTING is not public API
        Environment.MEDIA_REMOVED -> "removed"
        Environment.MEDIA_BAD_REMOVAL -> "bad_removal"
        null -> "unknown"
        else -> state.substringAfterLast('.').lowercase()
    }
}
