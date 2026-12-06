package com.masdien.musehub.core.relay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Giliran relay yang sedang streaming — tampilan live (v1.0.12).
 *
 * Masalah yang dipecahkan: satu giliran memakan ~60–90 detik
 * (koneksi native baru + model generate jawaban penuh) dan giliran
 * berjalan berurutan, jadi kartu anggota baru muncul saat giliran
 * SELESAI — jeda ~2 menit antar kartu terasa kosong. Engine SUDAH
 * mengirim teks parsial lewat [RelayRoundListener.onTurnProgress],
 * tapi tidak ada yang menampilkannya.
 *
 * Desain (sengaja minimal, jangan diperluas tanpa alasan):
 * - State live disimpan di holder proses-utama ini (in-memory
 *   StateFlow), BUKAN di RoomStore: teks parsial berubah berkali-kali
 *   per detik — menulisnya ke file tiap delta akan menghantam disk
 *   dan berkelahi dengan polling refresh 2 detik di RoomChatScreen.
 *   Service relay dan UI room hidup di proses utama yang sama, jadi
 *   holder proses-lokal cukup.
 * - [RelayService] mengisi holder dari callback listener engine
 *   (started → progress → finished). UI (RoomChatScreen) membaca
 *   flow dan merender kartu live SEBAGAI TAMBAHAN setelah item
 *   transkrip; entri final tetap datang dari store lewat polling.
 * - Kartu live disembunyikan saat entri final sudah masuk transkrip
 *   ([isTurnResolved]) — jadi tidak pernah ada duplikat kartu live +
 *   kartu final, dan tidak ada pertarungan dengan polling.
 * - Holder tidak pernah menyimpan secret/token/cookie — hanya
 *   roomId, slotId, nomor giliran, dan teks balasan yang memang
 *   tampil di transkrip.
 */
enum class LiveTurnState {
    /** Model masih mengetik — teks parsial bertambah. */
    STREAMING,

    /**
     * Giliran selesai — teks final, menunggu entri transkrip masuk
     * lewat polling (biasanya ≤2 detik). Kartu tetap tampil dengan
     * teks lengkap tanpa indikator mengetik sampai saat itu.
     */
    FINISHED,
}

data class LiveTurn(
    val roomId: String,
    val slotId: String,
    val turnNumber: Int,
    val text: String,
    val state: LiveTurnState,
    val startedAtMs: Long,
    val updatedAtMs: Long,
)

object LiveTurnStateHolder {

    /**
     * Kartu FINISHED yang lebih tua dari ini dianggap basi dan
     * disembunyikan UI — pengaman bila entri final tak kunjung masuk
     * transkrip (mis. store gagal ditulis).
     */
    const val FINISHED_STALE_MS = 10_000L

    private val _liveTurn = MutableStateFlow<LiveTurn?>(null)

    /** Giliran yang sedang/selesai streaming saat ini (null bila tidak ada). */
    val liveTurn: StateFlow<LiveTurn?> = _liveTurn.asStateFlow()

    /** Giliran baru dimulai — kartu live muncul dengan teks kosong. */
    fun started(roomId: String, slotId: String, turnNumber: Int) {
        val now = System.currentTimeMillis()
        _liveTurn.value = LiveTurn(
            roomId = roomId,
            slotId = slotId,
            turnNumber = turnNumber,
            text = "",
            state = LiveTurnState.STREAMING,
            startedAtMs = now,
            updatedAtMs = now,
        )
    }

    /**
     * Teks parsial kumulatif ("teks balasan sejauh ini") — hanya
     * berlaku untuk giliran yang sedang berjalan; progres basi
     * (room/slot lain, mis. callback terlambat) diabaikan.
     */
    fun progress(roomId: String, slotId: String, partialText: String) {
        _liveTurn.update { current ->
            if (current == null || current.roomId != roomId || current.slotId != slotId) {
                current
            } else {
                current.copy(text = partialText, updatedAtMs = System.currentTimeMillis())
            }
        }
    }

    /** Giliran selesai — teks dipertahankan sampai transkrip menyusul. */
    fun finished(roomId: String, slotId: String) {
        _liveTurn.update { current ->
            if (current == null || current.roomId != roomId || current.slotId != slotId) {
                current
            } else {
                current.copy(state = LiveTurnState.FINISHED, updatedAtMs = System.currentTimeMillis())
            }
        }
    }

    /** Hapus state live untuk satu room (dipakai bila room dihapus / reset). */
    fun clear(roomId: String) {
        _liveTurn.update { current ->
            if (current?.roomId == roomId) null else current
        }
    }

    /**
     * Apakah giliran [turn] sudah terselesaikan di transkrip [entries]?
     *
     * Terpenuhi bila ada entri yang timestamp-nya LEBIH BARU dari
     * giliran dimulai (perbandingan ketat `>`, bukan `>=`: pesan admin
     * pembuka round dicatat tepat sebelum giliran pertama dan bisa
     * berbagi milidetik yang sama — entri itu bukan hasil giliran) dan
     * entrinya adalah:
     * - balasan anggota itu sendiri (sender == slotId), ATAU
     * - catatan sistem apa pun selama giliran itu — kegagalan giliran
     *   ("Giliran X gagal") dan penolakan izin ("meminta izin") sama-
     *   sama dicatat engine sebagai entri sistem — KECUALI ganti
     *   leader ("Leader room diganti"), yang tidak ada hubungannya
     *   dengan giliran dan tidak boleh menyembunyikan kartu live.
     *
     * Entri dari giliran SEBELUMNYA oleh anggota yang sama tidak
     * terhitung: giliran berjalan sekuensial, jadi timestamp-nya selalu
     * lebih tua dari giliran ini.
     */
    fun isTurnResolved(
        turn: LiveTurn,
        entries: List<RelayRoom.TranscriptEntry>,
    ): Boolean {
        return entries.any { entry ->
            entry.timestamp > turn.startedAtMs && (
                entry.sender == turn.slotId ||
                    (entry.isAdmin && !entry.text.contains(LEADER_CHANGE_MARKER))
                )
        }
    }

    /** Kartu FINISHED yang sudah terlalu lama tanpa entri transkrip. */
    fun isStaleFinished(turn: LiveTurn, nowMs: Long = System.currentTimeMillis()): Boolean =
        turn.state == LiveTurnState.FINISHED && nowMs - turn.updatedAtMs > FINISHED_STALE_MS

    private const val LEADER_CHANGE_MARKER = "Leader room diganti"
}
