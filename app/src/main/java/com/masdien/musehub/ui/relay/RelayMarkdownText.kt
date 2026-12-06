package com.masdien.musehub.ui.relay

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.ClickableText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import com.masdien.musehub.core.relay.RelayMarkdown

/**
 * Teks balasan agen yang dirender SESUAI ASLI (v1.0.20 — "jawaban
 * tampil sesuai aslinya").
 *
 * - Huruf besar/kecil, spasi, dan tanda baca tampil VERBATIM —
 *   parser ([RelayMarkdown]) tidak mengubah isi apa pun; jalur
 *   relay juga tidak menormalkan case (hanya `trim()` di ujung
 *   pesan saat dicatat).
 * - `**tebal**` → tebal sungguhan; `*miring*` → miring sungguhan;
 *   `` `kode` `` → monospace; tautan (markdown maupun URL telanjang)
 *   → BIRU + garis bawah + BISA DIKLIK (buka via UriHandler).
 * - Penanda yang tidak berpasangan tampil sebagai teks biasa.
 * - Teks yang disalin lewat menu "Salin" adalah teks ASLI
 *   ([RelayRoom.TranscriptEntry.text]) — BUKAN hasil render ini.
 */

/** Warna tautan di kartu agen (permukaan terang/gelap) — biru. */
@Composable
fun relayLinkColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFF64B5F6) else Color(0xFF1565C0)

/** Warna tautan di bubble admin (gradien ungu-biru) — biru terang supaya terbaca. */
val adminLinkColor: Color = Color(0xFF90CAF9)

/**
 * Ubah teks markdown ringkas menjadi [AnnotatedString] — MURNI
 * (tanpa Compose runtime di luar builder ini) supaya logika
 * segmennya bisa diikuti dari [RelayMarkdown.parse].
 */
fun buildRelayAnnotatedString(
    text: String,
    linkColor: Color,
    codeBackground: Color,
): AnnotatedString = buildAnnotatedString {
    for (segment in RelayMarkdown.parse(text)) {
        when (segment) {
            is RelayMarkdown.Segment.Text -> append(segment.text)
            is RelayMarkdown.Segment.Bold ->
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(segment.text)
                }
            is RelayMarkdown.Segment.Italic ->
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(segment.text)
                }
            is RelayMarkdown.Segment.Code ->
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBackground,
                    ),
                ) { append(segment.text) }
            is RelayMarkdown.Segment.Link -> {
                pushStringAnnotation(tag = "URL", annotation = segment.url)
                withStyle(
                    SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline,
                    ),
                ) { append(segment.text) }
                pop()
            }
        }
    }
}

/**
 * Teks dengan format markdown ringkas + tautan yang bisa diklik.
 * [color] = warna teks utama; [linkColor] = warna tautan (biru).
 */
@Composable
fun RelayMarkdownText(
    text: String,
    style: TextStyle,
    color: Color,
    linkColor: Color,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    val codeBackground = color.copy(alpha = 0.12f)
    val annotated = remember(text, linkColor, codeBackground) {
        buildRelayAnnotatedString(text, linkColor, codeBackground)
    }
    ClickableText(
        text = annotated,
        style = style.copy(color = color),
        modifier = modifier,
        onClick = { offset ->
            // Hanya offset yang tepat di atas anotasi URL yang
            // membuka tautan; ketukan di teks biasa tidak berbuat apa-apa.
            annotated.getStringAnnotations(tag = "URL", start = offset, end = offset)
                .firstOrNull()
                ?.let { annotation ->
                    // Hanya http(s) yang dibuka — skema lain (tel:,
                    // javascript:, …) tidak pernah dieksekusi dari
                    // teks balasan agen.
                    val url = annotation.item
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        runCatching { uriHandler.openUri(url) }
                    }
                }
        },
    )
}
