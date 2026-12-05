package com.masdien.musehub.ui.notifications

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.masdien.musehub.model.Account
import com.masdien.musehub.ui.components.AccountAvatar
import com.masdien.musehub.ui.dashboard.formatRelativeTime
import com.masdien.musehub.ui.theme.MuseHubColors

/**
 * Pusat notifikasi (v1.0.5) — dibuka dari lonceng di dashboard.
 *
 * Daftar akun yang punya balasan belum dibaca (unread > 0), terbaru
 * dulu: nama, jumlah unread, cuplikan balasan terakhir + waktu.
 * Ketuk item → buka sesi akun itu.
 *
 * Penghapusan unread mengikuti aturan yang SUDAH ADA: unread = 0 saat
 * sesi dibuka ([DashboardStore.markOpened] di onResume ChatActivity)
 * — tidak ada aturan clear baru di layar ini. Cuplikan + waktu
 * disimpan [DashboardStore] dari [NotifyBridge] saat balasan selesai;
 * akun yang unread-nya dari sebelum v1.0.5 (tanpa cuplikan tersimpan)
 * menampilkan teks default "Muse selesai menjawab".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationCenterScreen(
    accounts: List<Account>,
    onOpenAccount: (Account) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unreadAccounts = accounts
        .filter { it.unreadCount > 0 }
        .sortedByDescending { it.lastReplyAt }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Notifikasi", style = MaterialTheme.typography.titleLarge) },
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
        if (unreadAccounts.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "Tidak ada balasan baru",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Balasan Muse dari akun-akunmu akan muncul di sini.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(unreadAccounts, key = { it.id }) { account ->
                    NotificationItem(
                        account = account,
                        onClick = { onOpenAccount(account) },
                    )
                }
                item { Spacer(modifier = Modifier.height(16.dp)) }
            }
        }
    }
}

/** Satu baris notifikasi: avatar + nama + badge unread + cuplikan + waktu. */
@Composable
fun NotificationItem(
    account: Account,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = Color(account.accentColor)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = accent.copy(alpha = 0.55f),
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick),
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
            Box {
                AccountAvatar(
                    initial = account.avatarInitial,
                    accentColor = accent,
                    size = 52.dp,
                    bitmap = account.avatarBitmap,
                )
                Badge(
                    containerColor = MuseHubColors.Danger,
                    modifier = Modifier.align(Alignment.TopEnd),
                ) {
                    Text(account.unreadCount.toString())
                }
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = account.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (account.lastReplyAt > 0L) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = formatRelativeTime(account.lastReplyAt),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = account.lastReplySnippet.ifBlank { "Muse selesai menjawab" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
