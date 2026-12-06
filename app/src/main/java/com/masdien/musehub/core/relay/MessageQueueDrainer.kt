package com.masdien.musehub.core.relay

/**
 * Penguras antrean pesan admin (v1.0.19 — HAPUS pembatasan kirim).
 *
 * Aturan: admin boleh kirim kapan saja, termasuk saat round sedang
 * berjalan — pesan itu langsung tampil di transkrip dan masuk antrean
 * ([RelayRoomManager.sendAdminMessage]). Begitu ada round kosong,
 * penguras ini mengambil pesan antrean TERTUA di semua room (FIFO
 * global, tertua dulu — [RelayRoomManager.takeOldestPending]) dan
 * menjalankannya sebagai satu round penuh ([RelayEngine.startRound]
 * dengan `recordAdminMessage = false`, karena pesannya SUDAH dicatat
 * di transkrip sejak dikirim).
 *
 * - Satu round dalam satu waktu (keputusan R2) TETAP dijaga:
 *   penguras memanggil [RelayEngine.startRound] yang bersifat
 *   blocking — round berikutnya baru dimulai setelah round
 *   sebelumnya selesai. Penguras HANYA dipanggil dari SATU thread
 *   worker ([RelayService] — foreground service); jangan panggil
 *   dari dua thread sekaligus.
 * - Round yang selesai normal (COMPLETED) → lanjut ke pesan antrean
 *   berikutnya. Room yang ternyata dihapus di tengah jalan
 *   (ROOM_NOT_FOUND) → lewati, lanjut ke antrean room lain.
 * - Round yang DIHENTIKAN user ([RelayRoundOutcome.STOPPED]) →
 *   BERHENTI menguras, sisakan antrean apa adanya — user yang
 *   menekan Berhenti tidak mau ada round baru yang langsung jalan.
 *   Antrean yang tersisa diproses pemicu berikutnya (kirim baru /
 *   aplikasi dibuka lagi / layar room memeriksa berkala).
 * - [RelayRoundOutcome.ALREADY_RUNNING] (seharusnya tidak terjadi
 *   karena penguras satu-satunya pemanggil — tapi balapan start
 *   service ganda tetap mungkin) → pesan dikembalikan ke DEPAN
 *   antrean room-nya (bukan ke belakang) lalu berhenti.
 * - Exception dari engine TIDAK BOLEH membunuh penguras dengan
 *   diam-diam: dicatat sebagai entri sistem di room itu, lalu
 *   berhenti menguras.
 *
 * MURNI JVM (tanpa Context Android) supaya bisa di-unit-test:
 * [RelayRoomManager] + [RelayEngine] disuntik; [RelayService] hanya
 * memanggil [drain] dari thread worker-nya.
 */
class MessageQueueDrainer(
    private val manager: RelayRoomManager,
    private val engine: RelayEngine,
) {

    /**
     * Kuras antrean sampai kosong / berhenti (lihat aturan di atas).
     * BLOCKING — panggil di luar main thread. Return jumlah round
     * yang BERHASIL dijalankan sampai selesai (COMPLETED).
     */
    fun drain(
        listener: RelayRoundListener? = null,
        maxTurns: Int = RelayEngine.DEFAULT_MAX_TURNS,
    ): Int {
        var roundsCompleted = 0
        while (true) {
            val next = manager.takeOldestPending() ?: return roundsCompleted
            val (roomId, pending) = next
            val result = try {
                engine.startRound(
                    roomId = roomId,
                    adminMessage = pending.text,
                    maxTurns = maxTurns,
                    listener = listener,
                    // Pesan SUDAH di transkrip sejak dikirim
                    // (sendAdminMessage) — jangan dicatat dua kali.
                    recordAdminMessage = false,
                    // v1.0.20 — balasan + lampiran diteruskan apa
                    // adanya: balasan hanya dijawab anggota yang
                    // pesannya dibalas (tanpa @mention); catatan
                    // lampiran masuk konteks prompt.
                    replyToSlotId = pending.replyToSlotId,
                    replyToText = pending.replyToText,
                    attachmentNote = pending.attachmentNote,
                )
            } catch (e: Exception) {
                // Engine tidak boleh membunuh penguras dengan
                // exception — catat sebagai entri sistem, lalu
                // berhenti menguras (antrean tersisa aman di store).
                runCatching {
                    manager.appendMessage(
                        roomId, RelayRoom.SENDER_ADMIN,
                        "[Sistem] Antrean berhenti karena kesalahan tak terduga: " +
                            (e.message ?: e.javaClass.simpleName),
                    )
                }
                return roundsCompleted
            }
            when (result.outcome) {
                RelayRoundOutcome.COMPLETED -> {
                    roundsCompleted++
                    continue
                }
                RelayRoundOutcome.ROOM_NOT_FOUND -> {
                    // Room dihapus di tengah jalan — antrean room itu
                    // ikut terhapus; lanjut ke antrean room lain.
                    continue
                }
                RelayRoundOutcome.ALREADY_RUNNING -> {
                    // Balapan start ganda: kembalikan pesan ke DEPAN
                    // antrean room-nya (tetap pertama dijawab
                    // berikutnya), lalu berhenti.
                    manager.requeueFront(roomId, pending)
                    return roundsCompleted
                }
                RelayRoundOutcome.STOPPED -> {
                    // User menekan Berhenti — jangan langsung
                    // menjalankan round baru; sisakan antrean.
                    return roundsCompleted
                }
            }
        }
    }
}
