package com.masdien.musehub.ui.diagnostic

import android.widget.Toast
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.native.AccountCookieReader
import com.masdien.musehub.core.native.DiagnosticRedaction
import com.masdien.musehub.core.native.DiagnosticReport
import com.masdien.musehub.core.native.DiagnosticStepId
import com.masdien.musehub.core.native.DiagnosticStepResult
import com.masdien.musehub.core.native.DiagnosticStepStatus
import com.masdien.musehub.core.native.MuseApproval
import com.masdien.musehub.core.native.MuseAuthClient
import com.masdien.musehub.core.native.MuseNoiseClient
import com.masdien.musehub.core.native.NativeDiagnosticRunner
import com.masdien.musehub.core.native.OkHttpMuseHttpClient
import com.masdien.musehub.core.native.OkHttpNoiseSocketFactory
import com.masdien.musehub.core.native.PendingApprovalInfo
import com.masdien.musehub.model.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Layar diagnostik "Native PoC" (M4) — dibuka dari drawer dashboard.
 *
 * Menjalankan M1–M3 untuk SATU akun, langkah demi langkah:
 * self-test Noise lokal → auth_check → lease-vm → token →
 * koneksi WS + handshake → kirim "OK" → terima balasan
 * (+ approval bila muncul).
 *
 * Layar DIAGNOSTIK / EKSPERIMENTAL — bukan fitur utama. Token,
 * cookie, dan URL WS lengkap TIDAK PERNAH ditampilkan (hanya
 * 4 karakter terakhir token + panjang, host gateway saja).
 *
 * Keputusan approval HANYA dikirim setelah user mengetuk
 * "Izinkan sekali" — tidak ada auto-decide di mana pun.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeDiagnosticScreen(
    accounts: List<Account>,
    onBack: () -> Unit,
    onOpenAccount: (Account) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val runner = remember {
        NativeDiagnosticRunner(
            authClient = MuseAuthClient(OkHttpMuseHttpClient()),
            noiseClient = MuseNoiseClient(OkHttpNoiseSocketFactory()),
            cookieReader = { slotId ->
                AccountCookieReader(context).readCookieHeader(slotId)
            },
        )
    }

    var selectedSlotId by remember { mutableStateOf<String?>(null) }
    val selectedAccount = accounts.firstOrNull { it.id == selectedSlotId }
        ?: accounts.firstOrNull { it.isLoggedIn }
        ?: accounts.firstOrNull()

    var forceRefresh by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var steps by remember { mutableStateOf<List<DiagnosticStepResult>>(emptyList()) }
    var pendingApproval by remember { mutableStateOf<PendingApprovalInfo?>(null) }
    var report by remember { mutableStateOf<DiagnosticReport?>(null) }
    var copied by remember { mutableStateOf(false) }

    fun onStep(step: DiagnosticStepResult) {
        steps = upsertStep(steps, step)
    }

    fun startRun() {
        val account = selectedAccount ?: return
        running = true
        steps = emptyList()
        pendingApproval = null
        report = null
        copied = false
        scope.launch(Dispatchers.IO) {
            val rep = runner.runAll(account.id, account.displayName, forceRefresh) { step ->
                onStep(step)
            }
            pendingApproval = rep.pendingApproval
            report = rep
            running = false
        }
    }

    /** Tombol "Izinkan sekali" — satu-satunya jalan keputusan approval dikirim. */
    fun allowOnce() {
        val account = selectedAccount ?: return
        val approval = pendingApproval ?: return
        running = true
        scope.launch(Dispatchers.IO) {
            val rep = runner.resumeAfterApproval(
                account.id, account.displayName, steps, approval,
                MuseApproval.DECISION_ALLOW_ONCE,
            ) { step -> onStep(step) }
            pendingApproval = rep.pendingApproval
            report = rep
            running = false
        }
    }

    val needsAuth = steps.any { it.status == DiagnosticStepStatus.NEEDS_AUTH }
    val orderedSteps = steps.sortedBy { it.id.ordinal }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Native PoC", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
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
                            text = "Layar diagnostik — eksperimental",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Mengetes protokol native Muse (Noise + REST + WS) " +
                                "untuk satu akun. Bukan fitur utama — hasil tes " +
                                "tidak mengubah chat WebView. Token, cookie, dan " +
                                "URL lengkap tidak pernah ditampilkan.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (accounts.isEmpty()) {
                item {
                    Text(
                        text = "Belum ada akun. Tambah akun dulu dari Dashboard.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                item {
                    Text(
                        text = "Akun yang dites",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                items(accounts, key = { it.id }) { account ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selectedAccount?.id == account.id,
                            onClick = { selectedSlotId = account.id },
                            enabled = !running,
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = account.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = if (account.email.isNotBlank()) {
                                    account.email +
                                        if (account.isLoggedIn) "" else " · perlu login"
                                } else if (account.isLoggedIn) {
                                    "Login"
                                } else {
                                    "Perlu login"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = forceRefresh,
                            onCheckedChange = { forceRefresh = it },
                            enabled = !running,
                        )
                        Text(
                            text = "Lewati cache 240 dtk (fetch kredensial baru)",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                item {
                    Button(
                        onClick = { startRun() },
                        enabled = !running && selectedAccount != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (steps.isEmpty()) "Jalankan tes" else "Jalankan tes lagi")
                    }
                }
            }

            if (running) {
                item {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            items(orderedSteps, key = { it.id }) { step ->
                StepCard(step = step)
            }

            val approval = pendingApproval
            if (approval != null) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Muse meminta izin",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = approval.summary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (approval.partialText.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Balasan sejauh ini: “" +
                                        DiagnosticRedaction.truncateReply(approval.partialText, 200) +
                                        "”",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (approval.optionLabels.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Opsi: ${approval.optionLabels.joinToString(", ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Keputusan hanya dikirim bila Anda mengetuk tombol " +
                                    "di bawah. Menutup layar = tidak ada keputusan.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(
                                onClick = { allowOnce() },
                                enabled = !running,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Izinkan sekali")
                            }
                        }
                    }
                }
            }

            if (needsAuth && selectedAccount != null) {
                item {
                    OutlinedButton(
                        onClick = { onOpenAccount(selectedAccount) },
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Buka akun di WebView untuk login")
                    }
                }
            }

            val rep = report
            if (rep != null) {
                if (rep.replyText != null) {
                    item {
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
                                    text = "Balasan Muse",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = rep.replyText,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
                item {
                    OutlinedButton(
                        onClick = {
                            clipboardManager.setText(
                                AnnotatedString(rep.toRedactedSummary()),
                            )
                            copied = true
                            Toast.makeText(
                                context,
                                "Ringkasan diagnostik disalin (sudah diredaksi)",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (copied) "Disalin ✓" else "Salin ringkasan diagnostik")
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

/** Satu kartu langkah: judul + status + durasi + detail (sudah diredaksi). */
@Composable
private fun StepCard(step: DiagnosticStepResult) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = step.id.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = step.status.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = statusColor(step.status),
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            val meta = buildString {
                append(DiagnosticRedaction.formatDuration(step.durationMs))
                if (step.fromCache) append(" · dari cache")
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (step.detail.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = step.detail,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun statusColor(status: DiagnosticStepStatus): androidx.compose.ui.graphics.Color {
    return when (status) {
        DiagnosticStepStatus.OK -> MaterialTheme.colorScheme.primary
        DiagnosticStepStatus.NEEDS_AUTH,
        DiagnosticStepStatus.NEEDS_APPROVAL -> MaterialTheme.colorScheme.error
        DiagnosticStepStatus.FALLBACK -> MaterialTheme.colorScheme.tertiary
        DiagnosticStepStatus.RUNNING -> MaterialTheme.colorScheme.primary
        DiagnosticStepStatus.PENDING,
        DiagnosticStepStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

private fun upsertStep(
    steps: List<DiagnosticStepResult>,
    step: DiagnosticStepResult,
): List<DiagnosticStepResult> {
    val idx = steps.indexOfFirst { it.id == step.id }
    return if (idx >= 0) {
        steps.toMutableList().also { it[idx] = step }
    } else {
        steps + step
    }
}
