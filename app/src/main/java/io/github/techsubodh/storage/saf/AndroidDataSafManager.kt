package io.github.techsubodh.storage.saf

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import io.github.techsubodh.util.io.SafFile
import io.github.techsubodh.util.io.SafFs
import java.io.File
import java.util.Locale

/**
 * Non-root, non-ADB, non-Shizuku Storage Access Framework helper for scoped
 * `Android/data` and `Android/obb` folders on Android 11+ (API 30+).
 *
 * All heavy operations (installed-app loading, document tree traversal) must
 * be invoked off the main thread.
 */
object AndroidDataSafManager {

    const val EXTERNAL_STORAGE_AUTHORITY: String = "com.android.externalstorage.documents"
    const val PRIMARY_PREFIX: String = "primary:"
    const val ANDROID_DATA_REL: String = "Android/data"
    const val ANDROID_OBB_REL: String = "Android/obb"
    const val ANDROID_DATA_DOC_ID: String = PRIMARY_PREFIX + ANDROID_DATA_REL
    const val ANDROID_OBB_DOC_ID: String = PRIMARY_PREFIX + ANDROID_OBB_REL
    const val EXTERNAL_ROOT_PREFIX: String = "/storage/emulated/0"

    private val PACKAGE_NAME_REGEX =
        Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    private val ANDROID_SCOPED_REGEX =
        Regex("^(?:/storage/emulated/\\d+|/sdcard)/Android/(data|obb)(?:/(.*))?$", RegexOption.IGNORE_CASE)

    private const val PREFS_NAME: String = "sb_android_data_saf_prefs"
    private const val KEY_SAF_BLOCKED_BY_OS: String = "saf_blocked_by_os"

    private val ANDROID_MEDIA_ROOT_REGEX =
        Regex("^(?:/storage/emulated/\\d+|/sdcard)/Android/media$", RegexOption.IGNORE_CASE)

    /** Result of checking whether a user-picked SAF tree grants the requested Android folder. */
    enum class PickValidationResult {
        VALID,
        BLOCKED_OR_WRONG_FOLDER,
        UNSUPPORTED_PROVIDER,
    }

    /** Result of persisting a granted tree URI permission. */
    data class PersistResult(
        val persisted: Boolean,
        val hasRead: Boolean,
        val hasWrite: Boolean,
    )

