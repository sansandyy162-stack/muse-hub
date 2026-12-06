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
 *   [drainQueue]) — Android 12+ membatasi start foreground service
 *   dari background; jangan panggil [drainQueue] dari cron/worker.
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
 * v1.0.19 — ANTREAN PESAN (hapus pembatasan kirim): service ini
 * TIDAK LAGI menjalankan "satu round untuk satu pesan" yang
 * ditolak bila ada round berjalan. Satu-satunya jalan masuk adalah
 * [drainQueue]: UI sudah mencatat pesan admin ke transkrip DAN
 * mengantrekannya ([RelayRoomManager.sendAdminMessage]), lalu
 * service menguras antrean lewat [MessageQueueDrainer] — satu round
 * dalam satu waktu (keputusan R2 tetap dijaga: round berikutnya
 * baru dimulai setelah round sebelumnya selesai), FIFO tertua dulu,
 * lintas room. Pesan yang dikirim saat round berjalan TIDAK PERNAH
 * ditolak lagi — ia menunggu di antrean dan dijawab begitu ada
 * round kosong. Bila antrean kosong, worker langsung berhenti
 * (tidak ada notifikasi yang berkedip tanpa alasan).
 *
 * Service berhenti sendiri ([stopSelf]) begitu antrean habis /
 * round dihentikan; bila sistem membunuh service di tengah antrean,
 * antrean TETAP di store (persisten) dan diproses pemicu berikutnya
 * (aplikasi dibuka lagi / layar room memeriksa berkala) — status
 * room tetap RUNNING di store sampai round berikutnya dimulai, R3
 * menampilkan status itu apa adanya + reset otomatis bila basi
 * (v1.0.16).
 */
class RelayService : Service() {

    companion object {
        const val ACTION_DRAIN_QUEUE = "com.masdien.musehub.relay.DRAIN_QUEUE"
        const val ACTION_STOP_ROUND = "com.masdien.musehub.relay.STOP_ROUND"

        const val EXTRA_ROOM_ID = "roomId"

        private const val NOTIFICATION_ID = 2100
        private const val CHANNEL_ID = "relay_round"
        private const val CHANNEL_NAME = "Agen Hub"

        /**
         * Proses antrean pesan relay (dari UI room / aplikasi dibuka
         * lagi). Idempotent: bila worker penguras sudah berjalan,
         * intent ini tidak melakukan apa-apa (worker itu sendiri
         * yang akan mengambil pesan yang baru masuk antrean).
         */
        fun drainQueue(context: Context) {
            val intent = Intent(context, RelayService::class.java).apply {
                action = ACTION_DRAIN_QUEUE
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
    private lateinit var drainer: MessageQueueDrainer

    /** RoomId round yang sedang dijalankan service ini (null bila idle). */
    @Volatile
    private var runningRoomId: String? = null

    /** True bila worker penguras sedang berjalan (single-flight). */
    @Volatile
    private var drainActive = false
    private val drainLock = Any()

    override fun onCreate() {
        super.onCreate()
        manager = RelayRoomManager.forContext(applicationContext)
        engine = RelayEngine.forContext(applicationContext)
        drainer = MessageQueueDrainer(manager, engine)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ROUND -> {
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
                if (roomId != null) engine.stopRound(roomId)
                if (!engine.isRunning && !drainActive) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DRAIN_QUEUE -> {
                startDrain()
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    /**
     * Mulai worker penguras antrean — SATU dalam satu waktu. Bila
     * worker sudah berjalan, tidak melakukan apa-apa: worker itu
     * memeriksa ulang antrean setelah tiap round selesai, jadi
     * pesan yang baru masuk antrean tetap terambil.
     */
    private fun startDrain() {
        synchronized(drainLock) {
            if (drainActive) return
            drainActive = true
        }
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Agen Hub — memproses antrean pesan…", null),
        )
        thread(name = "relay-drain", start = true) {
            try {
                drainer.drain(
                    listener = object : RelayRoundListener {
                        override fun onTurnStarted(
                            roomId: String, slotId: String, turnNumber: Int,
                        ) {
                            // v1.0.12 — tampilan streaming live:
                            // kartu giliran muncul di UI begitu
                            // giliran dimulai.
                            runningRoomId = roomId
                            LiveTurnStateHolder.started(roomId, slotId, turnNumber)
                            val roomName = manager.getRoom(roomId)?.name ?: roomId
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
                            val roomName = manager.getRoom(roomId)?.name ?: roomId
                            val name = manager.displayNameFor(slotId)
                            updateNotification(
                                "Room \"$roomName\" — $name selesai " +
                                    "($turnsCompleted giliran).",
                            )
                        }
                    },
                )
            } catch (e: Exception) {
                // Penguras tidak boleh membunuh service dengan
                // exception — antrean tersisa aman di store (persisten)
                // dan diproses pemicu berikutnya.
            } finally {
                synchronized(drainLock) { drainActive = false }
                runningRoomId = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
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
            .setContentTitle("Agen Hub berjalan")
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
