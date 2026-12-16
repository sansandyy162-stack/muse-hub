package com.masdien.musehub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.proxy.ProxyRuntime
import com.masdien.musehub.core.proxy.ProxySettings
import com.masdien.musehub.core.proxy.ProxySettingsStore
import com.masdien.musehub.core.proxy.ProxyTester
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Seksi Setting "Proxy (ganti lokasi IP)" (v1.0.36).
 *
 * Satu setting proxy global untuk semua akun — proxy milik user
 * sendiri (panduan pasang server: `docs/proxy-server-setup.md` di
 * repo). Default nonaktif = koneksi langsung seperti biasa.
 *
 * Seksi ini mandiri (baca/tulis [ProxySettingsStore] sendiri) supaya
 * MainActivity tidak perlu plumbing state baru. Simpan memicu
 * broadcast ke tab akun yang terbuka + reload runtime proses ini.
 * Password ditampilkan tersamar; tidak pernah dicatat ke log.
 */
@Composable
fun ProxySettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var portText by remember { mutableStateOf(ProxySettings.DEFAULT_PORT.toString()) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { ProxySettingsStore.load(context) }
        enabled = saved.enabled
        host = saved.host
        portText = saved.port.toString()
        username = saved.username
        password = saved.password
        loaded = true
    }

    fun formSettings(): ProxySettings = ProxySettings(
        enabled = enabled,
        host = host.trim(),
        port = portText.trim().toIntOrNull() ?: -1,
        username = username.trim(),
        password = password,
    )

    Column {
        Text(
            text = "Proxy (ganti lokasi IP)",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Semua akun keluar lewat satu proxy milikmu sendiri " +
                "(server sendiri — panduan: docs/proxy-server-setup.md di repo). " +
                "Nonaktif = koneksi langsung seperti biasa. Selama proxy aktif, " +
                "aplikasi tidak akan diam-diam memakai koneksi langsung: " +
                "proxy mati = error terlihat, IP asli tidak bocor.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (!ProxyRuntime.isProxyOverrideSupported()) {
            Text(
                text = "Peringatan: provider WebView di HP ini tidak mendukung " +
                    "proxy override. Selama proxy aktif, tab akun akan diblokir " +
                    "(supaya IP asli tidak bocor); lalu lintas native tetap " +
                    "lewat proxy.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Pakai proxy",
                style = MaterialTheme.typography.bodyLarge,
            )
            Switch(
                checked = enabled,
                onCheckedChange = { enabled = it },
                enabled = loaded,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("Host proxy (IP / domain)") },
            placeholder = { Text("mis. 203.0.113.10") },
            singleLine = true,
            enabled = loaded,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = portText,
            onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text("Port") },
            singleLine = true,
            enabled = loaded,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("Username (kosongkan bila tanpa auth)") },
            singleLine = true,
            enabled = loaded,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            enabled = loaded,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = {
                    val settings = formSettings()
                    if (settings.enabled &&
                        com.masdien.musehub.core.vpn.VpnStateStore
                            .loadState(context).desiredOn
                    ) {
                        statusText = "VPN Psiphon sedang menyala — proxy manual " +
                            "dan VPN saling eksklusif. Putuskan VPN dulu di " +
                            "seksi VPN (Psiphon) bila mau memakai proxy ini."
                        return@Button
                    }
                    val errors = settings.validationErrors()
                    if (errors.isNotEmpty()) {
                        statusText = errors.joinToString(" ")
                        return@Button
                    }
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            ProxySettingsStore.save(context, settings)
                        }
                        if (ok) {
                            // Runtime proses ini langsung menyesuaikan;
                            // tab akun menerima broadcast dari store.
                            ProxyRuntime.reload()
                            statusText = if (settings.enabled) {
                                "Tersimpan. Tab akun yang sedang terbuka: " +
                                    "tutup & buka ulang supaya berlaku penuh."
                            } else {
                                "Tersimpan. Proxy nonaktif — koneksi langsung."
                            }
                        } else {
                            statusText = "Gagal menyimpan setting proxy."
                        }
                    }
                },
                enabled = loaded,
            ) {
                Text("Simpan")
            }
            OutlinedButton(
                onClick = {
                    val settings = formSettings()
                    testing = true
                    testResult = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            ProxyTester.test(settings)
                        }
                        testing = false
                        testResult = when (result) {
                            is ProxyTester.Result.Success -> {
                                val location = result.location?.let { " — $it" } ?: ""
                                val via = if (result.viaProxy) {
                                    "lewat proxy"
                                } else {
                                    "TANPA proxy (koneksi langsung)"
                                }
                                "IP keluar ($via): ${result.ip}$location"
                            }
                            is ProxyTester.Result.Failure -> result.reason
                        }
                    }
                },
                enabled = loaded && !testing,
            ) {
                Text(if (testing) "Mengetes…" else "Tes IP keluar")
            }
        }

        statusText?.let { text ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        testResult?.let { text ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Tes memakai isian form di atas (belum tentu tersimpan) " +
                "lewat jalur yang sama persis dengan aplikasi.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
