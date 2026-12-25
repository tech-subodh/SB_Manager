package io.github.techsubodh.storage.saf

import java.io.File

/**
 * Lightweight [File] representing an installed-app package folder inside
 * `Android/data` or `Android/obb` when strict Android 11–16 scoped storage
 * blocks `File.listFiles()` on the parent directory.
 *
 * Ensures adapters, sorters, and icon loaders consistently treat the entry as
 * a directory while preserving real `lastModified()` timestamps whenever the
 * underlying filesystem allows `stat()`.
 */
class PackageFolderFile @JvmOverloads constructor(
    parent: File,
    val packageName: String,
    private val cachedLastModified: Long = 0L,
    private val cachedExists: Boolean = true,
) : File(parent, packageName) {

    override fun isDirectory(): Boolean = true

    override fun isFile(): Boolean = false

    override fun exists(): Boolean = cachedExists

    override fun lastModified(): Long = cachedLastModified

    override fun length(): Long = 0L

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
