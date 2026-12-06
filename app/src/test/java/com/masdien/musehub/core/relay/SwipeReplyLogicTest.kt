package com.masdien.musehub.core.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test logika murni gestur swipe-kiri-untuk-balas (v1.0.21).
 * UI Compose-nya (modifier + affordance) hanya dibuktikan CI —
 * yang diuji di sini adalah aturan pemicu yang menentukan perilaku:
 * arah, ambang, jepit, dan progres.
 */
class SwipeReplyLogicTest {

    @Test
    fun clampOffset_geserKiriDalamBatas_dipertahankan() {
        assertEquals(-50f, SwipeReplyLogic.clampOffset(-50f, 120f), 0.001f)
    }

    @Test
    fun clampOffset_geserKanan_dijepitKeNol() {
        assertEquals(0f, SwipeReplyLogic.clampOffset(30f, 120f), 0.001f)
    }

    @Test
    fun clampOffset_lewatMaks_dijepitKeMaks() {
        assertEquals(-120f, SwipeReplyLogic.clampOffset(-200f, 120f), 0.001f)
    }

    @Test
    fun clampOffset_nol_tetapNol() {
        assertEquals(0f, SwipeReplyLogic.clampOffset(0f, 120f), 0.001f)
    }

    @Test
    fun shouldTriggerReply_tepatDiAmbang_terpicu() {
        assertTrue(SwipeReplyLogic.shouldTriggerReply(-80f, 80f))
    }

    @Test
    fun shouldTriggerReply_lewatAmbang_terpicu() {
        assertTrue(SwipeReplyLogic.shouldTriggerReply(-120f, 80f))
    }

    @Test
    fun shouldTriggerReply_diBawahAmbang_tidakTerpicu() {
        assertFalse(SwipeReplyLogic.shouldTriggerReply(-79f, 80f))
    }

    @Test
    fun shouldTriggerReply_tanpaGeser_tidakTerpicu() {
        assertFalse(SwipeReplyLogic.shouldTriggerReply(0f, 80f))
    }

    @Test
    fun shouldTriggerReply_geserKanan_tidakTerpicu() {
        assertFalse(SwipeReplyLogic.shouldTriggerReply(50f, 80f))
    }

    @Test
    fun progress_tanpaGeser_nol() {
        assertEquals(0f, SwipeReplyLogic.progress(0f, 80f), 0.001f)
    }

    @Test
    fun progress_setengahAmbang_setengah() {
        assertEquals(0.5f, SwipeReplyLogic.progress(-40f, 80f), 0.001f)
    }

    @Test
    fun progress_tepatAmbang_satu() {
        assertEquals(1f, SwipeReplyLogic.progress(-80f, 80f), 0.001f)
    }

    @Test
    fun progress_lewatAmbang_dijepitSatu() {
        assertEquals(1f, SwipeReplyLogic.progress(-200f, 80f), 0.001f)
    }

    @Test
    fun progress_geserKanan_nol() {
        assertEquals(0f, SwipeReplyLogic.progress(50f, 80f), 0.001f)
    }
}
