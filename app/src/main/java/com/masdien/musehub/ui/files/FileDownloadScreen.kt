package com.masdien.musehub.ui.files

import android.app.Activity
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.FilePermissionHelper
import com.masdien.musehub.core.FileRepository
import com.masdien.musehub.core.OpenFileResult
import com.masdien.musehub.model.DownloadedFile
import com.masdien.musehub.model.FileCategory
import com.masdien.musehub.model.FileCategoryStat
import com.masdien.musehub.ui.theme.MuseHubColors
import kotlinx.coroutines.launch

/**
 * Menu File Download — sesuai referensi-menu-file-download.jpg:
 * 3 kartu kategori (Foto / Video / File Lainnya — jumlah file +
 * total ukuran) + "Daftar File" (nama, ukuran, status Selesai,
 * tanggal, menu titik-tiga per file: Buka / Bagikan / Hapus).
 *
 * Data nyata dari [FileRepository] (scan subfolder "Muse Hub" di
 * dalam Downloads, v1.0.5 — bukan seluruh Downloads).
 * Ketuk kartu kategori untuk memfilter daftar; ketuk lagi untuk
 * menampilkan semua. Ikon kaca pembesar membuka kolom pencarian.
 *
 * Catatan API 33+: izin READ_MEDIA_* hanya membuka foto/video — file
 * lain (zip/pdf) dari aplikasi lain tetap tampil tapi bisa gagal
 * dibuka; file hasil download aplikasi ini sendiri selalu bisa dibuka.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileDownloadScreen(
    repository: FileRepository,
    activity: Activity,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var stats by remember { mutableStateOf<List<FileCategoryStat>>(emptyList()) }
    var files by remember { mutableStateOf<List<DownloadedFile>>(emptyList()) }
    var hasPermission by remember { mutableStateOf<Boolean?>(null) }
    var selectedCategory by remember { mutableStateOf<FileCategory?>(null) }
    var showSearch by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    fun refresh() {
        scope.launch {
            val ok = FilePermissionHelper.ensurePermission(activity)
            hasPermission = ok
            if (!ok) return@launch
            stats = repository.categoryStats()
            files = repository.listFiles(selectedCategory)
        }
    }

    LaunchedEffect(selectedCategory) { refresh() }

    val visibleFiles = remember(files, query) {
        if (query.isBlank()) files
        else files.filter { it.name.contains(query, ignoreCase = true) }
    }

    fun onFileAction(file: DownloadedFile, action: String) {
        scope.launch {
            // "open" punya hasil sendiri (v1.0.8): .apk yang belum
            // diizinkan "Install aplikasi tak dikenal" menampilkan
            // toast penjelasan (pengguna sudah diarahkan ke Settings),
            // bukan toast gagal generik.
            if (action == "open") {
                when (repository.openFile(file.id)) {
                    OpenFileResult.Opened -> { /* terbuka — tanpa toast */ }
                    OpenFileResult.NeedsInstallPermission -> Toast.makeText(
                        context,
                        "Izinkan 'Install aplikasi tak dikenal' untuk Muse Hub, lalu ketuk Buka lagi",
                        Toast.LENGTH_LONG,
                    ).show()
                    OpenFileResult.Failed -> Toast.makeText(
                        context,
                        "Tidak bisa membuka ${file.name} di perangkat ini",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return@launch
            }
            val ok = when (action) {
                "share" -> repository.shareFile(file.id)
                "delete" -> repository.deleteFile(file.id)
                else -> false
            }
            if (action == "delete") {
                refresh()
                Toast.makeText(
                    context,
                    if (ok) "Dihapus: ${file.name}" else "Gagal menghapus ${file.name}",
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (!ok) {
                Toast.makeText(
                    context,
                    "Tidak bisa membuka ${file.name} di perangkat ini",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("File Download", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                actions = {
                    IconButton(onClick = { showSearch = !showSearch }) {
                        Icon(Icons.Filled.Search, contentDescription = "Cari file")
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    stats.forEach { stat ->
                        CategoryCard(
                            stat = stat,
                            selected = selectedCategory == stat.category,
                            onClick = {
                                selectedCategory =
                                    if (selectedCategory == stat.category) null else stat.category
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (showSearch) {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("Cari nama file") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                Text(
                    text = "Daftar File",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (hasPermission == false) {
                item {
                    Text(
                        text = "Izin membaca file ditolak — aktifkan izin penyimpanan/media di Pengaturan aplikasi untuk melihat file.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (visibleFiles.isEmpty()) {
                item {
                    Text(
                        text = if (files.isEmpty()) "Belum ada file dari Muse Hub."
                        else "Tidak ada file yang cocok.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(visibleFiles, key = { it.id }) { file ->
                FileRow(
                    file = file,
                    onOpen = { onFileAction(file, "open") },
                    onShare = { onFileAction(file, "share") },
                    onDelete = { onFileAction(file, "delete") },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
            }
        }
    }
}

/** Kartu kategori — warna border/ikon mengikuti referensi. */
@Composable
fun CategoryCard(
    stat: FileCategoryStat,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (label, icon, color) = when (stat.category) {
        FileCategory.PHOTO -> Triple("Foto", Icons.Filled.Image, MuseHubColors.NeonPurple)
        FileCategory.VIDEO -> Triple("Video", Icons.Filled.Videocam, MuseHubColors.NeonCyan)
        FileCategory.OTHER -> Triple("File Lainnya", Icons.Filled.FolderZip, MuseHubColors.NeonAmber)
    }
    Card(
        modifier = modifier
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = color.copy(alpha = if (selected) 1f else 0.7f),
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) color.copy(alpha = 0.12f)
            else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(text = label, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(10.dp))
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = color,
                modifier = Modifier.size(48.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "${stat.fileCount} File",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stat.totalSizeLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Satu baris file + menu titik-tiga (Buka / Bagikan / Hapus). */
@Composable
fun FileRow(
    file: DownloadedFile,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val (icon, color) = fileIcon(file.category)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = 0.15f))
                .border(1.dp, color.copy(alpha = 0.6f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "${file.sizeLabel} • ${file.statusLabel} • ${file.dateLabel}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menuExpanded = true }) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Opsi file")
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text("Buka") },
                    onClick = { menuExpanded = false; onOpen() },
                )
                DropdownMenuItem(
                    text = { Text("Bagikan") },
                    onClick = { menuExpanded = false; onShare() },
                )
                DropdownMenuItem(
                    text = { Text("Hapus") },
                    onClick = { menuExpanded = false; onDelete() },
                )
            }
        }
    }
}

private fun fileIcon(category: FileCategory): Pair<ImageVector, Color> = when (category) {
    FileCategory.PHOTO -> Icons.Filled.Image to MuseHubColors.NeonPurple
    FileCategory.VIDEO -> Icons.Filled.Videocam to MuseHubColors.NeonCyan
    FileCategory.OTHER -> Icons.Filled.FolderZip to MuseHubColors.NeonAmber
}
