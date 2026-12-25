package io.github.techsubodh.storage.root

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.github.techsubodh.storage.saf.AndroidDataSafManager
import java.io.File
import java.util.Locale

/**
 * Non-root virtual explorer for Android root (`/`), `/data`, and `/data/app/`
 * directory hierarchies (MT Manager-style read-only browsing).
 *
 * When Root or Shizuku is active, callers keep using real directory listings.
 * In non-root mode, this helper reconstructs readable top-level root folders
 * and installed-app `/data/app/` layouts using `PackageManager.getInstalledApplications(0)`
 * so users can browse `/data/app/~~<hash>==/<packageName>-<hash>==/` and inspect,
 * extract, or view `base.apk` and split APKs seamlessly.
 */
object VirtualRootExplorer {

    /** Canonical top-level root entries matching MT Manager's non-root `/` view. */
    private data class RootEntrySpec(
        val name: String,
        val defaultSymlink: Boolean = false,
        val defaultTarget: String? = null,
    )

    private val ROOT_ENTRY_SPECS = listOf(
        RootEntrySpec("data"),
        RootEntrySpec("etc", defaultSymlink = true, defaultTarget = "/system/etc"),
        RootEntrySpec("mnt"),
        RootEntrySpec("proc"),
        RootEntrySpec("product"),
        RootEntrySpec("sdcard", defaultSymlink = true, defaultTarget = "/storage/self/primary"),
        RootEntrySpec("storage"),
        RootEntrySpec("system"),
        RootEntrySpec("system_ext"),
        RootEntrySpec("vendor"),
    )

    private val READ_ONLY_ROOT_PREFIXES = listOf(
        "/system",
        "/system_ext",
        "/product",
        "/vendor",
        "/etc",
        "/proc",
        "/odm",
        "/oem",
        "/apex",
        "/bootstrap-apex",
        "/linkerconfig",
        "/data",
    )

    private const val CACHE_TTL_MS = 15_000L

    /** Parsed layout of an installed app's `/data/app/` directory. */
    data class ParsedDataAppPath(
        val topDirName: String,
        val topDirPath: String,
        val childDirName: String?,
        val childDirPath: String,
        val isTwoLevel: Boolean,
    )

    /** Cached record for one installed app residing under `/data/app/`. */
    data class AppDirRecord(
        val packageName: String,
        val parsed: ParsedDataAppPath,
        val sourceDir: String,
        val splitSourceDirs: List<String>,
        val nativeLibraryDir: String?,
        val lastModified: Long,
    )

    private class DataAppSnapshot(
        val builtAtMs: Long,
        val topRecords: List<AppDirRecord>,
        val nestedByTopPath: Map<String, List<AppDirRecord>>,
        val recordByChildPath: Map<String, AppDirRecord>,
        val packageByPath: Map<String, String>,
    )

    @Volatile
    private var cachedSnapshot: DataAppSnapshot? = null

    /** Normalizes trailing slashes while preserving `"/"`. */
    @JvmStatic
    fun normalizePath(rawPath: String?): String {
        if (rawPath.isNullOrBlank()) return ""
        var p = rawPath.trim().replace('\\', '/')
        while (p.length > 1 && p.endsWith('/')) {
            p = p.substring(0, p.length - 1)
        }
        return p
    }

    @JvmStatic
    fun isRootPath(rawPath: String?): Boolean = normalizePath(rawPath) == "/"

    @JvmStatic
    fun isDataRoot(rawPath: String?): Boolean = normalizePath(rawPath) == "/data"

    @JvmStatic
    fun isDataAppRoot(rawPath: String?): Boolean = normalizePath(rawPath) == "/data/app"

    @JvmStatic
    fun isInsideDataApp(rawPath: String?): Boolean =
        normalizePath(rawPath).startsWith("/data/app/")

    @JvmStatic
    fun isDataAppPath(rawPath: String?): Boolean {
        val p = normalizePath(rawPath)
        return p == "/data/app" || p.startsWith("/data/app/")
    }

