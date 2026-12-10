package com.masdien.musehub.model

/**
 * Satu akun Muse yang dikelola Muse Hub.
 *
 * Keputusan user (5 Des 2026, dikunci):
 * - Token free ditampilkan sebagai SISA dalam % (mis. 30% = sisa 30%).
 * - Token tambahan ditampilkan sebagai JUMLAH PEMAKAIAN dari total
 *   token tambahan (mis. terpakai 1% dari total 29B).
 */
data class Account(
    val id: String,
    /** Nama tampilan akun (diambil otomatis dari judul tab Muse di tahap 2). */
    val displayName: String,
    val email: String,
    /** Sisa token free, 0..100 (%). */
    val freeTokenPercent: Int,
    /** Pemakaian token tambahan, 0..100 (% dari total token tambahan). null = belum terbaca (bukan 0% palsu). */
    val extraTokenUsedPercent: Int?,
    /** Total token tambahan, mis. "29B". Ditampilkan apa adanya. */
    val extraTokenTotalLabel: String,
    /** Jumlah pesan belum dibaca; 0 = tidak ada badge. */
    val unreadCount: Int,
    /** Label "Terakhir dibuka" yang sudah diformat, mis. "2 jam yang lalu". */
    val lastOpenedLabel: String,
    /** Warna aksen kartu (ARGB). Dipakai untuk ring avatar + aksen. */
    val accentColor: Long,
    /** Apakah akun ini sedang login (false = "Perlu login"). */
    val isLoggedIn: Boolean = true,
    /** Foto karakter/avatar. Tahap 1: inisial huruf; tahap 2: foto dari halaman Muse. */
    val avatarInitial: String = displayName.firstOrNull()?.toString() ?: "?",
    /** Bitmap foto avatar (cache AvatarStore) — null = fallback huruf awal. */
    val avatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
    /** Teks mentah token tambahan dari Server Action, apa adanya —
     *  dipakai diagnostik (long-press bar token, v1.0.5). */
    val rawExtraText: String = "",
    /** Kapan token terakhir berhasil dibaca (epoch ms, 0 = belum pernah). */
    val tokenCheckedAt: Long = 0L,
    /** Diagnostik jalur in-page terakhir (v1.0.30) — teks ringkas nama
     *  action + tahap + alasan, tanpa nilai sensitif.
     *  v1.0.32: jejak lengkap cek terakhir (in-page + POST + DOM). */
    val tokenDiagnostic: String = "",
    /** Jalur yang berhasil membaca nilai token ini (v1.0.32):
     *  'in-page' / 'post' / 'dom'; "" = tidak diketahui (data lama). */
    val tokenOrigin: String = "",
    /** Cuplikan balasan terakhir (max 140 karakter, dari NotifyBridge). */
    val lastReplySnippet: String = "",
    /** Kapan balasan terakhir selesai (epoch ms, 0 = belum ada). */
    val lastReplyAt: Long = 0L,
)

/** Kategori file di menu File Download (sesuai referensi user). */
enum class FileCategory { PHOTO, VIDEO, OTHER }

data class FileCategoryStat(
    val category: FileCategory,
    val fileCount: Int,
    /** Total ukuran yang sudah diformat, mis. "2,1 GB". */
    val totalSizeLabel: String,
)

/** Satu file hasil download dari akun-akun Muse. */
data class DownloadedFile(
    val id: String,
    val name: String,
    val category: FileCategory,
    /** Ukuran yang sudah diformat, mis. "4,2 MB". */
    val sizeLabel: String,
    /** Status download — tahap 1 selalu "Selesai" (sesuai referensi). */
    val statusLabel: String = "Selesai",
    /** Tanggal yang sudah diformat, mis. "Kemarin" / "2 hari lalu". */
    val dateLabel: String,
)
