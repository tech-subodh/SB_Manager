package io.github.techsubodh.storage.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VirtualRootExplorerTest {

    @Test
    fun pathClassificationHelpers() {
        assertTrue(VirtualRootExplorer.isRootPath("/"))
        assertTrue(VirtualRootExplorer.isRootPath("///"))
        assertFalse(VirtualRootExplorer.isRootPath("/data"))

        assertTrue(VirtualRootExplorer.isDataRoot("/data"))
        assertTrue(VirtualRootExplorer.isDataRoot("/data/"))
        assertFalse(VirtualRootExplorer.isDataRoot("/data/app"))

        assertTrue(VirtualRootExplorer.isDataAppRoot("/data/app"))
        assertTrue(VirtualRootExplorer.isDataAppRoot("/data/app/"))
        assertFalse(VirtualRootExplorer.isDataAppRoot("/data/app/~~abc=="))

        assertTrue(VirtualRootExplorer.isInsideDataApp("/data/app/~~abc==/com.example-1==/base.apk"))
        assertTrue(VirtualRootExplorer.isDataAppPath("/data/app"))
        assertTrue(VirtualRootExplorer.isDataAppPath("/data/app/~~abc=="))
        assertFalse(VirtualRootExplorer.isDataAppPath("/storage/emulated/0"))
    }

    @Test
    fun protectedReadOnlyPathsMatchSystemAndData() {
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/system"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/system/build.prop"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/system_ext/priv-app"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/product/app"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/vendor/lib64"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/etc/hosts"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/proc/cpuinfo"))
        assertTrue(VirtualRootExplorer.isProtectedReadOnlyPath("/data/app/~~hash==/com.app-hash==/base.apk"))

        assertFalse(VirtualRootExplorer.isProtectedReadOnlyPath("/storage/emulated/0/Download"))
        assertFalse(VirtualRootExplorer.isProtectedReadOnlyPath("/sdcard/Documents"))
    }

    @Test
    fun parsesModernTwoLevelAndLegacyFlatDataAppPaths() {
        val modern = VirtualRootExplorer.parseDataAppSourceDir(
            "/data/app/~~k3hYNxs2ZwGrMuwvHg==/com.zhiliaoapp.musically.go-vuCrsLl49r7lhg==/base.apk",
        )
        assertNotNull(modern)
        assertTrue(modern!!.isTwoLevel)
        assertEquals("~~k3hYNxs2ZwGrMuwvHg==", modern.topDirName)
        assertEquals("/data/app/~~k3hYNxs2ZwGrMuwvHg==", modern.topDirPath)
        assertEquals("com.zhiliaoapp.musically.go-vuCrsLl49r7lhg==", modern.childDirName)
        assertEquals(
            "/data/app/~~k3hYNxs2ZwGrMuwvHg==/com.zhiliaoapp.musically.go-vuCrsLl49r7lhg==",
            modern.childDirPath,
        )

        val flat = VirtualRootExplorer.parseDataAppSourceDir(
            "/data/app/com.example.app-1/base.apk",
        )
        assertNotNull(flat)
        assertFalse(flat!!.isTwoLevel)
        assertEquals("com.example.app-1", flat.topDirName)
        assertEquals("/data/app/com.example.app-1", flat.topDirPath)
        assertNull(flat.childDirName)
        assertEquals("/data/app/com.example.app-1", flat.childDirPath)

        assertNull(VirtualRootExplorer.parseDataAppSourceDir("/system/app/Settings/Settings.apk"))
        assertNull(VirtualRootExplorer.parseDataAppSourceDir(null))
        assertNull(VirtualRootExplorer.parseDataAppSourceDir(""))
    }

    @Test
    fun extractsPackageNamesAndVirtualEntryMetadata() {
        assertEquals(
            "com.zhiliaoapp.musically.go",
            VirtualRootExplorer.extractPackageFromDirName("com.zhiliaoapp.musically.go-vuCrsLl49r7lhg=="),
        )
        assertEquals(
            "com.example.app",
            VirtualRootExplorer.extractPackageFromDirName("com.example.app-1"),
        )
        assertNull(VirtualRootExplorer.extractPackageFromDirName("~~randomHash=="))
        assertNull(VirtualRootExplorer.extractPackageFromDirName(null))

        val dirEntry = VirtualEntryFile(
            parent = File("/"),
            name = "etc",
            dir = true,
            cachedLastModified = 1234L,
            cachedExists = true,
            isSymlink = true,
            symlinkTarget = "/system/etc",
        )
        assertTrue(dirEntry.isDirectory)
        assertFalse(dirEntry.isFile)
        assertTrue(dirEntry.isSymlink)
        assertEquals("/system/etc", dirEntry.symlinkTarget)
        assertEquals(1234L, dirEntry.lastModified())
        assertEquals(0L, dirEntry.length())

        val apkEntry = VirtualEntryFile(
            parent = File("/data/app/~~abc==/com.example.app-1=="),
            name = "base.apk",
            dir = false,
            cachedLastModified = 5678L,
            cachedLength = 5_430_000L,
            packageName = "com.example.app",
            posixMode = "-rw-r--r--",
        )
        assertFalse(apkEntry.isDirectory)
        assertTrue(apkEntry.isFile)
        assertEquals(5_430_000L, apkEntry.length())
        assertEquals("com.example.app", apkEntry.packageName)
        assertEquals("-rw-r--r--", apkEntry.posixMode)
    }
}
