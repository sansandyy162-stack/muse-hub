package com.masdien.musehub.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.13 — navigasi footer (murni JVM).
 *
 * Footer menggantikan drawer/sidebar: tepat 4 item, tujuan benar,
 * dan layar dalam (ruang relay, Native PoC, notifikasi) BUKAN
 * tujuan footer.
 */
class FooterNavTest {

    @Test
    fun footerHasExactlyFourItems() {
        assertEquals(4, Routes.FooterNav.ITEMS.size)
    }

    @Test
    fun footerRoutesAreDashboardMonitorFilesSettingsInOrder() {
        assertEquals(
            listOf(Routes.DASHBOARD, Routes.MONITOR, Routes.FILES, Routes.SETTINGS),
            Routes.FooterNav.ITEMS.map { it.route },
        )
    }

    @Test
    fun footerRoutesAreUnique() {
        assertEquals(
            Routes.FooterNav.ITEMS.size,
            Routes.FooterNav.ITEMS.map { it.route }.toSet().size,
        )
    }

    @Test
    fun footerLabelsAreNonBlank() {
        assertTrue(Routes.FooterNav.ITEMS.all { it.label.isNotBlank() })
    }

    @Test
    fun footerRoutesSetMatchesItems() {
        assertEquals(
            Routes.FooterNav.ITEMS.map { it.route }.toSet(),
            Routes.FooterNav.ROUTES,
        )
    }

    @Test
    fun footerExcludesInnerScreens() {
        // Ruang relay, Native PoC, dan notifikasi dibuka dari tempatnya
        // masing-masing (kartu Ruang Relay, Setting, lonceng) — bukan
        // dari footer.
        assertFalse(Routes.FooterNav.ROUTES.contains(Routes.ROOMS))
        assertFalse(Routes.FooterNav.ROUTES.contains(Routes.NATIVE_POC))
        assertFalse(Routes.FooterNav.ROUTES.contains(Routes.NOTIFICATIONS))
        assertFalse(Routes.FooterNav.ROUTES.contains(Routes.ROOM_CREATE))
        assertFalse(Routes.FooterNav.ROUTES.contains(Routes.ROOM_CHAT))
    }

    @Test
    fun existingRouteNamesAreUnchanged() {
        // Nama route yang sudah ada — terutama ruang relay — jangan
        // berubah (agen room paralel + deep link mengandalkannya).
        assertEquals("dashboard", Routes.DASHBOARD)
        assertEquals("files", Routes.FILES)
        assertEquals("notifications", Routes.NOTIFICATIONS)
        assertEquals("monitor", Routes.MONITOR)
        assertEquals("native_poc", Routes.NATIVE_POC)
        assertEquals("rooms", Routes.ROOMS)
        assertEquals("room_create", Routes.ROOM_CREATE)
        assertEquals("room/{roomId}", Routes.ROOM_CHAT)
        assertEquals("room/abc123", Routes.roomChat("abc123"))
    }
}
