package com.masdien.musehub.core.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import ca.psiphon.PsiphonTunnel
import com.masdien.musehub.BuildConfig
import com.masdien.musehub.MainActivity
import com.masdien.musehub.core.proxy.ProxyRuntime
import java.util.concurrent.Executors

/**
 * Service VPN Psiphon (v1.0.37) — proses utama, foreground service.
 *
 * MODE TUNNEL: library resmi Psiphon untuk Android
 * (ca.psiphon:psiphontunnel) TIDAK menyediakan VpnService/tun2socks;
 * pola resmi sample TunneledWebView adalah proxy HTTP lokal di dalam
 * aplikasi. Muse Hub memakai pola itu: tunnel Psiphon berjalan di
 * service ini, lalu SEMUA lalu lintas Muse Hub (WebView tiap proses
 * akun + jalur native) diarahkan ke proxy lokal Psiphon lewat
 * infrastruktur rute v1.0.36 ([ProxyRuntime]). Hasilnya lebih sempit
 * dari VpnService per-app: hanya Muse Hub yang lewat tunnel, aplikasi
 * lain di HP tidak terpengaruh, dan tidak ada izin VPN sistem yang
 * berebut dengan aplikasi VPN lain.
 *
 * ANTI-BOCOR: selama user menyalakan VPN (desiredOn), rute efektif
 * selalu proxy lokal Psiphon — atau port mati bila tunnel belum
 * listening/mati. Tidak ada jalur diam-diam ke koneksi langsung.
 * Pengecualian jujur (juga ditulis di UI): WebRTC di WebView tidak
 * memakai proxy dan bisa membocorkan IP asli ke situs yang memakai
 * WebRTC; timezone browser juga tetap timezone HP.
 */
class PsiphonVpnService : Service(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_CONNECT = "com.masdien.musehub.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.masdien.musehub.vpn.DISCONNECT"

        private const val TAG = "PsiphonVpn"
        private const val NOTIFICATION_ID = 2200
        private const val CHANNEL_ID = "psiphon_vpn"

        fun connect(context: Context) {
            val intent = Intent(context, PsiphonVpnService::class.java)
                .setAction(ACTION_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun disconnect(context: Context) {
            val intent = Intent(context, PsiphonVpnService::class.java)
                .setAction(ACTION_DISCONNECT)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                // Service belum jalan: cukup tandai mati di store.
                VpnStateStore.saveState(context, VpnState.OFF)
                ProxyRuntime.reload()
            }
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var tunnel: PsiphonTunnel? = null
    @Volatile private var settings: VpnSettings = VpnSettings()
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopTunnel(userInitiated = true)
                return START_NOT_STICKY
            }
            else -> startTunnel()
        }
        return START_STICKY
    }

    private fun startTunnel() {
        stopping = false
        settings = VpnStateStore.loadSettings(this)
        startForegroundWithNotification("Menyambungkan VPN Psiphon…")

        val errors = settings.validationErrors()
        if (errors.isNotEmpty()) {
            // Config belum lengkap: error terlihat, VPN TIDAK dinyatakan
            // aktif, dan rute kembali seperti semula (user memperbaiki
            // config dulu). desiredOn=false supaya aplikasi tidak terkunci.
            VpnStateStore.saveState(
                this,
                VpnState(
                    desiredOn = false,
                    status = VpnStatus.ERROR,
                    error = "Konfigurasi Psiphon belum lengkap: " +
                        errors.joinToString(" ") +
                        " Minta config resmi ke Psiphon Inc. (sponsor@psiphon.ca), " +
                        "lalu isi di Setting > VPN (Psiphon).",
                ),
            )
            ProxyRuntime.reload()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // desiredOn=true SEBELUM tunnel listening: rute langsung
        // diblokir ke port mati sampai proxy lokal Psiphon siap,
        // supaya tidak ada jendela bocor ke IP asli.
        VpnStateStore.saveState(
            this,
            VpnState(desiredOn = true, status = VpnStatus.CONNECTING),
        )
        ProxyRuntime.reload()

        executor.execute {
            try {
                val t = PsiphonTunnel.newPsiphonTunnel(this)
                tunnel = t
                t.startTunneling(settings.embeddedServerEntries.trim())
            } catch (e: Exception) {
                Log.e(TAG, "gagal memulai tunnel Psiphon", e)
                onTunnelFailed("Gagal memulai tunnel Psiphon: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun stopTunnel(userInitiated: Boolean) {
        stopping = true
        VpnStateStore.saveState(this, VpnState.OFF)
        ProxyRuntime.reload()
        val t = tunnel
        tunnel = null
        executor.execute {
            try {
                t?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "stop tunnel gagal", e)
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun onTunnelFailed(message: String) {
        if (stopping) return
        // desiredOn TETAP true: lalu lintas Muse Hub tetap diblokir
        // (port mati) sampai user memutuskan sendiri — tidak diam-diam
        // kembali ke IP asli.
        val current = VpnStateStore.loadState(this)
        VpnStateStore.saveState(
            this,
            current.copy(
                desiredOn = true,
                status = VpnStatus.ERROR,
                localHttpPort = 0,
                error = message,
            ),
        )
        ProxyRuntime.reload()
        updateNotification("VPN Psiphon error — buka Setting untuk detail")
    }

    private fun updateState(transform: (VpnState) -> VpnState) {
        if (stopping) return
        val current = VpnStateStore.loadState(this)
        if (!current.desiredOn) return
        VpnStateStore.saveState(this, transform(current))
        ProxyRuntime.reload()
    }

    // ---- PsiphonTunnel.HostService ------------------------------------

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String =
        settings.toPsiphonConfigJson(BuildConfig.VERSION_CODE.toString())

    override fun onDiagnosticMessage(message: String) {
        // Pesan diagnostik Psiphon bisa memuat detail jaringan;
        // cukup ke logcat lokal, tidak ke UI/file.
        Log.i(TAG, message)
    }

    override fun onListeningHttpProxyPort(port: Int) {
        updateState { it.copy(localHttpPort = port) }
    }

    override fun onConnecting() {
        updateState {
            it.copy(status = VpnStatus.CONNECTING, error = "")
        }
        updateNotification("Menyambungkan VPN Psiphon…")
    }

    override fun onConnected() {
        updateState {
            it.copy(status = VpnStatus.CONNECTED, error = "")
        }
        val region = VpnStateStore.loadState(this).connectedRegion
            .ifBlank { settings.region }
        updateNotification(
            "VPN Psiphon terhubung — ${VpnSettings.regionLabel(region)}",
        )
    }

    override fun onConnectedServerRegion(region: String) {
        updateState { it.copy(connectedRegion = region) }
    }

    override fun onUpstreamProxyError(message: String) {
        onTunnelFailed("Tunnel Psiphon bermasalah: $message")
    }

    override fun onExiting() {
        if (!stopping && VpnStateStore.loadState(this).desiredOn) {
            onTunnelFailed(
                "Tunnel Psiphon berhenti. Lalu lintas Muse Hub diblokir " +
                    "supaya IP asli tidak bocor — putuskan VPN di Setting " +
                    "atau sambungkan ulang.",
            )
        }
    }

    // ---- Notifikasi foreground -----------------------------------------

    private fun startForegroundWithNotification(text: String) {
        ensureChannel()
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        ensureChannel()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "VPN Psiphon",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PsiphonVpnService::class.java)
                .setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Muse Hub — VPN Psiphon")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Putuskan", disconnectIntent)
            .build()
    }
}
