package com.masdien.musehub.core.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.masdien.musehub.MainActivity
import com.masdien.musehub.R
import kotlin.concurrent.thread

/**
 * Foreground service round relay (R2 — v1.0.9).
 *
 * KEPUTUSAN MEKANISME BACKGROUND (R2):
 * - Dipilih **foreground service** (`foregroundServiceType="dataSync"`),
 *   BUKAN WorkManager: repo ini tidak memakai WorkManager sama sekali
 *   (menambah dependensi baru hanya untuk ini terlalu berat), dan
 *   round relay adalah pekerjaan yang DIMINTA USER dari UI room
 *   (bukan tugas terjadwal) — foreground service memberi notifikasi
 *   berjalan yang bisa dihentikan user dari notifikasi itu sendiri.
 *   WorkManager expedited juga punya batas ~10 menit; satu round
 *   (10 giliran × ~90 dtk streaming) bisa jauh lebih lama.
 * - Service hidup di PROSES UTAMA (bukan `:acc_*`): [RelayEngine]
 *   + [RoomStore] dipakai bersama UI (R3 membaca
 *   `roundStatus`/transkrip dari store yang sama), dan cookie tiap
 *   akun dibaca dari file WebView `:acc_*` oleh
 *   [NativeRelayMemberSender] — pola yang sama seperti layar
 *   diagnostik Native PoC (juga proses utama).
 * - Round survive rotasi / pindah layar karena engine hidup di
 *   service (bukan Activity); status round tersimpan di Room
 *   ([RelayRoom.RoundStatus]) dan transkrip ditulis ke store tiap
 *   giliran selesai, jadi UI (R3) cukup membaca ulang store.
 * - Round HANYA dimulai dari UI foreground (R3 memanggil
 *   [startRound]) — Android 12+ membatasi start foreground service
 *   dari background; jangan panggil [startRound] dari cron/worker.
 * - [stopRound] (dari UI / aksi notifikasi) menghentikan round pada
 *   batas giliran berikutnya: giliran yang sedang streaming
 *   diselesaikan dulu (balasannya tetap dicatat), lalu round berhenti.
 * - v1.0.13 — round PARALEL: semua anggota streaming barengan, jadi
 *   callback listener engine ([RelayRoundListener]) bisa datang dari
 *   beberapa thread giliran sekaligus — [LiveTurnStateHolder] sudah
 *   multi-slot (satu kartu live per anggota) dan update-nya atomik
 *   per slot, jadi callback konkuren aman diteruskan apa adanya.
 *   Notifikasi menyebut anggota yang terakhir mulai/selesai; daftar
 *   lengkap yang sedang menulis ada di spanduk layar room.
 *
 * Service berhenti sendiri ([stopSelf]) begitu round selesai /
 * dihentikan; bila sistem membunuh service di tengah round, status
 * room tetap RUNNING di store sampai round berikutnya dimulai —
 * R3 menampilkan status itu apa adanya (tidak ada pemulihan otomatis
 * round yang terpotong; user memulai round baru).
 */
class RelayService : Service() {

