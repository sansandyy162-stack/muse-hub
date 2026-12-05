package com.masdien.musehub.data

import androidx.compose.runtime.mutableStateListOf
import com.masdien.musehub.model.Account
import com.masdien.musehub.model.DownloadedFile
import com.masdien.musehub.model.FileCategory
import com.masdien.musehub.model.FileCategoryStat

/**
 * Data demo tahap 1.
 *
 * TAHAP 2: ganti dengan AccountStore sungguhan (DataStore/Room) +
 * TokenProvider + SessionManager. Semua layar membaca dari objek ini
 * supaya pergantian sumber data tidak mengubah UI.
 */
object DemoData {

    /** Akun demo — Dhy, Myong, Elio (tim) + 2 akun contoh. */
    val accounts = mutableStateListOf(
        Account(
            id = "dhy",
            displayName = "Dhy",
            email = "dhy@musehub.local",
            freeTokenPercent = 72,
            extraTokenUsedPercent = 1,
            extraTokenTotalLabel = "29B",
            unreadCount = 3,
            lastOpenedLabel = "2 jam yang lalu",
            accentColor = 0xFF22C55E,
        ),
        Account(
            id = "myong",
            displayName = "Myong",
            email = "myong@musehub.local",
            freeTokenPercent = 45,
            extraTokenUsedPercent = 2,
            extraTokenTotalLabel = "29B",
            unreadCount = 0,
            lastOpenedLabel = "Kemarin",
            accentColor = 0xFF3B82F6,
        ),
        Account(
            id = "elio",
            displayName = "Elio",
            email = "elio@musehub.local",
            freeTokenPercent = 18,
            extraTokenUsedPercent = 0,
            extraTokenTotalLabel = "29B",
            unreadCount = 7,
            lastOpenedLabel = "2 jam yang lalu",
            accentColor = 0xFFA855F7,
        ),
        Account(
            id = "contoh-a",
            displayName = "Akun Contoh A",
            email = "contoh.a@gmail.com",
            freeTokenPercent = 85,
            extraTokenUsedPercent = 0,
            extraTokenTotalLabel = "29B",
            unreadCount = 0,
            lastOpenedLabel = "Kemarin",
            accentColor = 0xFF06B6D4,
        ),
        Account(
            id = "contoh-b",
            displayName = "Akun Contoh B",
            email = "contoh.b@gmail.com",
            freeTokenPercent = 25,
            extraTokenUsedPercent = 5,
            extraTokenTotalLabel = "29B",
            unreadCount = 12,
            lastOpenedLabel = "3 hari lalu",
            accentColor = 0xFFF59E0B,
        ),
    )

    fun accountById(id: String): Account? = accounts.firstOrNull { it.id == id }

    fun addAccount(name: String, email: String) {
        accounts.add(
            Account(
                id = "akun-${System.currentTimeMillis()}",
                displayName = name.ifBlank { "Akun Baru" },
                email = email.ifBlank { "belum diisi" },
                freeTokenPercent = 100,
                extraTokenUsedPercent = 0,
                extraTokenTotalLabel = "29B",
                unreadCount = 0,
                lastOpenedLabel = "Baru saja",
                accentColor = 0xFF8B5CF6,
                isLoggedIn = false,
            )
        )
    }

    /** Statistik kategori — angka sesuai referensi-menu-file-download.jpg. */
    val fileCategoryStats = listOf(
        FileCategoryStat(FileCategory.PHOTO, 45, "2,1 GB"),
        FileCategoryStat(FileCategory.VIDEO, 12, "8,4 GB"),
        FileCategoryStat(FileCategory.OTHER, 29, "550 MB"),
    )

    /** Daftar file demo — nama/ukuran/tanggal sesuai referensi user. */
    val downloadedFiles = listOf(
        DownloadedFile("f1", "DSC_1092.jpg", FileCategory.PHOTO, "4,2 MB", dateLabel = "Kemarin"),
        DownloadedFile("f2", "B-roll_Cinematic.mp4", FileCategory.VIDEO, "154,5 MB", dateLabel = "2 hari lalu"),
        DownloadedFile("f3", "Muse_Preset_Hub.zip", FileCategory.OTHER, "18,3 MB", dateLabel = "3 hari lalu"),
        DownloadedFile("f4", "Lirik_Lagu.docx", FileCategory.OTHER, "152 KB", dateLabel = "5 hari lalu"),
        DownloadedFile("f5", "Logo_Draft.png", FileCategory.PHOTO, "1,8 MB", dateLabel = "5 hari lalu"),
    )
}