    @JvmStatic
    @JvmOverloads
    fun isScopedAndroidDataVersion(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.R

    @JvmStatic
    @JvmOverloads
    fun isAndroid14OrAbove(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** Normalizes `/sdcard/...` and trailing slashes without touching the filesystem. */
    @JvmStatic
    fun normalizePath(rawPath: String?): String? {
        if (rawPath.isNullOrBlank()) return null
        var path = rawPath.trim().replace('\\', '/')
        while (path.length > 1 && path.endsWith('/')) {
            path = path.substring(0, path.length - 1)
        }
        if (path == "/sdcard") return EXTERNAL_ROOT_PREFIX
        if (path.startsWith("/sdcard/")) {
            return EXTERNAL_ROOT_PREFIX + path.substring("/sdcard".length)
        }
        return path
    }

    /**
     * Returns the path segment relative to `Android/` (for example `"data"`,
     * `"data/com.example.app/files"`, or `"obb/com.game"`), or `null` if [rawPath]
     * is outside `Android/data` and `Android/obb`.
     */
    @JvmStatic
    fun relativePathUnderAndroid(rawPath: String?): String? {
        val norm = normalizePath(rawPath) ?: return null
        val match = ANDROID_SCOPED_REGEX.matchEntire(norm) ?: return null
        val root = match.groupValues[1].lowercase(Locale.ROOT)
        val tail = match.groupValues.getOrNull(2).orEmpty().trim('/')
        return if (tail.isEmpty()) root else "$root/$tail"
    }

    /** Returns `true` when [rawPath] targets `Android/data` or `Android/obb` (or a child). */
    @JvmStatic
    fun isAndroidDataOrObbPath(rawPath: String?): Boolean =
        relativePathUnderAndroid(rawPath) != null

    /** Returns `true` only for the exact `/Android/data` or `/Android/obb` root directory. */
    @JvmStatic
    fun isAndroidDataOrObbRoot(rawPath: String?): Boolean {
        val rel = relativePathUnderAndroid(rawPath) ?: return false
        return rel == "data" || rel == "obb"
    }

    /** Returns `true` when [rawPath] points inside a package folder under `Android/data` or `Android/obb`. */
    @JvmStatic
    fun isAndroidPackageSubfolder(rawPath: String?): Boolean {
        val rel = relativePathUnderAndroid(rawPath) ?: return false
        return rel.startsWith("data/") || rel.startsWith("obb/")
    }

    /**
     * Returns `true` when [rawPath] is the exact `Android/data`, `Android/obb`, or
     * `Android/media` directory whose immediate subfolders correspond to app packages.
     */
    @JvmStatic
    fun isAndroidAppIconContainerDir(rawPath: String?): Boolean {
        if (isAndroidDataOrObbRoot(rawPath)) return true
        val norm = normalizePath(rawPath) ?: return false
        return ANDROID_MEDIA_ROOT_REGEX.matches(norm)
    }

    /** Formats the OS version string shown in the Access Restricted dialog badge. */
    @JvmStatic
    fun formatAndroidVersionLabel(release: String?): String {
        val trimmed = release?.trim().orEmpty()
        return if (trimmed.isEmpty()) "14+" else trimmed
    }

    /**
     * Returns the exact package document ID (`primary:Android/data/<pkg>` or `obb/<pkg>`)
     * regardless of API level when a package can be extracted, otherwise the parent root ID.
     */
    @JvmStatic
    fun targetPackageDocumentId(rawPath: String?): String {
        val subdir = androidSubdirForPath(rawPath)
        val base = "${PRIMARY_PREFIX}Android/$subdir"
        val pkg = extractPackageName(rawPath)
        return if (pkg != null) "$base/$pkg" else base
    }

    /** Returns `"obb"` for `Android/obb` paths and `"data"` otherwise. */
    @JvmStatic
    fun androidSubdirForPath(rawPath: String?): String {
        val rel = relativePathUnderAndroid(rawPath) ?: return "data"
        return if (rel == "obb" || rel.startsWith("obb/")) "obb" else "data"
    }

    /** Extracts the target package name when [rawPath] points inside `Android/data/<pkg>` or `obb/<pkg>`. */
    @JvmStatic
    fun extractPackageName(rawPath: String?): String? {
        val rel = relativePathUnderAndroid(rawPath) ?: return null
        val slash = rel.indexOf('/')
        if (slash < 0 || slash + 1 >= rel.length) return null
        val after = rel.substring(slash + 1)
        val nextSlash = after.indexOf('/')
        val candidate = if (nextSlash >= 0) after.substring(0, nextSlash) else after
        return candidate.takeIf { isValidPackageName(it) }
    }

    /** Validates an Android application package name for safe `primary:Android/data/<pkg>` URIs. */
    @JvmStatic
    fun isValidPackageName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val trimmed = name.trim()
        if (trimmed.length > 255) return false
        return PACKAGE_NAME_REGEX.matches(trimmed)
    }

    /**
     * Builds the target external-storage document ID for the SAF picker:
     * - API 30–33: `primary:Android/data` (or `primary:Android/obb`)
     * - API 34+: `primary:Android/data/<pkg>` when a package is known, else `primary:Android/data`
     */
    @JvmStatic
    @JvmOverloads
    fun targetDocumentIdForPath(
        rawPath: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): String {
        val subdir = androidSubdirForPath(rawPath)
        val base = "${PRIMARY_PREFIX}Android/$subdir"
        if (!isAndroid14OrAbove(sdkInt)) return base
        val pkg = extractPackageName(rawPath)
        return if (pkg != null) "$base/$pkg" else base
    }

    /** Builds the target document ID for an explicit package name under `data` or `obb`. */
    @JvmStatic
    @JvmOverloads
    fun documentIdForPackage(
        packageName: String,
        subdir: String = "data",
    ): String? {
        val cleanPkg = packageName.trim()
        if (!isValidPackageName(cleanPkg)) return null
        val cleanSub = if (subdir.equals("obb", ignoreCase = true)) "obb" else "data"
        return "${PRIMARY_PREFIX}Android/$cleanSub/$cleanPkg"
    }

    /** Converts a `primary:...` external-storage document ID to a readable `/storage/emulated/0/...` path. */
    @JvmStatic
    fun displayPathForExternalDocId(docId: String?): String? {
        if (docId.isNullOrBlank()) return null
        if (!docId.startsWith(PRIMARY_PREFIX)) return null
        val rel = docId.substring(PRIMARY_PREFIX.length).trimStart('/')
        return if (rel.isEmpty()) EXTERNAL_ROOT_PREFIX else "$EXTERNAL_ROOT_PREFIX/$rel"
    }

    /** Converts a filesystem path under primary shared storage to its `primary:...` document ID. */
    @JvmStatic
    fun documentIdFromFsPath(rawPath: String?): String? {
        val norm = normalizePath(rawPath) ?: return null
        if (norm == EXTERNAL_ROOT_PREFIX) return PRIMARY_PREFIX
        val prefix = "$EXTERNAL_ROOT_PREFIX/"
        if (norm.startsWith(prefix)) {
            return PRIMARY_PREFIX + norm.substring(prefix.length)
        }
        return null
    }

    /**
     * Scores how well a granted [treeDocId] covers [targetDocId].
     * Returns `-1` when unrelated, or a higher integer for a more specific match.
     */
    @JvmStatic
    fun matchScoreForDocumentId(treeDocId: String?, targetDocId: String?): Int {
        if (treeDocId.isNullOrBlank() || targetDocId.isNullOrBlank()) return -1
        val tree = treeDocId.trimEnd('/')
        val target = targetDocId.trimEnd('/')
        if (tree.equals(target, ignoreCase = true)) return tree.length + 1000
        if (tree == PRIMARY_PREFIX.trimEnd(':') || tree == PRIMARY_PREFIX) {
            return if (target.startsWith(PRIMARY_PREFIX)) 0 else -1
        }
        val prefix = "$tree/"
        return if (target.length > prefix.length && target.startsWith(prefix, ignoreCase = true)) {
            tree.length
        } else {
            -1
        }
    }

    /** Returns the child path segments needed to walk from [treeDocId] down to [targetDocId]. */
    @JvmStatic
    fun relativeSegments(treeDocId: String?, targetDocId: String?): List<String>? {
        val score = matchScoreForDocumentId(treeDocId, targetDocId)
        if (score < 0 || treeDocId == null || targetDocId == null) return null
        val tree = treeDocId.trimEnd('/')
        val target = targetDocId.trimEnd('/')
        if (tree.equals(target, ignoreCase = true)) return emptyList()
        val remainder = if (tree == PRIMARY_PREFIX) {
            target.substring(PRIMARY_PREFIX.length)
        } else {
            target.substring(tree.length + 1)
        }
        if (remainder.isBlank()) return emptyList()
        return remainder.split('/').filter { it.isNotEmpty() }
    }

    /** Prevents `parentOf()` from navigating outside a granted tree root. */
    @JvmStatic
    fun isParentWithinTree(parentId: String?, rootId: String?): Boolean {
        if (parentId.isNullOrBlank()) return false
        if (rootId.isNullOrBlank()) return true
        val normParent = parentId.trimEnd('/')
        val normRoot = rootId.trimEnd('/')
        if (normParent == normRoot) return true
        return normParent.startsWith("$normRoot/")
    }

    /**
     * Checks whether the picked [pickedDocId] actually grants the requested `Android/data`
     * or `Android/obb` folder (or an exact package directory inside it).
     */
    @JvmStatic
    fun isBlockedAndroidDataSelection(pickedDocId: String?, requestedDocId: String?): Boolean {
        if (pickedDocId.isNullOrBlank()) return true
        val cleanPicked = pickedDocId.trimEnd('/')
        if (requestedDocId.isNullOrBlank()) {
            return !cleanPicked.startsWith(ANDROID_DATA_DOC_ID, ignoreCase = true) &&
                !cleanPicked.startsWith(ANDROID_OBB_DOC_ID, ignoreCase = true)
        }
        // Accept exact match, parent match (e.g., Android/data covers Android/data/com.pkg),
        // or a child package folder under the requested Android/data root.
        val coversRequested = matchScoreForDocumentId(cleanPicked, requestedDocId) >= 0
        if (coversRequested) {
            // Reject selecting the bare storage root ("primary:") when Android/data was requested,
            // because modern DocumentsUI silently falls back there or grants unrelated storage.
            return cleanPicked.equals(PRIMARY_PREFIX, ignoreCase = true) ||
                cleanPicked.equals("primary", ignoreCase = true)
        }
        return matchScoreForDocumentId(requestedDocId, cleanPicked) < 0
    }

    /** Builds the `DocumentsContract` document URI used as `EXTRA_INITIAL_URI`. */
    @JvmStatic
    fun buildInitialUri(documentId: String): Uri =
        DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, documentId)

