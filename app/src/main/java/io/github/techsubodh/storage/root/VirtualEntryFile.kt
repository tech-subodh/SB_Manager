package io.github.techsubodh.storage.root

import java.io.File

/**
 * Lightweight [File] representing a synthesized root (`/`), `/data`, or
 * `/data/app/...` entry when SELinux restricts `File.listFiles()` in non-root mode.
 *
 * Preserves real `lastModified()`, `length()`, and symlink metadata wherever the
 * underlying filesystem allows `stat()`, while carrying optional [packageName]
 * metadata so icon loaders can resolve app badges in O(1) without extra I/O.
 */
class VirtualEntryFile @JvmOverloads constructor(
    parent: File,
    name: String,
    private val dir: Boolean = true,
    private val cachedLastModified: Long = 0L,
    private val cachedLength: Long = 0L,
    private val cachedExists: Boolean = true,
    val isSymlink: Boolean = false,
    val symlinkTarget: String? = null,
    val packageName: String? = null,
    val posixMode: String? = null,
) : File(parent, name) {

    override fun isDirectory(): Boolean = dir

    override fun isFile(): Boolean = !dir

    override fun exists(): Boolean = cachedExists

    override fun lastModified(): Long = cachedLastModified

    override fun length(): Long = if (dir) 0L else cachedLength

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