    /**
     * Returns `true` when [rawPath] lies inside a system or `/data` partition
     * that is read-only without Root/Shizuku privileges.
     */
    @JvmStatic
    fun isProtectedReadOnlyPath(rawPath: String?): Boolean {
        val p = normalizePath(rawPath)
        if (p.isEmpty()) return false
        if (p == "/") return true
        for (prefix in READ_ONLY_ROOT_PREFIXES) {
            if (p == prefix || p.startsWith("$prefix/")) return true
        }
        return false
    }

    /**
     * Pure helper parsing an app's `sourceDir` under `/data/app/`.
     * Supports both:
     * - Modern Android 11+ double-hash layout: `/data/app/~~<hash>==/<pkg>-<hash>==/base.apk`
     * - Legacy flat layout: `/data/app/<pkg>-<hash>/base.apk`
     */
    @JvmStatic
    fun parseDataAppSourceDir(sourceDir: String?): ParsedDataAppPath? {
        if (sourceDir.isNullOrBlank()) return null
        val norm = normalizePath(sourceDir)
        if (!norm.startsWith("/data/app/")) return null
        val rest = norm.substring("/data/app/".length)
        val parts = rest.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        return if (parts.size >= 3) {
            // /data/app/~~<hash>==/<pkg>-<hash>==/base.apk
            val top = parts[0]
            val child = parts[1]
            ParsedDataAppPath(
                topDirName = top,
                topDirPath = "/data/app/$top",
                childDirName = child,
                childDirPath = "/data/app/$top/$child",
                isTwoLevel = true,
            )
        } else if (parts.size == 2 && parts[1].lowercase(Locale.ROOT).endsWith(".apk")) {
            // Legacy flat layout: /data/app/<pkg>-<hash>/base.apk
            val top = parts[0]
            ParsedDataAppPath(
                topDirName = top,
                topDirPath = "/data/app/$top",
                childDirName = null,
                childDirPath = "/data/app/$top",
                isTwoLevel = false,
            )
        } else {
            null
        }
    }

    /** Invalidates the cached `/data/app/` package map (e.g., after install/uninstall). */
    @JvmStatic
    fun invalidateCache() {
        cachedSnapshot = null
    }

