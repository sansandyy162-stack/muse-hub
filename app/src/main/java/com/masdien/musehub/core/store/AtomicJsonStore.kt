package com.masdien.musehub.core.store

import android.content.Context
import java.io.File

/**
 * Baca/tulis file JSON kecil secara atomik (tmp + rename).
 *
 * Pola audit §6: pembaca tidak pernah melihat file setengah tertulis.
 * `filesDir` dipakai bersama semua proses aplikasi (UID sama), jadi file
 * di sini terlihat proses akun maupun proses dashboard — beda dengan
 * SharedPreferences yang di-cache per proses dan tidak bisa diandalkan
 * lintas proses.
 */
object AtomicJsonStore {

    /** File di filesDir/<dir>/<name>; direktori dibuat bila belum ada. */
    fun file(context: Context, dir: String, name: String): File {
        val d = File(context.filesDir, dir).apply { if (!exists()) mkdirs() }
        return File(d, name)
    }

    /** Baca isi file; null bila file tidak ada / gagal dibaca. */
    fun read(file: File): String? = try {
        if (file.exists()) file.readText() else null
    } catch (e: Exception) {
        null
    }

    /**
     * Tulis atomik: tulis file `.tmp` lalu rename ke target.
     * Fallback: tulis langsung + hapus tmp bila rename gagal.
     */
    fun writeAtomic(file: File, content: String): Boolean = try {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
        true
    } catch (e: Exception) {
        false
    }

    fun delete(file: File): Boolean = try {
        file.delete()
    } catch (e: Exception) {
        false
    }
}
