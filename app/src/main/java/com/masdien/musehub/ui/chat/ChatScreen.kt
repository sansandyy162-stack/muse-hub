package com.masdien.musehub.ui.chat

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.masdien.musehub.model.Account
import com.masdien.musehub.ui.components.AccountAvatar
import com.masdien.musehub.ui.theme.MuseHubColors
import com.masdien.musehub.ui.theme.isDarkScheme

/**
 * Layar chat — WebView dibatasi, header atas seperti tab browser.
 * Visi user (5 Des 2026): satu tab per akun (avatar kecil + nama),
 * tab aktif ter-highlight, pindah akun tinggal klik tab; bubble/titik
 * merah di tab yang ada pesan belum dibaca.
 *
 * CATATAN VERIFIKASI: muse.ai DIBLOKIR dari VM ini, jadi tampilan
 * WebView TIDAK bisa diverifikasi di sini — verifikasi visual hanya
 * bisa di HP user (tahap 2).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ChatScreen(
    accountId: String,
    accounts: List<Account>,
    onSelectAccount: (Account) -> Unit,
    onBackToDashboard: () -> Unit,
    /**
     * Dipanggil ChatActivity tepat sesudah WebView dibuat, SEBELUM
     * loadUrl — untuk memasang setting + client + bridge
     * (ChatActivity.configureChatWebView). Tanpa hook ini inject
     * token/notifikasi/download tidak jalan.
     *
     * Return true = boleh loadUrl muse.ai sekarang. Return false
     * (v1.0.36, gerbang proxy: override sedang dipasang atau proxy
     * aktif tapi tidak bisa diterapkan) = JANGAN muat apa pun —
     * ChatActivity yang memuat halaman sesudah gerbang terbuka
     * atau menampilkan halaman error proxy.
     */
    onWebViewCreated: (WebView) -> Boolean = { true },
    /** Ketuk × di tab: akhiri WebView/sesi akun itu (hemat RAM, v1.0.5). */
    onTabClose: (Account) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // v1.0.4: activeId SELALU = accountId activity ini. Klik tab TIDAK
    // boleh mengganti activeId lokal — dulu itu membuat ChatScreen
    // membangun WebView akun tujuan di dalam proses akun sekarang
    // (sesi salah) + loadUrl segar, sebelum activity tujuan dibawa ke
    // depan. Pindah tab kini murni lewat onSelectAccount
    // (REORDER_TO_FRONT, tanpa animasi).
    val activeId = accountId
    val activeAccount = accounts.firstOrNull { it.id == activeId }
        ?: accounts.firstOrNull()
    // Satu WebView per akun, dipertahankan selama layar hidup.
    val webViews = remember { mutableMapOf<String, WebView>() }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Bar atas SATU baris (revisi v1.0.5, 5 Des 17:51): [Home]
            // [daftar tab scrollable] [refresh]. Judul nama akun dihapus
            // — sudah terwakili oleh tab aktif. Tombol Home + refresh
            // fixed; LazyRow tab mengambil sisa lebar (weight) dan
            // tetap bisa di-scroll, jadi tidak overflow di layar sempit.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // v1.0.5: tombol kembali diganti tombol Home — selalu ke
                // Dashboard aplikasi (intent eksplisit di ChatActivity),
                // bukan sekadar finish(). System back tetap WebView.goBack
                // lalu keluar (tidak diubah).
                IconButton(
                    onClick = onBackToDashboard,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Filled.Home, contentDescription = "Ke Dashboard")
                }
                // Header tab browser — satu tab per akun (compact).
                BrowserTabBar(
                    accounts = accounts,
                    activeAccountId = activeId,
                    onTabClick = { account ->
                        // v1.0.4: klik tab HANYA memanggil onSelectAccount —
                        // jangan sentuh activeId (lihat komentar di atas).
                        onSelectAccount(account)
                    },
                    onTabClose = onTabClose,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        activeAccount?.let { webViews[it.id]?.reload() }
                    },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Muat ulang")
                }
            }
            // Garis pemisah bawah bar atas.
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outline)
            )

            // Area WebView — satu WebView per akun, di-swap di dalam
            // satu container saat tab berganti. Tiap ChatActivity jalan
            // di proses :acc_* sendiri (isolasi v1), jadi WebView di
            // sini sudah terisolasi per akun.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
            ) {
                if (activeAccount != null) {
                    AndroidView(
                        factory = { context ->
                            android.widget.FrameLayout(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            }
                        },
                        update = { container ->
                            val webView = webViews.getOrPut(activeAccount.id) {
                                WebView(container.context).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                    settings.apply {
                                        javaScriptEnabled = true
                                        domStorageEnabled = true
                                        cacheMode = WebSettings.LOAD_DEFAULT
                                    }
                                    // Hook integrasi v1: ChatActivity
                                    // memasang client + bridge di sini,
                                    // SEBELUM halaman dimuat. Return
                                    // false = gerbang proxy menahan
                                    // muat (v1.0.36) — ChatActivity
                                    // yang memuat sesudahnya.
                                    if (onWebViewCreated(this)) {
                                        loadUrl("https://muse.ai")
                                    }
                                }
                            }
                            if (container.childCount == 0 || container.getChildAt(0) !== webView) {
                                container.removeAllViews()
                                // Lepas dari parent lama bila masih menempel.
                                (webView.parent as? ViewGroup)?.removeView(webView)
                                container.addView(webView)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = "Belum ada akun. Tambah akun dari Dashboard.",
                        modifier = Modifier.align(Alignment.Center),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Header tab ala browser: tab berisi avatar kecil + nama akun.
 * Tab aktif: latar permukaan + border bawah neon. Tab dengan pesan
 * belum dibaca: bubble merah berisi angka (atau titik bila banyak).
 * Tiap tab punya tombol × (v1.0.5) untuk mengakhiri WebView/sesi akun
 * itu dan membebaskan RAM — ketuk × tidak ikut memilih tab.
 *
 * Revisi v1.0.5 (5 Des 17:51): tab COMPACT dan bar ini menyatu dengan
 * bar atas [Home] [tab] [refresh] — jadi LazyRow ini TIDAK melukis
 * background / garis pemisah sendiri (sudah dari bar induk), dan
 * ukurannya dikecilkan (avatar, padding, badge, tombol ×) tapi tetap
 * terbaca. Dipakai dengan Modifier.weight(1f) supaya mengambil sisa
 * lebar dan bisa di-scroll tanpa overflow di layar sempit.
 */
@Composable
fun BrowserTabBar(
    accounts: List<Account>,
    activeAccountId: String,
    onTabClick: (Account) -> Unit,
    onTabClose: (Account) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Warna teks + latar tab aktif yang eksplisit per-tema (bug v1.0.0:
    // teks tab tidak terlihat di tema gelap). Nilai dicek di Color.kt:
    // gelap → broken white #F5F5F0 di atas tab aktif 0xFF2A3040
    // (lebih terang dari bar 0xFF1F2433); terang → hitam di atas putih.
    val isDark = isDarkScheme()
    val tabTextColor = if (isDark) MuseHubColors.TabTextDark else MuseHubColors.TabTextLight
    val activeTabBackground =
        if (isDark) MuseHubColors.TabActiveDark else MuseHubColors.TabActiveLight
    LazyRow(
        modifier = modifier
            .padding(horizontal = 2.dp, vertical = 2.dp),
    ) {
        items(accounts, key = { it.id }) { account ->
            val isActive = account.id == activeAccountId
            val accent = Color(account.accentColor)
            Row(
                modifier = Modifier
                    .padding(end = 6.dp)
                    .clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp))
                    .background(
                        if (isActive) activeTabBackground
                        else Color.Transparent
                    )
                    .border(
                        width = if (isActive) 1.dp else 0.dp,
                        color = if (isActive) MuseHubColors.NeonPurple else Color.Transparent,
                        shape = RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp),
                    )
                    .clickable { onTabClick(account) }
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    AccountAvatar(
                        initial = account.avatarInitial,
                        accentColor = accent,
                        size = 22.dp,
                        bitmap = account.avatarBitmap,
                    )
                    if (account.unreadCount > 0) {
                        Badge(
                            containerColor = MuseHubColors.Danger,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(12.dp),
                        ) {
                            Text(
                                text = if (account.unreadCount > 9) "9+" else account.unreadCount.toString(),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                                // Putih di atas merah (Danger) di kedua tema.
                                color = Color.White,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = account.displayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                    // Warna eksplisit sadar-tema (bug v1.0.0) — jangan
                    // andalkan warna default yang diwariskan.
                    color = tabTextColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.width(2.dp))
                // Titik merah kecil sebagai penanda tambahan bila ada unread.
                if (account.unreadCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(MuseHubColors.Danger)
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                }
                // Tombol × — akhiri sesi akun ini (v1.0.5). IconButton
                // punya clickable sendiri, jadi ketuk di sini TIDAK
                // memicu onTabClick pada Row di atas.
                IconButton(
                    onClick = { onTabClose(account) },
                    modifier = Modifier.size(18.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Tutup tab ${account.displayName}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}
