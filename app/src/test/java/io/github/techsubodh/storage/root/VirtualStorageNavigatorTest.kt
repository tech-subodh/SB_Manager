package io.github.techsubodh.storage.root

import io.github.techsubodh.util.io.PathGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualStorageNavigatorTest {

    @Test
    fun storageRootAndEmulatedClassification() {
        assertTrue(VirtualStorageNavigator.isStorageRoot("/storage"))
        assertTrue(VirtualStorageNavigator.isStorageRoot("/storage/"))
        assertFalse(VirtualStorageNavigator.isStorageRoot("/storage/emulated"))

        assertTrue(VirtualStorageNavigator.isStorageEmulatedRoot("/storage/emulated"))
        assertTrue(VirtualStorageNavigator.isStorageEmulatedRoot("/storage/emulated/"))
        assertFalse(VirtualStorageNavigator.isStorageEmulatedRoot("/storage/emulated/0"))
    }

    @Test
    fun upRowVisibilityHiddenOnlyAtFilesystemRoot() {
        assertFalse(VirtualStorageNavigator.shouldShowUpRow(false, "/"))
        assertFalse(VirtualStorageNavigator.shouldShowUpRow(false, "///"))
        assertTrue(VirtualStorageNavigator.shouldShowUpRow(false, "/storage"))
        assertTrue(VirtualStorageNavigator.shouldShowUpRow(false, "/storage/emulated"))
        assertTrue(VirtualStorageNavigator.shouldShowUpRow(false, "/storage/emulated/0"))
        assertTrue(VirtualStorageNavigator.shouldShowUpRow(false, "/data/app"))
        assertTrue(VirtualStorageNavigator.shouldShowUpRow(true, "/"))
    }

    @Test
    fun unrestrictedUpwardNavigationAllTheWayToRoot() {
        assertTrue(PathGuards.canStepUpTo("/storage/emulated/0/Download", "/storage/emulated/0", false, true, false))
        assertTrue(PathGuards.canStepUpTo("/storage/emulated/0", "/storage/emulated", false, false, false))
        assertTrue(PathGuards.canStepUpTo("/storage/emulated", "/storage", false, false, false))
        assertTrue(PathGuards.canStepUpTo("/storage", "/", false, false, false))
        assertFalse(PathGuards.canStepUpTo("/", "/", false, false, false))
        assertFalse(PathGuards.canStepUpTo("/", "/storage", false, false, false))
    }

    @Test
    fun userIdParsingAndNumericSorting() {
        assertEquals("0", VirtualStorageNavigator.parseEmulatedUserId("/storage/emulated/0"))
        assertEquals("999", VirtualStorageNavigator.parseEmulatedUserId("/storage/emulated/999/Android"))
        assertNull(VirtualStorageNavigator.parseEmulatedUserId("/storage/emulated"))
        assertNull(VirtualStorageNavigator.parseEmulatedUserId("/storage/ABCD-1234"))

        assertEquals("0", VirtualStorageNavigator.parseUserHandleId("UserHandle{0}"))
        assertEquals("999", VirtualStorageNavigator.parseUserHandleId("UserHandle{999}"))
        assertNull(VirtualStorageNavigator.parseUserHandleId("invalid"))

        assertEquals(
            listOf("0", "10", "11", "95", "999"),
            VirtualStorageNavigator.sortUserIds(listOf("999", "10", "0", "95", "11", "0", "bad")),
        )
    }
}
