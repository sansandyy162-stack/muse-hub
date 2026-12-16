package com.masdien.musehub.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.proxy.ProxyRuntime
import com.masdien.musehub.core.proxy.ProxySettingsStore
import com.masdien.musehub.core.vpn.PsiphonVpnService
import com.masdien.musehub.core.vpn.VpnSettings
import com.masdien.musehub.core.vpn.VpnState
import com.masdien.musehub.core.vpn.VpnStateStore
import com.masdien.musehub.core.vpn.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Seksi Setting "VPN (Psiphon)" (v1.0.37).
 *
 * Tunnel Psiphon di dalam aplikasi: hanya lalu lintas Muse Hub yang
 * lewat tunnel (WebView semua akun + jalur native), aplikasi lain di
 * HP tidak terpengaruh. Saling eksklusif dengan proxy v1.0.36:
 * menyambungkan VPN mematikan proxy user.
 *
 * Config Psiphon (Propagation Channel ID, Sponsor ID, daftar server,
 * kunci tanda tangan) diberikan Psiphon Inc. ke integrator — kolomnya
 * di bawah, aplikasi tidak mengarang nilai apa pun.
 */
@Composable
fun VpnSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var region by remember { mutableStateOf("US") }
    var propagationId by remember { mutableStateOf("") }
    var sponsorId by remember { mutableStateOf("") }
    var serverListUrls by remember { mutableStateOf("") }
    var signatureKey by remember { mutableStateOf("") }
    var embeddedEntries by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf(VpnState.OFF) }
    var message by remember { mutableStateOf<String?>(null) }
    var showConfig by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { VpnStateStore.loadSettings(context) }
        region = saved.region
        propagationId = saved.propagationChannelId
        sponsorId = saved.sponsorId
        serverListUrls = saved.remoteServerListUrlsJson
        signatureKey = saved.remoteServerListSignaturePublicKey
        embeddedEntries = saved.embeddedServerEntries
        showConfig = !saved.isConfigComplete
        loaded = true
        while (true) {
            state = withContext(Dispatchers.IO) { VpnStateStore.loadState(context) }
            delay(2000)
        }
    }

    fun formSettings(): VpnSettings = VpnSettings(
        region = region,
        propagationChannelId = propagationId.trim(),
        sponsorId = sponsorId.trim(),
        remoteServerListUrlsJson = serverListUrls.trim(),
        remoteServerListSignaturePublicKey = signatureKey.trim(),
        embeddedServerEntries = embeddedEntries.trim(),
    )

    Column {
        Text(
            text = "VPN (Psiphon)",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Ganti lokasi IP Muse Hub lewat tunnel Psiphon bawaan. " +
                "Hanya Muse Hub yang lewat VPN (semua tab akun + jalur native); " +
                "aplikasi lain di HP tidak terpengaruh. IP keluar dipakai bersama " +
                "pengguna Psiphon lain dan kecepatan bisa lebih lambat. " +
                "Selama VPN menyala, aplikasi tidak diam-diam memakai IP asli: " +
                "tunnel mati = tab diblokir/error terlihat. Catatan: WebRTC di " +
                "WebView tidak memakai tunnel dan timezone HP tetap terbaca situs.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))

        val statusText = when (state.status) {
            VpnStatus.OFF -> "Status: terputus"
            VpnStatus.CONNECTING -> "Status: menyambungkan…"
            VpnStatus.CONNECTED -> "Status: terhubung — keluar di " +
                VpnSettings.regionLabel(state.connectedRegion.ifBlank { region })
            VpnStatus.ERROR -> "Status: error"
        }
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyLarge,
            color = if (state.status == VpnStatus.ERROR) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
        if (state.status == VpnStatus.ERROR && state.error.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = state.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        Text(text = "Negara keluar", style = MaterialTheme.typography.bodyLarge)
        VpnSettings.REGIONS.forEach { (code, label) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = loaded && !state.desiredOn) { region = code }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = region == code,
                    onClick = { region = code },
                    enabled = loaded && !state.desiredOn,
                )
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.desiredOn) {
                Button(
                    onClick = {
                        val settings = formSettings()
                        val errors = settings.validationErrors()
                        if (errors.isNotEmpty()) {
                            showConfig = true
                            message = "Belum bisa menyambung: " +
                                errors.joinToString(" ") +
                                " Minta config resmi ke Psiphon Inc. " +
                                "(sponsor@psiphon.ca) lalu isi di bawah."
                            return@Button
                        }
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                VpnStateStore.saveSettings(context, settings)
                                // Eksklusif: VPN menyala = proxy user mati.
                                val proxy = ProxySettingsStore.load(context)
                                if (proxy.enabled) {
                                    ProxySettingsStore.save(
                                        context,
                                        proxy.copy(enabled = false),
                                    )
                                }
                            }
                            ProxyRuntime.reload()
                            message = "Menyambungkan VPN Psiphon ke " +
                                VpnSettings.regionLabel(settings.region) +
                                ". Proxy manual dimatikan (saling eksklusif)."
                            PsiphonVpnService.connect(context)
                        }
                    },
                    enabled = loaded,
                ) {
                    Text("Sambungkan VPN")
                }
            } else {
                OutlinedButton(
                    onClick = {
                        PsiphonVpnService.disconnect(context)
                        message = "VPN diputuskan. Koneksi kembali langsung " +
                            "(atau proxy manual bila kamu nyalakan lagi)."
                    },
                    enabled = loaded,
                ) {
                    Text("Putuskan VPN")
                }
            }
            OutlinedButton(
                onClick = { showConfig = !showConfig },
                enabled = loaded,
            ) {
                Text(if (showConfig) "Sembunyikan config" else "Config Psiphon")
            }
        }

        message?.let {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (showConfig) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Config resmi dari Psiphon Inc. (sponsor@psiphon.ca). " +
                    "Tanpa ini tunnel tidak bisa menyambung — aplikasi tidak " +
                    "mengarang ID dan tidak memakai ID contoh.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = propagationId,
                onValueChange = { propagationId = it },
                label = { Text("Propagation Channel ID") },
                singleLine = true,
                enabled = loaded && !state.desiredOn,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = sponsorId,
                onValueChange = { sponsorId = it },
                label = { Text("Sponsor ID") },
                singleLine = true,
                enabled = loaded && !state.desiredOn,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = serverListUrls,
                onValueChange = { serverListUrls = it },
                label = { Text("Remote Server List URLs (JSON array)") },
                placeholder = { Text("[\"https://…/server_list\"]") },
                enabled = loaded && !state.desiredOn,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = signatureKey,
                onValueChange = { signatureKey = it },
                label = { Text("Remote Server List Signature Public Key") },
                enabled = loaded && !state.desiredOn,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = embeddedEntries,
                onValueChange = { embeddedEntries = it },
                label = { Text("Embedded Server Entries (opsional)") },
                enabled = loaded && !state.desiredOn,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            VpnStateStore.saveSettings(context, formSettings())
                        }
                        message = if (ok) {
                            "Config Psiphon tersimpan di HP ini."
                        } else {
                            "Gagal menyimpan config Psiphon."
                        }
                    }
                },
                enabled = loaded && !state.desiredOn,
            ) {
                Text("Simpan config")
            }
        }
    }
}
