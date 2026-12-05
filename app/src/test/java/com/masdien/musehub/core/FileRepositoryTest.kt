package com.masdien.musehub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.8 — deteksi file APK untuk jalur instalasi
 * (murni, tanpa I/O / tanpa framework Android).
 */
class FileRepositoryTest {

    @Test
    fun isApkFile_byExtension() {
        assertTrue(RealFileRepository.isApkFile("MuseHub-v1.0.8.apk", null))
        assertTrue(RealFileRepository.isApkFile("app.APK", "application/octet-stream"))
        assertFalse(RealFileRepository.isApkFile("foto.jpg", null))
        assertFalse(RealFileRepository.isApkFile("video.mp4", null))
        assertFalse(RealFileRepository.isApkFile("arsip.zip", null))
        assertFalse(RealFileRepository.isApkFile("tanpa-ekstensi", null))
    }

    @Test
    fun isApkFile_byMimeType() {
        assertTrue(
            RealFileRepository.isApkFile(
                "tanpa-ekstensi",
                "application/vnd.android.package-archive",
            ),
        )
        assertFalse(
            RealFileRepository.isApkFile("doc.pdf", "application/pdf"),
        )
    }

    @Test
    fun apkMimeType_constant() {
        assertEquals(
            "application/vnd.android.package-archive",
            RealFileRepository.APK_MIME_TYPE,
        )
    }
}
