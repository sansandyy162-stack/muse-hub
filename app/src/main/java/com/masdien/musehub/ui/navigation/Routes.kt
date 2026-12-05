package com.masdien.musehub.ui.navigation

/** Rute navigasi Muse Hub (NavHost di MainActivity). */
object Routes {
    const val DASHBOARD = "dashboard"
    const val FILES = "files"

    // Chat BUKAN rute NavHost: tiap akun dibuka sebagai ChatActivity
    // terpisah di proses :acc_* (lihat ChatActivity.intentFor).
}
