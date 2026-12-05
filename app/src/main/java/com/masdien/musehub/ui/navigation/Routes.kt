package com.masdien.musehub.ui.navigation

/** Rute navigasi Muse Hub (NavHost di MainActivity). */
object Routes {
    const val DASHBOARD = "dashboard"
    const val FILES = "files"

    /** Pusat notifikasi (v1.0.5) — dibuka dari lonceng di dashboard. */
    const val NOTIFICATIONS = "notifications"

    /** Monitor RAM & CPU (v1.0.6) — dibuka dari drawer dashboard. */
    const val MONITOR = "monitor"

    /** Diagnostik Native PoC (M4) — dibuka dari drawer dashboard. */
    const val NATIVE_POC = "native_poc"

    /** Ruang relay (R3) — daftar room, dibuka dari drawer dashboard. */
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