    /**
     * Builds an `ACTION_OPEN_DOCUMENT_TREE` intent targeting [documentId].
     * Always launch this via `ActivityResultContracts.StartActivityForResult()`.
     */
    @JvmStatic
    fun createOpenDocumentTreeIntent(documentId: String): Intent {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, buildInitialUri(documentId))
            }
        }
        return intent
    }

    /** Returns `true` if a system DocumentsUI picker can handle `ACTION_OPEN_DOCUMENT_TREE`. */
    @JvmStatic
    fun isDocumentsPickerAvailable(context: Context?): Boolean {
        if (context == null) return false
        return try {
            val probe = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            probe.resolveActivity(context.packageManager) != null
        } catch (_: Exception) {
            false
        }
    }

    /** Validates that [treeUri] comes from external storage and covers [requestedDocId]. */
    @JvmStatic
    fun validatePickedTreeForAndroidData(
        treeUri: Uri?,
        requestedDocId: String?,
    ): PickValidationResult {
        if (treeUri == null) return PickValidationResult.BLOCKED_OR_WRONG_FOLDER
        if (!EXTERNAL_STORAGE_AUTHORITY.equals(treeUri.authority, ignoreCase = true)) {
            return PickValidationResult.UNSUPPORTED_PROVIDER
        }
        val docId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return PickValidationResult.BLOCKED_OR_WRONG_FOLDER
        }
        return if (isBlockedAndroidDataSelection(docId, requestedDocId)) {
            PickValidationResult.BLOCKED_OR_WRONG_FOLDER
        } else {
            PickValidationResult.VALID
        }
    }

    /**
     * Takes a persistable read/write permission for [treeUri], falling back to
     * read-only persistence if the provider does not grant write access.
     */
    @JvmStatic
    fun persistTreePermission(
        context: Context?,
        treeUri: Uri?,
        resultFlags: Int,
    ): PersistResult {
        if (context == null || treeUri == null) {
            return PersistResult(persisted = false, hasRead = false, hasWrite = false)
        }
        val resolver = context.contentResolver
        val rwFlags = resultFlags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        val desiredFlags = if (rwFlags == 0) {
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        } else {
            rwFlags
        }
        val wantWrite = (desiredFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0
        try {
            resolver.takePersistableUriPermission(treeUri, desiredFlags)
            return PersistResult(persisted = true, hasRead = true, hasWrite = wantWrite)
        } catch (_: SecurityException) {
            if (wantWrite) {
                try {
                    resolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    return PersistResult(persisted = true, hasRead = true, hasWrite = false)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return PersistResult(persisted = false, hasRead = true, hasWrite = wantWrite)
    }

    /** Returns all currently persisted readable tree URI permissions from `ContentResolver`. */
    @JvmStatic
    fun persistedTreePermissions(context: Context?): List<UriPermission> {
        if (context == null) return emptyList()
        return try {
            context.contentResolver.persistedUriPermissions.filter { perm ->
                perm.isReadPermission && try {
                    DocumentsContract.getTreeDocumentId(perm.uri) != null
                } catch (_: Exception) {
                    false
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Returns all currently persisted readable tree URIs as a list. */
    @JvmStatic
    fun persistedTreeUris(context: Context?): List<Uri> =
        persistedTreePermissions(context).map { it.uri }

    /** Finds the most specific persisted external-storage tree URI that covers [fsPath]. */
    @JvmStatic
    fun findBestPersistedTree(context: Context?, fsPath: String?): Uri? {
        if (context == null || fsPath.isNullOrBlank()) return null
        val targetDocId = documentIdFromFsPath(fsPath) ?: return null
        var bestUri: Uri? = null
        var bestScore = -1
        for (perm in persistedTreePermissions(context)) {
            val uri = perm.uri
            if (!EXTERNAL_STORAGE_AUTHORITY.equals(uri.authority, ignoreCase = true)) continue
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(uri)
            } catch (_: Exception) {
                continue
            }
            // Do not treat bare primary storage root as an Android/data grant on API 30+.
            if (isAndroidDataOrObbPath(fsPath) &&
                (treeDocId.equals(PRIMARY_PREFIX, ignoreCase = true) ||
                    treeDocId.equals("primary", ignoreCase = true))
            ) {
                continue
            }
            val score = matchScoreForDocumentId(treeDocId, targetDocId)
            if (score > bestScore) {
                bestScore = score
                bestUri = uri
            }
        }
        return bestUri
    }

    /** Fast check against `persistedUriPermissions` (no directory listing query). */
    @JvmStatic
    fun hasPersistedAccessForPath(context: Context?, fsPath: String?): Boolean =
        findBestPersistedTree(context, fsPath) != null

    /**
     * Resolves [fsPath] through an already-persisted SAF tree using fast
     * `DocumentsContract.buildChildDocumentsUriUsingTree()` queries.
     *
     * Must be called on a background thread.
     */
    @JvmStatic
    fun resolveSafDirForPath(context: Context?, fsPath: String?): SafFile? {
        if (context == null || fsPath.isNullOrBlank()) return null
        val treeUri = findBestPersistedTree(context, fsPath) ?: return null
        return resolveSafDirInTree(context, treeUri, fsPath)
    }

    /**
     * Resolves [fsPath] inside a specific granted [treeUri].
     * Returns the tree root when [fsPath] is `null` or matches the tree root directly.
     *
     * Must be called on a background thread.
     */
    @JvmStatic
    @JvmOverloads
    fun resolveSafDirInTree(
        context: Context?,
        treeUri: Uri?,
        fsPath: String? = null,
    ): SafFile? {
        if (context == null || treeUri == null) return null
        SafFs.init(context)
        val root = SafFs.treeRoot(treeUri) ?: return null
        if (fsPath.isNullOrBlank()) return root
        val targetDocId = documentIdFromFsPath(fsPath) ?: return root
        val segments = relativeSegments(root.docId, targetDocId) ?: return root
        if (segments.isEmpty()) return root
        return SafFs.resolveChildPath(root, segments) ?: root
    }

    /** Returns `true` if DocumentsUI previously reported permanent OS blocking on this device. */
    @JvmStatic
    fun isSafBlockedByOs(context: Context?): Boolean {
        if (context == null) return false
        return try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SAF_BLOCKED_BY_OS, false)
        } catch (_: Exception) {
            false
        }
    }

    /** Persists whether DocumentsUI blocked Android/data or Android/obb folder selection. */
    @JvmStatic
    fun markSafBlockedByOs(context: Context?, blocked: Boolean) {
        if (context == null) return
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SAF_BLOCKED_BY_OS, blocked)
                .apply()
        } catch (_: Exception) {
        }
    }

    /**
     * Lists matching installed-app package folders inside `Android/data` or `Android/obb`
     * directly for the main file pane when `File.listFiles()` returns empty or restricted
     * under Android 11–16 scoped storage.
     *
     * Prefers real `File(dir, pkg)` metadata (`lastModified()`, `exists()`) when readable
     * while returning [PackageFolderFile] instances so every row consistently behaves as
     * a directory. Must be called on a background thread.
     */
    @JvmStatic
    fun listInstalledPackageFolders(context: Context?, dir: File?): Array<File> {
        if (context == null || dir == null) return emptyArray()
        val pm = context.packageManager
        val apps: List<ApplicationInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        } catch (_: Exception) {
            return emptyArray()
        }
        val seen = HashSet<String>(apps.size)
        val folders = ArrayList<File>(apps.size)
        for (info in apps) {
            val pkg = info.packageName ?: continue
            if (!isValidPackageName(pkg) || !seen.add(pkg)) continue
            val candidate = File(dir, pkg)
            val realModified = try {
                candidate.lastModified()
            } catch (_: Exception) {
                0L
            }
            val realExists = try {
                candidate.exists()
            } catch (_: Exception) {
                false
            }
            // If direct stat works and says it is a directory, use the real File metadata;
            // otherwise wrap in PackageFolderFile so restricted Android 11-16 entries still
            // render and open cleanly as package folders.
            val useReal = try {
                realExists && candidate.isDirectory
            } catch (_: Exception) {
                false
            }
            folders.add(
                if (useReal) {
                    candidate
                } else {
                    PackageFolderFile(
                        parent = dir,
                        packageName = pkg,
                        cachedLastModified = realModified,
                        cachedExists = true,
                    )
                },
            )
        }
        folders.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        return folders.toTypedArray()
    }
}