    companion object {
        const val ACTION_START_ROUND = "com.masdien.musehub.relay.START_ROUND"
        const val ACTION_STOP_ROUND = "com.masdien.musehub.relay.STOP_ROUND"

        const val EXTRA_ROOM_ID = "roomId"
        const val EXTRA_ADMIN_MESSAGE = "adminMessage"
        const val EXTRA_MAX_TURNS = "maxTurns"

        private const val NOTIFICATION_ID = 2100
        private const val CHANNEL_ID = "relay_round"
        private const val CHANNEL_NAME = "Relay room berjalan"

        /** Mulai satu round (dari UI room, R3). */
        fun startRound(
            context: Context,
            roomId: String,
            adminMessage: String,
            maxTurns: Int = RelayEngine.DEFAULT_MAX_TURNS,
        ) {
            val intent = Intent(context, RelayService::class.java).apply {
                action = ACTION_START_ROUND
                putExtra(EXTRA_ROOM_ID, roomId)
                putExtra(EXTRA_ADMIN_MESSAGE, adminMessage)
                putExtra(EXTRA_MAX_TURNS, maxTurns)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Hentikan round yang berjalan di [roomId] (dari UI / notifikasi). */
        fun stopRound(context: Context, roomId: String) {
            val intent = Intent(context, RelayService::class.java).apply {
                action = ACTION_STOP_ROUND
                putExtra(EXTRA_ROOM_ID, roomId)
            }
            context.startService(intent)
        }
    }

    private lateinit var engine: RelayEngine
    private lateinit var manager: RelayRoomManager

    /** RoomId round yang sedang dijalankan service ini (null bila idle). */
    @Volatile
    private var runningRoomId: String? = null

    override fun onCreate() {
        super.onCreate()
        manager = RelayRoomManager.forContext(applicationContext)
        engine = RelayEngine.forContext(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ROUND -> {
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
                if (roomId != null) engine.stopRound(roomId)
                if (!engine.isRunning) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_ROUND -> {
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
                val adminMessage = intent.getStringExtra(EXTRA_ADMIN_MESSAGE)
                val maxTurns = intent.getIntExtra(
                    EXTRA_MAX_TURNS, RelayEngine.DEFAULT_MAX_TURNS,
                )
                if (roomId.isNullOrBlank() || adminMessage.isNullOrBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (engine.isRunning) {
                    // Satu round dalam satu waktu (keputusan R2) — jangan
                    // timpa round yang sedang berjalan.
                    updateNotification("Round lain sedang berjalan — tunggu selesai.")
                    return START_NOT_STICKY
                }
                runningRoomId = roomId
                val roomName = manager.getRoom(roomId)?.name ?: roomId
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Room \"$roomName\" — round dimulai…", roomId),
                )
                thread(name = "relay-round-$roomId", start = true) {
                    try {
                        engine.startRound(
                            roomId, adminMessage, maxTurns,
                            listener = object : RelayRoundListener {
                                override fun onTurnStarted(
                                    roomId: String, slotId: String, turnNumber: Int,
                                ) {
                                    // v1.0.12 — tampilan streaming live:
                                    // kartu giliran muncul di UI begitu
                                    // giliran dimulai.
                                    LiveTurnStateHolder.started(roomId, slotId, turnNumber)
                                    val name = manager.displayNameFor(slotId)
                                    updateNotification(
                                        "Room \"$roomName\" — giliran $name " +
                                            "(giliran $turnNumber)…",
                                    )
                                }

                                override fun onTurnProgress(
                                    roomId: String, slotId: String, partialText: String,
                                ) {
                                    // v1.0.12 — teks parsial kumulatif
                                    // diteruskan ke holder (UI merendernya
                                    // live di kartu giliran).
                                    LiveTurnStateHolder.progress(roomId, slotId, partialText)
                                }

                                override fun onTurnFinished(
                                    roomId: String, slotId: String, turnsCompleted: Int,
                                ) {
                                    // v1.0.12 — tandai selesai, tapi JANGAN
                                    // clear holder di sini: UI menyembunyikan
                                    // kartu live saat entri final sudah masuk
                                    // transkrip (≤2 dtk lewat polling), jadi
                                    // tidak ada jeda kartu hilang sebelum
                                    // kartu final muncul. Bila UI tidak
                                    // terbuka, state FINISHED tetap tersimpan
                                    // dan diganti giliran berikutnya.
                                    LiveTurnStateHolder.finished(roomId, slotId)
                                    val name = manager.displayNameFor(slotId)
                                    updateNotification(
                                        "Room \"$roomName\" — $name selesai " +
                                            "($turnsCompleted giliran).",
                                    )
                                }
                            },
                        )
                    } catch (e: Exception) {
                        // Engine tidak boleh membunuh service dengan
                        // exception — status round sudah IDLE di finally
                        // engine; catat kegagalan sebagai entri sistem.
                        try {
                            manager.appendMessage(
                                roomId, RelayRoom.SENDER_ADMIN,
                                "[Sistem] Round berhenti karena kesalahan tak terduga: " +
                                    (e.message ?: e.javaClass.simpleName),
                            )
                        } catch (_: Exception) {
                            // Room dihapus di tengah jalan — tidak ada yang dicatat.
                        }
                    } finally {
                        runningRoomId = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        runningRoomId?.let { engine.stopRound(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Notifikasi foreground
    // ------------------------------------------------------------------

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Round relay antar agen Muse sedang berjalan."
            },
        )
    }

    private fun buildNotification(text: String, roomId: String?): Notification {
        ensureChannel()
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Relay room berjalan")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
        if (roomId != null) {
            val stopIntent = PendingIntent.getService(
                this, 0,
                Intent(this, RelayService::class.java).apply {
                    action = ACTION_STOP_ROUND
                    putExtra(EXTRA_ROOM_ID, roomId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Berhenti", stopIntent).build(),
            )
        }
        return builder.build()
    }

    private fun updateNotification(text: String) {
        if (!engine.isRunning && runningRoomId == null) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text, runningRoomId))
    }
}
