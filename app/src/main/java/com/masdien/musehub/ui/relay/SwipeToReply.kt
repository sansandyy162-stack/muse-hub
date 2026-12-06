package com.masdien.musehub.ui.relay

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.relay.SwipeReplyLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Gestur swipe-kiri-untuk-balas ala WhatsApp (v1.0.21).
 *
 * Dipasang pada BUBBLE (bukan pada kolom isi), supaya pointer input
 * parent jalan dulu sebelum `combinedClickable` anak (tekan lama):
 * - Geser horizontal melewati touch slop → gestur ini yang menang,
 *   long-press batal (tidak ada menu yang tiba-tiba muncul).
 * - Diam / geser vertikal → gestur ini tidak mengonsumsi apa-apa:
 *   tekan lama tetap jalan, scroll vertikal LazyColumn tetap mulus,
 *   ketuk tautan tetap jalan.
 * - `detectHorizontalDragGestures` hanya mendeteksi arah horizontal;
 *   gerakan vertikal melewati slop membatalkan deteksi dan diserahkan
 *   ke scroll daftar.
 *
 * Affordance: ikon balas dalam lingkaran di ujung kanan baris bubble
 * — hanya tampil saat bubble digeser (progres > 0), memudar +
 * membesar + bergeser mengikuti jari.
 */

/** Durasi animasi bubble kembali ke posisi semula (ms). */
private const val SWIPE_BACK_MS = 200

/** Jarak geser masuk affordance dari kanan (dp) — 0 saat progres penuh. */
private const val AFFORDANCE_SLIDE_DP = 40f

/**
 * State gestur per bubble (satu instance per kartu, via
 * [rememberSwipeReplyState]). Offset hidup di [Animatable] supaya
 * kembali ke posisi semula dengan animasi; akumulasi geser disimpan
 * di variabel lokal blok pointerInput (sinkron, tanpa race) lalu
 * dicerminkan ke Animatable.
 */
class SwipeReplyState(
    val offset: Animatable<Float, AnimationVector1D>,
    val thresholdPx: Float,
    val maxPx: Float,
) {
    /** Progres affordance 0..1 — dihitung dari offset saat ini. */
    val progress: Float
        get() = SwipeReplyLogic.progress(offset.value, thresholdPx)
}

@Composable
fun rememberSwipeReplyState(): SwipeReplyState {
    val density = LocalDensity.current
    val thresholdPx = with(density) { SwipeReplyLogic.TRIGGER_DP.dp.toPx() }
    val maxPx = with(density) { SwipeReplyLogic.MAX_DP.dp.toPx() }
    val offset = remember { Animatable(0f) }
    return remember(thresholdPx, maxPx) { SwipeReplyState(offset, thresholdPx, maxPx) }
}

/**
 * Gestur swipe-kiri-untuk-balas. Pasang SETELAH `.offset { ... }`
 * pada bubble, SEBELUM `.background(...)` — urutan modifier tidak
 * memengaruhi konsumsi pointer (parent jalan dulu), tapi menempel
 * pada bubble memastikan hanya sentuhan di bubble yang memicu gestur
 * (bukan ruang kosong di barisnya).
 *
 * [scope] adalah scope coroutine komposisi (dari
 * `rememberCoroutineScope()` di kartu) — dipakai untuk animasi
 * kembali; `PointerInputScope` sendiri BUKAN CoroutineScope, jadi
 * animasi tidak bisa di-launch dari dalam blok pointerInput.
 *
 * Saat lepas melewati ambang: [onReply] dipanggil (mode balas yang
 * SAMA PERSIS seperti tekan lama → [Balas] — pemakaian ulang jalur
 * yang sama, bukan jalur balas kedua), lalu bubble beranimasi kembali.
 * Saat lepas sebelum ambang / gestur batal: bubble kembali tanpa
 * memicu apa-apa.
 */
fun Modifier.swipeLeftToReply(
    state: SwipeReplyState,
    scope: CoroutineScope,
    onReply: () -> Unit,
): Modifier = this.pointerInput(state) {
    // Akumulasi geser sinkron (bukan baca offset.value di tiap
    // event — launch snapTo bisa tertinggal satu frame dan
    // mengulang delta dari nilai basi).
    var accumulated = 0f
    detectHorizontalDragGestures(
        onDragEnd = {
            if (SwipeReplyLogic.shouldTriggerReply(accumulated, state.thresholdPx)) {
                onReply()
            }
            accumulated = 0f
            scope.launch { state.offset.animateTo(0f, tween(SWIPE_BACK_MS)) }
        },
        onDragCancel = {
            accumulated = 0f
            scope.launch { state.offset.animateTo(0f, tween(SWIPE_BACK_MS)) }
        },
        onHorizontalDrag = { change, dragAmount ->
            change.consume()
            accumulated = SwipeReplyLogic.clampOffset(
                accumulated + dragAmount,
                state.maxPx,
            )
            scope.launch { state.offset.snapTo(accumulated) }
        },
    )
}

/**
 * Affordance balas — ikon balas dalam lingkaran, di ujung kanan baris
 * bubble (di belakang bubble; terlihat saat bubble digeser ke kiri).
 * Alpha + skala + posisi mengikuti [progress] (0 = tersembunyi,
 * 1 = penuh).
 */
@Composable
fun SwipeReplyAffordance(progress: Float) {
    Box(
        modifier = Modifier
            .graphicsLayer {
                alpha = progress
                val scale = 0.6f + 0.4f * progress
                scaleX = scale
                scaleY = scale
                // Geser masuk dari kanan mengikuti jari: 40dp saat
                // progres 0, 0 saat progres penuh.
                translationX = (1f - progress) * AFFORDANCE_SLIDE_DP.dp.toPx()
            }
            .size(36.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.Reply,
            contentDescription = "Balas",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}
