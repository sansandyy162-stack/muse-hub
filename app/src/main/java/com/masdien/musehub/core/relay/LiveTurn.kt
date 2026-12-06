package com.masdien.musehub.core.relay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Giliran relay yang sedang streaming — tampilan live (v1.0.12,
 * multi-slot sejak v1.0.13).
 *
 * Masalah yang dipecahkan (v1.0.12): satu giliran memakan ~60–90 detik
 * (koneksi native baru + model generate jawaban penuh) dan giliran
 * berjalan berurutan, jadi kartu anggota baru muncul saat giliran
 * SELESAI — jeda ~2 menit antar kartu terasa kosong. Engine SUDAH
 * mengirim teks parsial lewat [RelayRoundListener.onTurnProgress],
 * tapi tidak ada yang menampilkannya.
 *
 * v1.0.13 — ROOM PARALEL: satu round = satu siaran ke SEMUA anggota
 * sekaligus, tiap anggota streaming di koneksinya sendiri secara
 * konkuren. Holder lama hanya menampung SATU giliran (kartu giliran
 * kedua akan menimpa yang pertama) — holder kini menampung SATU
 * giliran PER SLOT ANGGOTA (map roomId+slotId -> giliran), dan
 * RoomChatScreen merender satu kartu streaming per anggota yang
 * sedang menulis, barengan.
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

    private fun key(roomId: String, slotId: String): String = "$roomId|$slotId"

    private val _liveTurns = MutableStateFlow<Map<String, LiveTurn>>(emptyMap())

    // Satu MutableStateFlow daftar (cerminan _liveTurns, urut waktu
    // mulai) — inilah yang diekspos ke UI supaya Compose cukup
    // collect satu flow dan menyaring per roomId. Map dipakai sebagai
    // sumber tulis per slot (update atomik per kunci); daftar dipakai
    // sebagai sumber baca (urut tampil). Keduanya diperbarui bersama
    // di [publish] supaya tidak pernah berbeda.
    private val _liveTurnList = MutableStateFlow<List<LiveTurn>>(emptyList())

    /** Semua giliran live saat ini, urut waktu mulai menaik. */
    val liveTurns: StateFlow<List<LiveTurn>> = _liveTurnList.asStateFlow()

    /** Giliran live satu room (urut waktu mulai menaik). */
    fun liveTurnsFor(roomId: String): List<LiveTurn> =
        _liveTurnList.value.filter { it.roomId == roomId }

    private fun publish() {
        // Dibaca dari _liveTurns SETELAH update selesai (bukan di
        // dalam lambda update — lambda bisa diulang CAS dan dua thread
        // bisa saling mendahului): daftar selalu cerminan map terbaru
        // pada saat pemanggilan, dan event berikutnya menyegarkan lagi.
        _liveTurnList.value = _liveTurns.value.values.sortedBy { it.startedAtMs }
    }

    /** Giliran baru dimulai — kartu live muncul dengan teks kosong. */
    fun started(roomId: String, slotId: String, turnNumber: Int) {
        val now = System.currentTimeMillis()
        val turn = LiveTurn(
            roomId = roomId,
            slotId = slotId,
            turnNumber = turnNumber,
            text = "",
            state = LiveTurnState.STREAMING,
            startedAtMs = now,
            updatedAtMs = now,
        )
        _liveTurns.update { current -> current + (key(roomId, slotId) to turn) }
        publish()
    }

    /**
     * Teks parsial kumulatif ("teks balasan sejauh ini") — hanya
     * berlaku untuk giliran slot itu yang sedang berjalan; progres
     * basi (room/slot lain, mis. callback terlambat) diabaikan.
     */
    fun progress(roomId: String, slotId: String, partialText: String) {
        _liveTurns.update { current ->
            val k = key(roomId, slotId)
            val turn = current[k] ?: return@update current
            current + (k to turn.copy(
                text = partialText,
                updatedAtMs = System.currentTimeMillis(),
            ))
        }
        publish()
    }

    /** Giliran selesai — teks dipertahankan sampai transkrip menyusul. */
    fun finished(roomId: String, slotId: String) {
        _liveTurns.update { current ->
            val k = key(roomId, slotId)
            val turn = current[k] ?: return@update current
            current + (k to turn.copy(
                state = LiveTurnState.FINISHED,
                updatedAtMs = System.currentTimeMillis(),
            ))
        }
        publish()
    }

    /** Hapus state live untuk satu room (dipakai bila room dihapus / reset). */
    fun clear(roomId: String) {
        _liveTurns.update { current ->
            current.filterKeys { it.substringBefore("|") != roomId }
        }
        publish()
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
     * - catatan sistem yang menyebut nama tampil anggota itu
     *   ([displayName]) — kegagalan gilirannya ("Giliran <nama>
     *   gagal") atau penolakan izin ("<nama> meminta izin").
     *
     * Pembatasan nama itu penting di mode PARALEL (v1.0.13): entri
     * sistem kegagalan SATU anggota tidak boleh menyembunyikan kartu
     * anggota LAIN yang masih streaming. Tanpa [displayName], hanya
     * balasan anggota itu sendiri yang terhitung.
     *
     * Entri dari giliran SEBELUMNYA oleh anggota yang sama tidak
     * terhitung: giliran berjalan paralel per round, jadi entri ronde
     * lalu timestamp-nya selalu lebih tua dari giliran ini.
     */
    fun isTurnResolved(
        turn: LiveTurn,
        entries: List<RelayRoom.TranscriptEntry>,
        displayName: String? = null,
    ): Boolean {
        return entries.any { entry ->
            entry.timestamp > turn.startedAtMs && (
                entry.sender == turn.slotId ||
                    (entry.isAdmin && displayName != null &&
                        entry.text.contains(displayName))
                )
        }
    }

    /** Kartu FINISHED yang sudah terlalu lama tanpa entri transkrip. */
    fun isStaleFinished(turn: LiveTurn, nowMs: Long = System.currentTimeMillis()): Boolean =
        turn.state == LiveTurnState.FINISHED && nowMs - turn.updatedAtMs > FINISHED_STALE_MS
}
