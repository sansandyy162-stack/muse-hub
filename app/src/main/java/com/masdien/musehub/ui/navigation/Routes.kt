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

    // Chat BUKAN rute NavHost: tiap akun dibuka sebagai ChatActivity
    // terpisah di proses :acc_* (lihat ChatActivity.intentFor).
}
