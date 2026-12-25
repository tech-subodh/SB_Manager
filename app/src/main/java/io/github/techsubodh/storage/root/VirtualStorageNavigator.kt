package io.github.techsubodh.storage.root

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.UserManager
import android.os.storage.StorageManager
import android.system.Os
import java.io.File
import java.util.TreeSet

/**
 * Non-root virtual navigator for `/storage/` and `/storage/emulated/`, enabling
 * MT Manager-style unrestricted upward navigation:
 * `/storage/emulated/0/` -> `/storage/emulated/` -> `/storage/` -> `/`.
 *
 * Also governs whether the synthetic `..` (Parent Directory) row is shown
 * (visible in every directory except filesystem root `/`).
 */
object VirtualStorageNavigator {

    const val STORAGE_ROOT = "/storage"
    const val STORAGE_EMULATED_ROOT = "/storage/emulated"

    /** Common secondary Android user / Dual Apps / Clone / Work Profile IDs to probe if accessible. */
    private val KNOWN_SECONDARY_USER_IDS = listOf("999", "10", "11", "12", "95", "998", "150")

    private val EMULATED_USER_ID_REGEX = Regex("^/storage/emulated/(\\d+)(?:/.*)?$")
    private val USER_HANDLE_REGEX = Regex("\\bUserHandle\\{(\\d+)\\}")

    /** Returns `true` when [rawPath] is the exact `/storage` directory. */
    @JvmStatic
    fun isStorageRoot(rawPath: String?): Boolean =
        VirtualRootExplorer.normalizePath(rawPath) == STORAGE_ROOT

    /** Returns `true` when [rawPath] is the exact `/storage/emulated` directory. */
    @JvmStatic
    fun isStorageEmulatedRoot(rawPath: String?): Boolean =
        VirtualRootExplorer.normalizePath(rawPath) == STORAGE_EMULATED_ROOT

    /**
     * Returns `true` when the `..` (Parent Directory) row should be displayed.
     * Always `true` inside archives and every directory except filesystem root `/`.
     */
    @JvmStatic
    @JvmOverloads
    fun shouldShowUpRow(isInZip: Boolean, currentPath: String? = null): Boolean {
        if (isInZip) return true
        return !VirtualRootExplorer.isRootPath(currentPath)
    }

    /**
     * Extracts the numeric user ID from a `/storage/emulated/<id>` path, or `null`
     * if [rawPath] does not target an emulated user storage directory.
     */
    @JvmStatic
    fun parseEmulatedUserId(rawPath: String?): String? {
        val norm = VirtualRootExplorer.normalizePath(rawPath)
        if (norm.isEmpty()) return null
        return EMULATED_USER_ID_REGEX.matchEntire(norm)?.groupValues?.getOrNull(1)
    }

    /** Extracts a numeric user ID from `UserHandle.toString()` (e.g., `"UserHandle{999}"`). */
    @JvmStatic
    fun parseUserHandleId(handleText: String?): String? {
        if (handleText.isNullOrBlank()) return null
        return USER_HANDLE_REGEX.find(handleText)?.groupValues?.getOrNull(1)
    }

    /** Sorts numeric user ID strings numerically (`"0"`, `"10"`, `"95"`, `"999"`). */
    @JvmStatic
    fun sortUserIds(ids: Collection<String>): List<String> =
        ids.filter { it.isNotEmpty() && it.all(Char::isDigit) }
            .distinct()
            .sortedWith(compareBy<String>({ it.toLongOrNull() ?: Long.MAX_VALUE }, { it }))

