package io.github.techsubodh.storage.saf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDataSafManagerTest {

    @Test
    fun normalizePathHandlesSdcardAndTrailingSlashes() {
        assertEquals("/storage/emulated/0", AndroidDataSafManager.normalizePath("/sdcard/"))
        assertEquals(
            "/storage/emulated/0/Android/data",
            AndroidDataSafManager.normalizePath("/sdcard/Android/data///"),
        )
        assertEquals(
            "/storage/emulated/0/Android/data/com.example.app",
            AndroidDataSafManager.normalizePath("/storage/emulated/0/Android/data/com.example.app/"),
        )
        assertNull(AndroidDataSafManager.normalizePath("   "))
        assertNull(AndroidDataSafManager.normalizePath(null))
    }

    @Test
    fun relativePathAndPackageExtraction() {
        assertEquals(
            "data",
            AndroidDataSafManager.relativePathUnderAndroid("/storage/emulated/0/Android/data"),
        )
        assertEquals(
            "data/com.example.app/files",
            AndroidDataSafManager.relativePathUnderAndroid("/sdcard/Android/data/com.example.app/files/"),
        )
        assertEquals(
            "obb/com.game.studio",
            AndroidDataSafManager.relativePathUnderAndroid("/storage/emulated/0/Android/obb/com.game.studio"),
        )
        assertNull(AndroidDataSafManager.relativePathUnderAndroid("/storage/emulated/0/Download"))
        assertEquals(
            "com.example.app",
            AndroidDataSafManager.extractPackageName("/storage/emulated/0/Android/data/com.example.app/files"),
        )
        assertNull(AndroidDataSafManager.extractPackageName("/storage/emulated/0/Android/data"))
        assertNull(AndroidDataSafManager.extractPackageName("/storage/emulated/0/Android/data/../secret"))
    }

    @Test
    fun packageNameValidationRejectsTraversalAndMalformedNames() {
        assertTrue(AndroidDataSafManager.isValidPackageName("com.example.app"))
        assertTrue(AndroidDataSafManager.isValidPackageName("io.github.tech_subodh.app2"))
        assertFalse(AndroidDataSafManager.isValidPackageName("com"))
        assertFalse(AndroidDataSafManager.isValidPackageName("../com.example"))
        assertFalse(AndroidDataSafManager.isValidPackageName("com.example/files"))
        assertFalse(AndroidDataSafManager.isValidPackageName("com.example app"))
        assertFalse(AndroidDataSafManager.isValidPackageName(""))
        assertFalse(AndroidDataSafManager.isValidPackageName(null))
    }

    @Test
    fun targetDocumentIdRespectsAndroidVersion() {
        assertEquals(
            "primary:Android/data",
            AndroidDataSafManager.targetDocumentIdForPath("/storage/emulated/0/Android/data", 30),
        )
        assertEquals(
            "primary:Android/data",
            AndroidDataSafManager.targetDocumentIdForPath(
                "/storage/emulated/0/Android/data/com.example.app/files",
                33,
            ),
        )
        assertEquals(
            "primary:Android/data/com.example.app",
            AndroidDataSafManager.targetDocumentIdForPath(
                "/storage/emulated/0/Android/data/com.example.app/files",
                34,
            ),
        )
        assertEquals(
            "primary:Android/obb",
            AndroidDataSafManager.targetDocumentIdForPath("/storage/emulated/0/Android/obb", 34),
        )
        assertEquals(
            "primary:Android/obb/com.game.studio",
            AndroidDataSafManager.targetDocumentIdForPath("/storage/emulated/0/Android/obb/com.game.studio", 35),
        )
    }

    @Test
    fun displayAndDocumentIdRoundTrip() {
        assertEquals(
            "/storage/emulated/0/Android/data/com.example.app/files",
            AndroidDataSafManager.displayPathForExternalDocId("primary:Android/data/com.example.app/files"),
        )
        assertEquals(
            "/storage/emulated/0",
            AndroidDataSafManager.displayPathForExternalDocId("primary:"),
        )
        assertNull(AndroidDataSafManager.displayPathForExternalDocId("ABCD-1234:Android/data"))
        assertEquals(
            "primary:Android/data/com.example.app",
            AndroidDataSafManager.documentIdFromFsPath("/sdcard/Android/data/com.example.app/"),
        )
        assertNull(AndroidDataSafManager.documentIdFromFsPath("/data/data/com.example.app"))
    }

    @Test
    fun matchScoreRelativeSegmentsAndParentGuard() {
        val exact = AndroidDataSafManager.matchScoreForDocumentId(
            "primary:Android/data/com.example.app",
            "primary:Android/data/com.example.app",
        )
        val ancestor = AndroidDataSafManager.matchScoreForDocumentId(
            "primary:Android/data",
            "primary:Android/data/com.example.app",
        )
        assertTrue(exact > ancestor)
        assertTrue(ancestor > 0)
        assertEquals(
            -1,
            AndroidDataSafManager.matchScoreForDocumentId(
                "primary:Android/data/com.other",
                "primary:Android/data/com.example.app",
            ),
        )
        assertEquals(
            listOf("com.example.app", "files"),
            AndroidDataSafManager.relativeSegments(
                "primary:Android/data",
                "primary:Android/data/com.example.app/files",
            ),
        )
        assertTrue(
            AndroidDataSafManager.isParentWithinTree(
                "primary:Android/data/com.example.app",
                "primary:Android/data",
            ),
        )
        assertTrue(
            AndroidDataSafManager.isParentWithinTree(
                "primary:Android/data",
                "primary:Android/data",
            ),
        )
        assertFalse(
            AndroidDataSafManager.isParentWithinTree(
                "primary:Android",
                "primary:Android/data",
            ),
        )
    }

    @Test
    fun blockedSelectionDetection() {
        assertFalse(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:Android/data",
                "primary:Android/data",
            ),
        )
        assertFalse(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:Android/data",
                "primary:Android/data/com.example.app",
            ),
        )
        assertFalse(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:Android/data/com.example.app",
                "primary:Android/data/com.example.app",
            ),
        )
        assertTrue(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:",
                "primary:Android/data",
            ),
        )
        assertTrue(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:Download",
                "primary:Android/data/com.example.app",
            ),
        )
        assertTrue(
            AndroidDataSafManager.isBlockedAndroidDataSelection(
                "primary:Android/data/com.other.app",
                "primary:Android/data/com.example.app",
            ),
        )
    }

    @Test
    fun rootSubfolderAndMediaContainerClassification() {
        assertTrue(AndroidDataSafManager.isAndroidDataOrObbRoot("/storage/emulated/0/Android/data"))
        assertTrue(AndroidDataSafManager.isAndroidDataOrObbRoot("/sdcard/Android/obb/"))
        assertFalse(AndroidDataSafManager.isAndroidDataOrObbRoot("/storage/emulated/0/Android/data/com.example.app"))
        assertFalse(AndroidDataSafManager.isAndroidDataOrObbRoot("/storage/emulated/0/Android/media"))

        assertTrue(AndroidDataSafManager.isAndroidPackageSubfolder("/storage/emulated/0/Android/data/com.example.app"))
        assertTrue(AndroidDataSafManager.isAndroidPackageSubfolder("/sdcard/Android/obb/com.game/files"))
        assertFalse(AndroidDataSafManager.isAndroidPackageSubfolder("/storage/emulated/0/Android/data"))
        assertFalse(AndroidDataSafManager.isAndroidPackageSubfolder("/storage/emulated/0/Android/media/com.whatsapp"))

        assertTrue(AndroidDataSafManager.isAndroidAppIconContainerDir("/storage/emulated/0/Android/data"))
        assertTrue(AndroidDataSafManager.isAndroidAppIconContainerDir("/storage/emulated/0/Android/obb"))
        assertTrue(AndroidDataSafManager.isAndroidAppIconContainerDir("/sdcard/Android/media/"))
        assertFalse(AndroidDataSafManager.isAndroidAppIconContainerDir("/storage/emulated/0/Android/data/com.example.app"))
        assertFalse(AndroidDataSafManager.isAndroidAppIconContainerDir("/storage/emulated/0/Download"))
    }

    @Test
    fun targetPackageDocumentIdAndVersionBadgeAndPackageFolderFile() {
        assertEquals(
            "primary:Android/data/com.example.app",
            AndroidDataSafManager.targetPackageDocumentId("/storage/emulated/0/Android/data/com.example.app/files"),
        )
        assertEquals(
            "primary:Android/obb/com.game.studio",
            AndroidDataSafManager.targetPackageDocumentId("/sdcard/Android/obb/com.game.studio"),
        )
        assertEquals(
            "primary:Android/data",
            AndroidDataSafManager.targetPackageDocumentId("/storage/emulated/0/Android/data"),
        )

        assertEquals("14", AndroidDataSafManager.formatAndroidVersionLabel("14"))
        assertEquals("15", AndroidDataSafManager.formatAndroidVersionLabel(" 15 "))
        assertEquals("14+", AndroidDataSafManager.formatAndroidVersionLabel(null))
        assertEquals("14+", AndroidDataSafManager.formatAndroidVersionLabel("  "))

        val fakeParent = java.io.File("/storage/emulated/0/Android/data")
        val pkgDir = PackageFolderFile(fakeParent, "com.example.app", 123456L, true)
        assertTrue(pkgDir.isDirectory)
        assertFalse(pkgDir.isFile)
        assertTrue(pkgDir.exists())
        assertEquals(123456L, pkgDir.lastModified())
        assertEquals(0L, pkgDir.length())
        assertEquals("com.example.app", pkgDir.name)
    }
}