    /**
     * Synthesizes the readable top-level Android root directories when
     * `File("/").listFiles()` returns null or empty under non-root SELinux rules.
     */
    @JvmStatic
    fun listVirtualRoot(): Array<File> {
        val root = File("/")
        val out = ArrayList<File>(ROOT_ENTRY_SPECS.size)
        for (spec in ROOT_ENTRY_SPECS) {
            val fullPath = "/${spec.name}"
            val f = File(root, spec.name)
            var exists = false
            var isLink = spec.defaultSymlink
            var linkTarget = spec.defaultTarget
            var mtime = 0L
            try {
                val lstat = Os.lstat(fullPath)
                exists = true
                isLink = OsConstants.S_ISLNK(lstat.st_mode)
                mtime = lstat.st_mtime * 1000L
                if (isLink) {
                    try {
                        linkTarget = Os.readlink(fullPath) ?: spec.defaultTarget
                    } catch (_: Throwable) {
                    }
                    try {
                        val resolved = Os.stat(fullPath)
                        if (resolved != null && resolved.st_mtime > 0L) {
                            mtime = resolved.st_mtime * 1000L
                        }
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
                try {
                    exists = f.exists()
                    if (exists) {
                        mtime = f.lastModified()
                    }
                } catch (_: Throwable) {
                }
            }
            if (!exists) {
                // Keep canonical Android directories visible only if accessible or known mount points.
                exists = spec.name == "data" || spec.name == "sdcard" || spec.name == "storage"
            }
            if (!exists) continue
            out.add(
                VirtualEntryFile(
                    parent = root,
                    name = spec.name,
                    dir = true,
                    cachedLastModified = mtime,
                    cachedExists = true,
                    isSymlink = isLink,
                    symlinkTarget = linkTarget,
                ),
            )
        }
        return out.toTypedArray()
    }

    /**
     * Synthesizes `/data/app` when non-root `File("/data").listFiles()` is blocked.
     */
    @JvmStatic
    fun listVirtualDataRoot(context: Context? = null): Array<File> {
        val dataDir = File("/data")
        val appDir = File(dataDir, "app")
        var mtime = 0L
        try {
            mtime = appDir.lastModified()
        } catch (_: Throwable) {
        }
        if (mtime <= 0L && context != null) {
            val snap = getSnapshot(context)
            mtime = snap.topRecords.maxOfOrNull { it.lastModified } ?: 0L
        }
        return arrayOf(
            VirtualEntryFile(
                parent = dataDir,
                name = "app",
                dir = true,
                cachedLastModified = mtime,
                cachedExists = true,
            ),
        )
    }

    /**
     * Lists `/data/app`, `/data/app/~~<hash>==`, or `/data/app/.../<pkg>-<hash>==`
     * in non-root mode.
     *
     * Must be called on a background thread.
     */
    @JvmStatic
    fun listVirtualDataApp(context: Context?, dir: File?): Array<File>? {
        if (context == null || dir == null) return null
        val path = normalizePath(dir.absolutePath)
        val snap = getSnapshot(context)

        // Level 1: /data/app/
        if (path == "/data/app") {
            if (snap.topRecords.isEmpty()) return emptyArray()
            val seen = HashSet<String>(snap.topRecords.size)
            val result = ArrayList<File>(snap.topRecords.size)
            for (rec in snap.topRecords) {
                val topName = rec.parsed.topDirName
                if (!seen.add(topName)) continue
                val realMtime = safeLastModified(File(rec.parsed.topDirPath))
                result.add(
                    VirtualEntryFile(
                        parent = dir,
                        name = topName,
                        dir = true,
                        cachedLastModified = if (realMtime > 0L) realMtime else rec.lastModified,
                        cachedExists = true,
                        packageName = rec.packageName,
                    ),
                )
            }
            result.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            return result.toTypedArray()
        }

        // Level 2: /data/app/~~<hash>==/
        val nested = snap.nestedByTopPath[path]
        if (!nested.isNullOrEmpty()) {
            val direct = tryListReadable(dir)
            if (!direct.isNullOrEmpty()) {
                return annotateDataAppEntries(direct, snap)
            }
            val result = ArrayList<File>(nested.size)
            val seen = HashSet<String>(nested.size)
            for (rec in nested) {
                val childName = rec.parsed.childDirName ?: continue
                if (!seen.add(childName)) continue
                val realMtime = safeLastModified(File(rec.parsed.childDirPath))
                result.add(
                    VirtualEntryFile(
                        parent = dir,
                        name = childName,
                        dir = true,
                        cachedLastModified = if (realMtime > 0L) realMtime else rec.lastModified,
                        cachedExists = true,
                        packageName = rec.packageName,
                    ),
                )
            }
            result.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            return result.toTypedArray()
        }

        // Level 3: /data/app/~~<hash>==/<pkg>-<hash>==/ (or flat /data/app/<pkg>-<hash>/)
        val pkgRec = snap.recordByChildPath[path]
        if (pkgRec != null) {
            val direct = tryListReadable(dir)
            if (!direct.isNullOrEmpty()) {
                return annotateDataAppEntries(direct, snap)
            }
            return reconstructPackageContents(dir, pkgRec)
        }

        return null
    }

    /**
     * Resolves the owning package name for a `/data/app/` folder (`~~<hash>==`,
     * `<pkg>-<hash>==`) or its `base.apk` using the cached `PackageManager` index.
     */
    @JvmStatic
    fun resolvePackageNameForPath(context: Context?, rawPath: String?): String? {
        if (rawPath.isNullOrBlank()) return null
        val path = normalizePath(rawPath)
        if (!path.startsWith("/data/app/")) return null

        // Fast path: check cached snapshot first without hitting PackageManager if warm.
        val snap = cachedSnapshot ?: if (context != null) getSnapshot(context) else null
        snap?.packageByPath?.get(path)?.let { return it }

        // Handle `/data/app/.../base.apk` by mapping its parent folder.
        val lower = path.lowercase(Locale.ROOT)
        if (lower.endsWith("/base.apk")) {
            val parent = path.substringBeforeLast('/')
            snap?.packageByPath?.get(parent)?.let { return it }
            val fallbackPkg = extractPackageFromDirName(parent.substringAfterLast('/'))
            if (fallbackPkg != null) return fallbackPkg
        }

        // Pure name fallback: `<packageName>-<hash>==` or `<packageName>-<hash>`.
        val leaf = path.substringAfterLast('/')
        return extractPackageFromDirName(leaf)
    }

    /** Extracts a valid package name from `<pkg>-<hash>==` style directory names. */
    @JvmStatic
    fun extractPackageFromDirName(dirName: String?): String? {
        if (dirName.isNullOrBlank()) return null
        val dash = dirName.indexOf('-')
        val candidate = if (dash > 0) dirName.substring(0, dash) else dirName
        return candidate.takeIf { AndroidDataSafManager.isValidPackageName(it) }
    }

    private fun tryListReadable(dir: File): Array<File>? = try {
        dir.listFiles()
    } catch (_: Throwable) {
        null
    }

    private fun annotateDataAppEntries(entries: Array<File>, snap: DataAppSnapshot): Array<File> {
        // Leave real File entries untouched except base.apk/dirs when we can preserve real stat().
        // FileIconLoader already queries resolvePackageNameForPath() in O(1) using the cache.
        return entries
    }

    private fun reconstructPackageContents(dir: File, rec: AppDirRecord): Array<File> {
        val items = ArrayList<File>()
        val seenNames = HashSet<String>()

        // 1. nativeLibraryDir (typically `<pkgDir>/lib`)
        val nativeLibDir = rec.nativeLibraryDir
        if (!nativeLibDir.isNullOrBlank()) {
            val libFile = File(nativeLibDir)
            val libCandidate = if (normalizePath(libFile.parent) == normalizePath(dir.absolutePath)) {
                libFile
            } else {
                File(dir, "lib")
            }
            val libExists = try {
                libCandidate.exists() || libFile.exists()
            } catch (_: Throwable) {
                false
            }
            if (libExists && seenNames.add(libCandidate.name)) {
                val mtime = safeLastModified(libCandidate).takeIf { it > 0L } ?: rec.lastModified
                items.add(
                    VirtualEntryFile(
                        parent = dir,
                        name = libCandidate.name,
                        dir = true,
                        cachedLastModified = mtime,
                        cachedExists = true,
                        packageName = rec.packageName,
                    ),
                )
            }
        }

        // 2. base.apk
        val baseApk = File(rec.sourceDir)
        if (seenNames.add(baseApk.name)) {
            items.add(buildApkEntry(dir, baseApk, rec.packageName, rec.lastModified))
        }

        // 3. split APKs
        for (splitPath in rec.splitSourceDirs) {
            val splitFile = File(splitPath)
            if (seenNames.add(splitFile.name)) {
                items.add(buildApkEntry(dir, splitFile, null, rec.lastModified))
            }
        }

        // 4. Optional `oat` directory if readable
        val oatDir = File(dir, "oat")
        val oatExists = try {
            oatDir.exists() && oatDir.isDirectory
        } catch (_: Throwable) {
            false
        }
        if (oatExists && seenNames.add("oat")) {
            items.add(
                VirtualEntryFile(
                    parent = dir,
                    name = "oat",
                    dir = true,
                    cachedLastModified = safeLastModified(oatDir).takeIf { it > 0L } ?: rec.lastModified,
                    cachedExists = true,
                ),
            )
        }

        return items.toTypedArray()
    }

    private fun buildApkEntry(
        parentDir: File,
        apkFile: File,
        pkgName: String?,
        fallbackMtime: Long,
    ): File {
        var exists = false
        var size = 0L
        var mtime = fallbackMtime
        var mode: String? = null
        try {
            val st = Os.stat(apkFile.absolutePath)
            exists = true
            size = st.st_size.coerceAtLeast(0L)
            if (st.st_mtime > 0L) mtime = st.st_mtime * 1000L
            mode = io.github.techsubodh.util.text.FilePermissions.formatPosix10(st.st_mode, false)
        } catch (_: Throwable) {
            try {
                exists = apkFile.exists()
                size = apkFile.length().coerceAtLeast(0L)
                val lm = apkFile.lastModified()
                if (lm > 0L) mtime = lm
            } catch (_: Throwable) {
            }
        }
        return if (exists && mode == null && apkFile.parentFile == parentDir) {
            apkFile
        } else {
            VirtualEntryFile(
                parent = parentDir,
                name = apkFile.name,
                dir = false,
                cachedLastModified = mtime,
                cachedLength = size,
                cachedExists = exists || apkFile.absolutePath.isNotEmpty(),
                packageName = pkgName,
                posixMode = mode,
            )
        }
    }

    private fun safeLastModified(file: File): Long = try {
        file.lastModified().coerceAtLeast(0L)
    } catch (_: Throwable) {
        0L
    }

    private fun getSnapshot(context: Context): DataAppSnapshot {
        val now = System.currentTimeMillis()
        val existing = cachedSnapshot
        if (existing != null && now - existing.builtAtMs < CACHE_TTL_MS) {
            return existing
        }
        synchronized(this) {
            val recheck = cachedSnapshot
            if (recheck != null && now - recheck.builtAtMs < CACHE_TTL_MS) {
                return recheck
            }
            val built = buildSnapshot(context)
            cachedSnapshot = built
            return built
        }
    }

    private fun buildSnapshot(context: Context): DataAppSnapshot {
        val pm = context.packageManager
        val apps: List<ApplicationInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val topRecords = ArrayList<AppDirRecord>(apps.size)
        val nestedByTop = HashMap<String, MutableList<AppDirRecord>>(apps.size)
        val recordByChild = HashMap<String, AppDirRecord>(apps.size)
        val pkgByPath = HashMap<String, String>(apps.size * 2)

        for (info in apps) {
            val pkg = info.packageName ?: continue
            val src = info.sourceDir ?: continue
            val parsed = parseDataAppSourceDir(src) ?: continue
            val mtime = try {
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                pi.lastUpdateTime.coerceAtLeast(0L)
            } catch (_: Throwable) {
                safeLastModified(File(src))
            }
            val splits = info.splitSourceDirs?.filterNotNull().orEmpty()
            val rec = AppDirRecord(
                packageName = pkg,
                parsed = parsed,
                sourceDir = src,
                splitSourceDirs = splits,
                nativeLibraryDir = info.nativeLibraryDir,
                lastModified = mtime,
            )
            topRecords.add(rec)
            pkgByPath[parsed.topDirPath] = pkg
            pkgByPath[parsed.childDirPath] = pkg
            recordByChild[parsed.childDirPath] = rec
            if (parsed.isTwoLevel) {
                nestedByTop.getOrPut(parsed.topDirPath) { ArrayList(2) }.add(rec)
            }
        }

        topRecords.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.parsed.topDirName })
        return DataAppSnapshot(
            builtAtMs = System.currentTimeMillis(),
            topRecords = topRecords,
            nestedByTopPath = nestedByTop,
            recordByChildPath = recordByChild,
            packageByPath = pkgByPath,
        )
    }
}
