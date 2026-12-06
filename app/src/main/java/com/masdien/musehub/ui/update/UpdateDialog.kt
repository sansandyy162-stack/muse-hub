package com.masdien.musehub.ui.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.AppUpdater
import com.masdien.musehub.core.DownloadResult
import com.masdien.musehub.core.OpenFileResult
import com.masdien.musehub.core.UpdateChecker
import com.masdien.musehub.core.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * State internal dialog update (v1.0.17) — mesin state kecil supaya
 * dialog bisa diuji lewat logika [AppUpdater] tanpa Compose.
 */
sealed interface UpdateDownloadUiState {
    /** Belum mulai unduh. */
    object Idle : UpdateDownloadUiState

    /** Mengunduh — [progress] 0..1 (0 bila total tidak diketahui). */
    data class Downloading(
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateDownloadUiState

    /**
     * Izin "Install aplikasi tak dikenal" belum diberikan — pengguna
     * sudah diarahkan ke Settings; [Buka installer] mencoba lagi.
     */
    object InstallPermissionNeeded : UpdateDownloadUiState

    /** Gagal — [message] sudah berbahasa Indonesia. */
    data class Failed(val message: String) : UpdateDownloadUiState
}

/**
 * Dialog "Versi baru tersedia" (v1.0.17) — dipakai cek otomatis saat
 * aplikasi dibuka maupun tombol "Cek update sekarang" di Setting.
 *
 * Alur: [Update] → unduh APK (progres terlihat) → installer sistem
 * terbuka otomatis → user ketuk "Install" di sana. Install senyap
 * total tidak mungkin di Android untuk aplikasi biasa — installer
 * sistem selalu meminta konfirmasi; dialog menyatakan itu dengan
 * jujur di teksnya.
 *
 * [onDismiss] dipanggil untuk tombol [Nanti] / tutup dialog / saat
 * installer berhasil dibuka. Pemanggil (MainActivity) mencatat versi
 * yang ditolak supaya dialog otomatis tidak nagih; Setting tidak
 * mencatat apa-apa (cek manual selalu boleh menampilkan dialog lagi).
 */
@Composable
fun UpdateAvailableDialog(
    info: UpdateChecker.UpdateInfo,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<UpdateDownloadUiState>(UpdateDownloadUiState.Idle) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    fun startDownload() {
        state = UpdateDownloadUiState.Downloading(0f, 0L, -1L)
        downloadJob = scope.launch(Dispatchers.IO) {
            val file = AppUpdater.updateApkFile(context, info.version)
            val result = AppUpdater.downloadApk(info.downloadUrl, file) { downloaded, total ->
                val progress =
                    if (total > 0) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    else 0f
                state = UpdateDownloadUiState.Downloading(progress, downloaded, total)
            }
            withContext(Dispatchers.Main) {
                when (result) {
                    is DownloadResult.Success -> {
                        when (AppUpdater.openInstaller(context, result.file)) {
                            OpenFileResult.Opened -> onDismiss()
                            OpenFileResult.NeedsInstallPermission -> {
                                state = UpdateDownloadUiState.InstallPermissionNeeded
                            }
                            OpenFileResult.Failed -> {
                                state = UpdateDownloadUiState.Failed(
                                    "Tidak bisa membuka installer.",
                                )
                            }
                        }
                    }
                    is DownloadResult.Failed -> {
                        state = UpdateDownloadUiState.Failed(result.message)
                    }
                }
            }
        }
    }

    fun retryInstaller() {
        val file = AppUpdater.updateApkFile(context, info.version)
        scope.launch(Dispatchers.Main) {
            when (AppUpdater.openInstaller(context, file)) {
                OpenFileResult.Opened -> onDismiss()
                OpenFileResult.NeedsInstallPermission -> {
                    state = UpdateDownloadUiState.InstallPermissionNeeded
                }
                OpenFileResult.Failed -> {
                    state = UpdateDownloadUiState.Failed("Tidak bisa membuka installer.")
                }
            }
        }
    }

    fun cancelAndDismiss() {
        downloadJob?.cancel()
        downloadJob = null
        onDismiss()
    }

    AlertDialog(
        modifier = modifier,
        onDismissRequest = {
            // Selama mengunduh, tutup dialog = batalkan unduhan.
            if (state is UpdateDownloadUiState.Downloading) cancelAndDismiss() else onDismiss()
        },
        title = { Text("Versi baru tersedia: ${info.version}") },
        text = {
            Column {
                when (val s = state) {
                    UpdateDownloadUiState.Idle -> {
                        Text(
                            text = "Muse Hub ${info.version} sudah tersedia. " +
                                "Unduh dan install sekarang? Installer sistem " +
                                "akan terbuka dan tetap meminta konfirmasi kamu " +
                                "sebelum meng-install.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is UpdateDownloadUiState.Downloading -> {
                        Text(
                            text = "Mengunduh update…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        if (s.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { s.progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "${formatFileSize(s.downloadedBytes)} / " +
                                    "${formatFileSize(s.totalBytes)} " +
                                    "(${(s.progress * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = formatFileSize(s.downloadedBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    UpdateDownloadUiState.InstallPermissionNeeded -> {
                        Text(
                            text = "Izin \"Install aplikasi tak dikenal\" belum " +
                                "diberikan — halaman Pengaturan sudah dibuka. " +
                                "Setelah diizinkan, ketuk \"Buka installer\" " +
                                "untuk melanjutkan.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is UpdateDownloadUiState.Failed -> {
                        Text(
                            text = s.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                UpdateDownloadUiState.Idle -> {
                    TextButton(onClick = { startDownload() }) { Text("Update") }
                }
                is UpdateDownloadUiState.Downloading -> {
                    TextButton(onClick = { cancelAndDismiss() }) { Text("Batal") }
                }
                UpdateDownloadUiState.InstallPermissionNeeded -> {
                    TextButton(onClick = { retryInstaller() }) { Text("Buka installer") }
                }
                is UpdateDownloadUiState.Failed -> {
                    TextButton(onClick = { startDownload() }) { Text("Coba lagi") }
                }
            }
        },
        dismissButton = {
            if (state !is UpdateDownloadUiState.Downloading) {
                TextButton(onClick = onDismiss) { Text("Nanti") }
            }
        },
    )
}