    /**
     * Lists `/storage/emulated/` in non-root mode:
     * - Always includes `0` (`/storage/emulated/0`) with real modified timestamp.
     * - Automatically discovers secondary user / clone / dual-app folders (`999`, `10`, `11`,
     *   `12`, `95`, etc.) from `UserManager`, `StorageManager`, and direct filesystem checks.
     */
    @JvmStatic
    @JvmOverloads
    fun listVirtualEmulated(context: Context? = null): Array<File> {
        val emulatedDir = File(STORAGE_EMULATED_ROOT)
        val userIds = TreeSet<String>(compareBy<String>({ it.toLongOrNull() ?: Long.MAX_VALUE }, { it }))
        userIds.add("0")

        // 1. Discover any active profiles reported by UserManager (no system permission required).
        if (context != null) {
            try {
                val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
                if (um != null) {
                    for (handle in um.userProfiles) {
                        val id = parseUserHandleId(handle?.toString())
                        if (id != null && probeUserStorageExists(id)) {
                            userIds.add(id)
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            // 2. Discover any emulated user directories reported by StorageManager.
            try {
                val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                if (sm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    for (vol in sm.storageVolumes) {
                        val dir = vol.directory ?: continue
                        val id = parseEmulatedUserId(dir.absolutePath)
                        if (id != null && probeUserStorageExists(id)) {
                            userIds.add(id)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // 3. Probe common secondary/clone user IDs (Dual Apps 999, Work Profile 10, etc.).
        for (candidateId in KNOWN_SECONDARY_USER_IDS) {
            if (candidateId !in userIds && probeUserStorageExists(candidateId)) {
                userIds.add(candidateId)
            }
        }

        // 4. Also merge any real entries returned by File.listFiles() if the OS allows it.
        try {
            val real = emulatedDir.listFiles()
            if (real != null) {
                for (f in real) {
                    val name = f.name
                    if (name.isNotEmpty() && name.all(Char::isDigit)) {
                        userIds.add(name)
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val sortedIds = sortUserIds(userIds)
        val result = ArrayList<File>(sortedIds.size)
        for (id in sortedIds) {
            val realDir = File(emulatedDir, id)
            val mtime = resolveModifiedTimestamp(realDir)
            result.add(
                VirtualEntryFile(
                    parent = emulatedDir,
                    name = id,
                    dir = true,
                    cachedLastModified = mtime,
                    cachedExists = true,
                ),
            )
        }
        return result.toTypedArray()
    }

    /**
     * Lists `/storage/` in non-root mode:
     * - Always includes `emulated` (`/storage/emulated`) with real timestamp where readable.
     * - Includes any mounted external SD cards or USB OTG drives from `StorageManager`
     *   and readable `/storage` entries (excluding `self` in non-root mode).
     */
    @JvmStatic
    @JvmOverloads
    fun listVirtualStorageRoot(context: Context? = null): Array<File> {
        val storageDir = File(STORAGE_ROOT)
        val names = linkedSetOf("emulated")

        // 1. Discover mounted SD cards and USB OTG drives via StorageManager.
        if (context != null) {
            try {
                val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                if (sm != null) {
                    for (vol in sm.storageVolumes) {
                        val state = try {
                            vol.state
                        } catch (_: Throwable) {
                            null
                        }
                        if (state != null &&
                            state != Environment.MEDIA_MOUNTED &&
                            state != Environment.MEDIA_MOUNTED_READ_ONLY
                        ) {
                            continue
                        }
                        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            vol.directory
                        } else {
                            null
                        }
                        if (dir != null) {
                            val norm = VirtualRootExplorer.normalizePath(dir.absolutePath)
                            if (norm.startsWith("$STORAGE_ROOT/")) {
                                val child = norm.substring("$STORAGE_ROOT/".length).substringBefore('/')
                                if (child.isNotEmpty() && child != "self") {
                                    names.add(child)
                                }
                            }
                        } else {
                            val uuid = vol.uuid
                            if (!uuid.isNullOrBlank() && uuid != "self") {
                                val candidate = File(storageDir, uuid)
                                if (safeExists(candidate)) {
                                    names.add(uuid)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // 2. Merge any readable direct entries under /storage (excluding `self` in non-root mode).
        try {
            val real = storageDir.listFiles()
            if (real != null) {
                for (f in real) {
                    val name = f.name
                    if (name.isNullOrBlank() || name == "self") continue
                    names.add(name)
                }
            }
        } catch (_: Throwable) {
        }

        val sortedNames = names.sortedWith(String.CASE_INSENSITIVE_ORDER)
        val result = ArrayList<File>(sortedNames.size)
        for (name in sortedNames) {
            val realDir = File(storageDir, name)
            val mtime = resolveModifiedTimestamp(realDir)
            result.add(
                VirtualEntryFile(
                    parent = storageDir,
                    name = name,
                    dir = true,
                    cachedLastModified = mtime,
                    cachedExists = true,
                ),
            )
        }
        return result.toTypedArray()
    }

    /**
     * Checks whether `/storage/emulated/<userId>` exists on the device without
     * requiring root or failing on SELinux denials.
     */
    private fun probeUserStorageExists(userId: String): Boolean {
        val path = "$STORAGE_EMULATED_ROOT/$userId"
        val dir = File(path)
        if (safeExists(dir)) return true
        // Some OEM Dual Apps folders deny stat on the user root but allow stat/list on subdirs.
        return try {
            Os.lstat(path)
            true
        } catch (_: Throwable) {
            try {
                File(dir, "Android").exists()
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun safeExists(file: File): Boolean = try {
        file.exists()
    } catch (_: Throwable) {
        false
    }

    private fun resolveModifiedTimestamp(file: File): Long {
        try {
            val st = Os.lstat(file.absolutePath)
            if (st != null && st.st_mtime > 0L) {
                return st.st_mtime * 1000L
            }
        } catch (_: Throwable) {
        }
        return try {
            file.lastModified().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }
    }
}
