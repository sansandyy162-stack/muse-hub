package com.masdien.musehub.ui.monitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.ProcessMonitor
import com.masdien.musehub.core.SessionProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Monitor RAM & CPU (v1.0.6) — dibuka dari drawer dashboard.
 *
 * Tiap proses akun (:acc_*) tampil RAM (PSS) + CPU% (sampling
 * /proc), total RAM aplikasi, memori perangkat (total/tersedia),
 * refresh manual + auto-refresh tiap 3 detik, dan tombol kill per
 * baris (broadcast penutup yang sudah ada — TIDAK logout/hapus data,
 * buka lagi dari Dashboard memulihkan sesi). Proses akun yang tidak
 * jalan tampil "tidak aktif". Tanpa root.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonitorScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sampler = remember { ProcessMonitor.CpuSampler() }
    var snapshot by remember { mutableStateOf<ProcessMonitor.Snapshot?>(null) }

    suspend fun loadSnapshot() {
        val snap = withContext(Dispatchers.IO) {
            ProcessMonitor.snapshot(context, sampler)
        }
        snapshot = snap
    }

    // Muat awal + auto-refresh tiap 3 detik selama layar dibuka.
    LaunchedEffect(Unit) {
        loadSnapshot()
        while (isActive) {
            delay(3_000L)
            loadSnapshot()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Monitor RAM & CPU", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { loadSnapshot() } }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        val snap = snapshot
        if (snap == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "Memuat…",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                DeviceMemoryCard(snap.deviceMemory)
            }
            item {
                AppTotalCard(
                    totalPssKb = snap.totalAppPssKb,
                    runningCount = (listOfNotNull(snap.main) + snap.accounts).count { it.running },
                    openSessions = snap.openSessions,
                    warmSessions = snap.warmSessions,
                )
            }
            if (snap.main != null) {
                item {
                    ProcessRow(
                        info = snap.main,
                        onKill = null, // Proses utama tidak bisa di-kill dari sini.
                    )
                }
            }
            items(snap.accounts, key = { it.slotId ?: it.processName }) { info ->
                ProcessRow(
                    info = info,
                    onKill = if (info.running && info.slotId != null) {
                        {
                            SessionProbe.requestCloseSession(context, info.slotId)
                            scope.launch {
                                delay(500L)
                                loadSnapshot()
                            }
                        }
                    } else {
                        null
                    },
                )
            }
            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

/** Kartu memori perangkat: total / tersedia / terpakai + bar. */
@Composable
private fun DeviceMemoryCard(memory: ProcessMonitor.DeviceMemory) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = "Memori perangkat",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (memory.totalBytes > 0L) {
                val used = memory.totalBytes - memory.availBytes
                val frac = (used.toFloat() / memory.totalBytes.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Terpakai ${formatBytes(used)} dari ${formatBytes(memory.totalBytes)}" +
                        " · Tersedia ${formatBytes(memory.availBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "Tidak dapat dibaca",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Kartu total RAM aplikasi + hitungan sesi. */
@Composable
private fun AppTotalCard(
    totalPssKb: Long,
    runningCount: Int,
    openSessions: Int,
    warmSessions: Int,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = "Total RAM aplikasi: ${formatMb(totalPssKb)}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "$runningCount proses jalan · $openSessions sesi terbuka" +
                    " ($warmSessions proses warm)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Satu baris proses: nama + proses/PID, RAM, CPU%, status, tombol kill. */
@Composable
private fun ProcessRow(
    info: ProcessMonitor.ProcInfo,
    onKill: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = info.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    // R4: nama proses mentah (":acc_dhy") TIDAK tampil —
                    // suffix kursi menyesatkan (kursi tetap, penghuni
                    // bergeser). Yang tampil label kursi netral "Slot N".
                    text = if (info.running) {
                        val where = info.slotLabel ?: info.processName
                        "$where · PID ${info.pid}"
                    } else {
                        info.slotLabel ?: info.processName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (info.running) {
                        "RAM ${formatMb(info.pssKb)} · CPU ${info.cpuPercent?.let { "%.1f%%".format(it) } ?: "—"}"
                    } else {
                        "Tidak aktif"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (info.running) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            if (onKill != null) {
                IconButton(onClick = onKill) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Akhiri sesi ${info.displayName}",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

private fun formatMb(pssKb: Long): String =
    if (pssKb < 0L) "—" else "%.1f MB".format(pssKb / 1024.0)

private fun formatBytes(bytes: Long): String =
    if (bytes <= 0L) {
        "—"
    } else if (bytes >= 1_073_741_824L) {
        "%.1f GB".format(bytes / 1_073_741_824.0)
    } else {
        "%.0f MB".format(bytes / 1_048_576.0)
    }
