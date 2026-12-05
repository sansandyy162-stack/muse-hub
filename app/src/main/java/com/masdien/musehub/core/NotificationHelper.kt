package com.masdien.musehub.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import com.masdien.musehub.MainActivity

/**
 * Notifikasi sistem "Muse selesai menjawab" — satu per akun.
 * Dipanen dari audit `docs/audit-harvest.md` §3.3
 * (Circle-Muse `NotificationHelper.kt`).
 *
 * - Channel `muse_reply_done` ("Muse selesai menjawab"),
 *   `IMPORTANCE_DEFAULT`, dibuat sekali via [ensureChannel].
 *   Kalau user mematikan channel di Pengaturan HP, notifikasi tidak
 *   tampil sampai dihidupkan lagi.
 * - Satu notifikasi per akun, ID = `1000 + slotIndex` (tiap akun tidak
 *   saling menimpa). Judul = nama akun, isi = cuplikan baris pertama
 *   jawaban (atau "Muse selesai menjawab"), `BigTextStyle`, tap →
 *   buka sesi akun itu, grup `muse_replies`, `autoCancel`.
 * - Ikon besar: drawable `ic_notification_large` (mark "M") dirender
 *   jadi Bitmap 192px; gagal / belum ada → notifikasi tetap tampil
 *   dengan small icon saja.
 * - Dipakai API framework langsung (tanpa androidx.core) supaya tidak
 *   menambah dependensi.
 *
 * CATATAN TARGET TAP (Muse Hub v1): tiap akun punya ChatActivity
 * sendiri di proses :acc_* (lihat `ChatActivity.kt` +
 * `AccountRegistry`). [NotifyBridge] memanggil [notifyReplyDone]
 * dengan `activityClass` = class activity slot itu, jadi ketuk
 * notifikasi langsung membuka sesi akun tersebut. Default
 * [MainActivity] hanya fallback bila slot tidak dikenal.
 *
 * Izin `POST_NOTIFICATIONS` (Android 13+) diminta sekali di
 * `MainActivity.onCreate`; file ini TIDAK meminta izin sendiri.
 */
object NotificationHelper {

    /** Channel notifikasi balasan selesai. */
    const val CHANNEL_REPLY = "muse_reply_done"

    /** Grup bersama notifikasi per akun + ringkasan badge ([BadgeHelper]). */
    const val GROUP_KEY = "muse_replies"

    /** Extra intent tap notifikasi: id slot akun yang harus dibuka. */
    const val EXTRA_SLOT_ID = "slotId"

    /** ID notifikasi per akun = [BASE_NOTIFICATION_ID] + slotIndex. */
    private const val BASE_NOTIFICATION_ID = 1000

    private const val LARGE_ICON_SIZE_PX = 192

    /**
     * Nomor slot untuk satu slotId (audit §3.3: acc_dhy = 0).
     * Slot tak dikenal mendapat nomor deterministik di luar rentang
     * 0..9 (supaya ID-nya tidak menabrak ringkasan badge ID 999 atau
     * slot lain).
     */
    fun slotIndexFor(slotId: String): Int = when (slotId) {
        "acc_dhy" -> 0
        "acc_elio" -> 1
        "acc_myon" -> 2
        "acc_04" -> 3
        "acc_05" -> 4
        "acc_06" -> 5
        "acc_07" -> 6
        "acc_08" -> 7
        "acc_09" -> 8
        "acc_10" -> 9
        else -> 10 + (slotId.hashCode() and 0x7FFFFFFF) % 90
    }

    /** Buat channel sekali (idempotent — aman dipanggil berulang). */
    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_REPLY) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_REPLY,
                "Muse selesai menjawab",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    /**
     * Tampilkan (atau perbarui) notifikasi "selesai menjawab" satu akun.
     *
     * @param slotId Id slot akun, mis. "acc_dhy".
     * @param displayName Nama tampil akun — judul notifikasi.
     * @param snippet Cuplikan jawaban (max 140 karakter dari JS);
     *   kosong → teks default "Muse selesai menjawab".
     * @param activityClass Activity yang dibuka saat notifikasi diketuk.
     *   Isi class ChatActivity slot itu (via AccountRegistry) supaya
     *   ketuk notifikasi langsung membuka sesi akun tersebut; default
     *   [MainActivity] hanya sebagai fallback bila slot tidak dikenal.
     */
    fun notifyReplyDone(
        context: Context,
        slotId: String,
        displayName: String,
        snippet: String,
        activityClass: Class<*> = MainActivity::class.java,
    ) {
        ensureChannel(context)
        val slotIndex = slotIndexFor(slotId)
        val firstLine = snippet
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: "Muse selesai menjawab"
        val fullText = snippet.trim().ifEmpty { "Muse selesai menjawab" }

        val intent = Intent(context, activityClass).apply {
            putExtra(EXTRA_SLOT_ID, slotId)
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        // Request code berbeda per slotIndex (audit §3.3) supaya
        // PendingIntent tiap akun tidak saling menimpa.
        val pendingIntent = PendingIntent.getActivity(
            context,
            slotIndex,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(context, CHANNEL_REPLY)
            .setContentTitle(displayName)
            .setContentText(firstLine)
            .setStyle(Notification.BigTextStyle().bigText(fullText))
            .setSmallIcon(com.masdien.musehub.R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY)
            .setWhen(System.currentTimeMillis())
        largeIconBitmap(context)?.let { builder.setLargeIcon(it) }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(BASE_NOTIFICATION_ID + slotIndex, builder.build())
    }

    /** Cabut notifikasi "selesai menjawab" satu akun (mis. saat balasan baru mulai). */
    fun cancelForSlot(context: Context, slotId: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(BASE_NOTIFICATION_ID + slotIndexFor(slotId))
    }

    /**
     * Ikon besar 192px dari drawable `ic_notification_large` (mark "M").
     * Drawable dicari runtime via `getIdentifier` — belum ada di proyek
     * saat file ini ditulis (TODO: tambahkan drawable mark "M" di
     * `res/drawable/ic_notification_large.xml`); selama belum ada,
     * return null dan notifikasi tampil dengan small icon saja.
     */
    private fun largeIconBitmap(context: Context): Bitmap? {
        return try {
            val resId = context.resources.getIdentifier(
                "ic_notification_large", "drawable", context.packageName,
            )
            if (resId == 0) return null
            val drawable = context.getDrawable(resId) ?: return null
            val bitmap = Bitmap.createBitmap(
                LARGE_ICON_SIZE_PX, LARGE_ICON_SIZE_PX, Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, LARGE_ICON_SIZE_PX, LARGE_ICON_SIZE_PX)
            drawable.draw(canvas)
            bitmap
        } catch (e: Exception) {
            null
        }
    }
}
