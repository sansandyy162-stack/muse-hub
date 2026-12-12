package com.masdien.musehub.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate auto-sync token senyap (v1.0.35, bug 3) — masuk akun tidak
 * boleh selalu memicu pindai Turbopack + unduh chunk di saat halaman
 * masih hydrate. Yang diuji di sini: keputusan murninya; pemicu JS
 * (`scheduleInitialSync` + `shouldAutoSync`) dibuktikan mock Node
 * dan uji live di HP.
 */
class TokenBridgeTest {

    @Test
    fun autoSyncWhenNeverChecked() {
        assertTrue(TokenBridge.decideAutoSync(lastCheckedAtMs = 0L, nowMs = 1_000_000L))
        assertTrue(TokenBridge.decideAutoSync(lastCheckedAtMs = -1L, nowMs = 1_000_000L))
    }

    @Test
    fun autoSyncSkippedWhenRecentlyChecked() {
        val now = 1_000_000L
        // Dicek 5 menit lalu — di bawah jeda 15 menit: lewati.
        assertFalse(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 5L * 60L * 1000L,
                nowMs = now,
            ),
        )
        // Dicek 14 menit lalu — masih di bawah jeda: lewati.
        assertFalse(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 14L * 60L * 1000L,
                nowMs = now,
            ),
        )
    }

    @Test
    fun autoSyncRunsWhenStale() {
        val now = 1_000_000L
        // Dicek 15 menit lalu — tepat di jeda: jalan.
        assertTrue(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 15L * 60L * 1000L,
                nowMs = now,
            ),
        )
        // Dicek 3 hari lalu: jalan.
        assertTrue(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 3L * 24L * 60L * 60L * 1000L,
                nowMs = now,
            ),
        )
    }

    @Test
    fun autoSyncRespectsCustomInterval() {
        val now = 1_000_000L
        assertFalse(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 1_000L,
                nowMs = now,
                minIntervalMs = 60_000L,
            ),
        )
        assertTrue(
            TokenBridge.decideAutoSync(
                lastCheckedAtMs = now - 61_000L,
                nowMs = now,
                minIntervalMs = 60_000L,
            ),
        )
    }
}
