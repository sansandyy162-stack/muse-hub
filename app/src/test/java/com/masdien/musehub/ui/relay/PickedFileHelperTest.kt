package com.masdien.musehub.ui.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Salinan file dari picker (v1.0.35, bug 5) — "kadang bisa, kadang
 * tidak" karena SIZE picker dipakai sebagai kontrak byte dan query
 * metadata yang gagal langsung menggagalkan salinan. Yang diuji di
 * sini: nama cadangan + pesan per penyebab (murni). Salinan
 * ContentResolver sungguhan TIDAK bisa dibuktikan dari VM — itu wajib
 * diuji user di HP nyata (foto lokal + foto cloud).
 */
class PickedFileHelperTest {

    @Test
    fun deriveNameFromUriSegment() {
        assertEquals(
            "foto-liburan.jpg",
            derivePickedFileName(
                "content://media/external/images/media/123/foto-liburan.jpg",
                "image/jpeg",
            ),
        )
    }

    @Test
    fun deriveNameFallsBackToFileWithMimeExtension() {
        // Segmen terakhir URI adalah ID media tanpa nama file — ID itu
        // dipakai sebagai nama + ekstensi dari MIME.
        assertEquals(
            "12345.jpg",
            derivePickedFileName(
                "content://com.google.android.apps.photos.contentprovider/12345",
                "image/jpeg",
            ),
        )
        assertEquals(
            "99.png",
            derivePickedFileName("content://media/external/images/media/99", "image/png"),
        )
        // URI tanpa segmen terakhir sama sekali → fallback "file".
        assertEquals(
            "file.jpg",
            derivePickedFileName("content://media/external/images/media/", "image/jpeg"),
        )
    }

    @Test
    fun deriveNameSanitizesIllegalChars() {
        val name = derivePickedFileName(
            "content://provider/x/nama:file?baru.jpg",
            "image/jpeg",
        )
        assertTrue("tidak boleh ada ':' di nama file", !name.contains(':'))
        assertTrue("tidak boleh ada '?' di nama file", !name.contains('?'))
    }

    @Test
    fun failureMessagesAreSpecificPerReason() {
        // Pesan harus menyebut penyebabnya — bukan satu pesan generik
        // untuk semua kegagalan.
        val permission = pickFailureMessage(PickFailureReason.PERMISSION, isImage = true)
        assertTrue(permission.contains("kedaluwarsa"))

        val unreadable = pickFailureMessage(PickFailureReason.UNREADABLE, isImage = true)
        assertTrue(unreadable.contains("cloud"))

        val tooLarge = pickFailureMessage(PickFailureReason.TOO_LARGE, isImage = true)
        assertTrue(tooLarge.contains("200 MB"))

        val storage = pickFailureMessage(PickFailureReason.STORAGE, isImage = true)
        assertTrue(storage.contains("penyimpanan"))
    }

    @Test
    fun failureMessagesDifferForFiles() {
        val image = pickFailureMessage(PickFailureReason.UNREADABLE, isImage = true)
        val file = pickFailureMessage(PickFailureReason.UNREADABLE, isImage = false)
        assertTrue(image.contains("Gambar"))
        assertTrue(file.contains("File"))
    }
}
