package com.masdien.musehub.core.relay

/**
 * Logika murni gestur swipe-kiri-untuk-balas (v1.0.21, ala WhatsApp).
 *
 * Dipisah dari Compose supaya bisa diuji unit murni-JVM (harness
 * lokal + CI `testDebugUnitTest`): tidak ada dependensi Android /
 * Compose di file ini — hanya aritmetika offset dalam piksel.
 *
 * Aturan gestur (dipakai [ui.relay.SwipeToReplyKt]):
 * - Geser HANYA ke kiri: offset positif (ke kanan) dijepit ke 0.
 * - Lepas melewati ambang [TRIGGER_DP] → mode balas aktif.
 * - Lepas sebelum ambang → bubble kembali ke posisi semula.
 * - Offset tidak pernah melewati [MAX_DP] ke kiri.
 */
object SwipeReplyLogic {

    /** Ambang geser (dp) — lepas melewati ini → mode balas aktif. */
    const val TRIGGER_DP = 80f

    /** Geser maksimum yang diizinkan (dp) — bubble tidak lari lebih jauh. */
    const val MAX_DP = 120f

    /**
     * Jepit offset geser ke [-maxPx, 0]: hanya ke kiri, tidak pernah
     * ke kanan, tidak pernah melewati batas maksimum.
     */
    fun clampOffset(offsetPx: Float, maxPx: Float): Float =
        offsetPx.coerceIn(-maxPx, 0f)

    /**
     * True bila posisi lepas sudah melewati ambang → mode balas aktif.
     * Tepat di ambang (-thresholdPx) sudah terpicu.
     */
    fun shouldTriggerReply(offsetPx: Float, thresholdPx: Float): Boolean =
        offsetPx <= -thresholdPx

    /**
     * Progres affordance 0..1 — ikon balas memudar + membesar +
     * bergeser mengikuti jari seiring bubble digeser ke kiri.
     */
    fun progress(offsetPx: Float, thresholdPx: Float): Float =
        (-offsetPx / thresholdPx).coerceIn(0f, 1f)
}
