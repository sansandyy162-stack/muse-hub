package com.masdien.musehub.ui.navigation

/** Rute navigasi Muse Hub (NavHost di MainActivity). */
object Routes {
    const val DASHBOARD = "dashboard"
    const val FILES = "files"

    /** Pusat notifikasi (v1.0.5) — dibuka dari lonceng di dashboard. */
    const val NOTIFICATIONS = "notifications"

    /** Monitor RAM & CPU (v1.0.6) — dibuka dari footer (v1.0.13). */
    const val MONITOR = "monitor"

    /** Diagnostik Native PoC (M4) — dibuka dari Konfig testing di
     *  Setting (v1.0.13; dulu dari drawer). */
    const val NATIVE_POC = "native_poc"

    /** Layar Setting (v1.0.13) — dibuka dari footer. */
    const val SETTINGS = "settings"

    /**
     * Item navigasi footer (v1.0.13) — menggantikan drawer/sidebar.
     * Tepat 4 item; layar lain (notifikasi, Native PoC, ruang relay,
     * buat room, chat room) BUKAN tujuan footer — dibuka dari
     * tempatnya masing-masing (lonceng, Setting, kartu Agen Hub).
     */
    object FooterNav {
        data class Item(val route: String, val label: String)

        val ITEMS: List<Item> = listOf(
            Item(DASHBOARD, "Dashboard"),
            Item(MONITOR, "Monitoring RAM"),
            Item(FILES, "Download"),
            Item(SETTINGS, "Setting"),
        )

        /** Rute-rute yang menampilkan footer (tujuan footer saja). */
        val ROUTES: Set<String> = ITEMS.map { it.route }.toSet()
    }

    /** Agen Hub (R3, dulu "Ruang Relay") — daftar room, dibuka dari kartu Agen Hub
     *  di dashboard / entri Konfig testing di Setting (v1.0.13). */
    const val ROOMS = "rooms"

    /** Buat room relay baru (R3). */
    const val ROOM_CREATE = "room_create"

    /** Chat satu room relay (R3) — argumen: roomId. */
    const val ROOM_CHAT = "room/{roomId}"

    /** Rute chat room untuk satu roomId. */
    fun roomChat(roomId: String): String = "room/$roomId"

    // Chat BUKAN rute NavHost: tiap akun dibuka sebagai ChatActivity
    // terpisah di proses :acc_* (lihat ChatActivity.intentFor).
}
