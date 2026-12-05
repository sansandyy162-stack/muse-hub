package com.masdien.musehub.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.masdien.musehub.ui.theme.MuseHubColors

/**
 * Bar token sesuai keputusan user (5 Des 2026):
 * - Free Token: SISA dalam % + bar warna (hijau >50%, kuning 20–50%,
 *   merah <20%).
 * - Extra Token: JUMLAH PEMAKAIAN dari total token tambahan
 *   ("Extra: terpakai 1% dari 29B").
 *
 * Aturan tampilan (bug v1.0.0 — jumlah token tambahan tidak muncul):
 * - Baris Extra SELALU tampil, di baris SENDIRI (sebelumnya sebaris
 *   dengan Free sehingga bisa terpotong di kartu sempit).
 * - Ada data → tampilkan nilainya. Tidak ada data
 *   (`extraTokenUsedPercent == null`) → "Extra: belum terbaca".
 * - JANGAN pernah menampilkan 0% palsu sebagai data asli: 0% asli
 *   (terbaca 0% terpakai) dan "belum terbaca" (null) dibedakan.
 * - Bar tipis pemakaian Extra hanya tampil bila ada data.
 *
 * v1.0.5:
 * - `freeTokenPercent < 0` (belum terbaca) ditangani eksplisit —
 *   tampil "Free Token: belum terbaca" tanpa bar, bukan "-1%".
 * - Total Extra diketahui tapi pemakaian belum → "Extra: total 29B
 *   (pemakaian belum terbaca)" — totalnya data asli, bukan tebakan.
 * - Long-press bar ini (bila [onLongPress] diisi) membuka diagnostik
 *   token mentah di kartu dashboard. Hanya long-press yang ditangkap —
 *   ketuk biasa tetap diteruskan ke kartu (buka sesi).
 */
@Composable
fun TokenBar(
    freeTokenPercent: Int,
    extraTokenUsedPercent: Int?,
    extraTokenTotalLabel: String,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    val tokenColor = MuseHubColors.tokenColor(freeTokenPercent)
    val longPressModifier = if (onLongPress != null) {
        Modifier.pointerInput(Unit) {
            detectTapGestures(onLongPress = { onLongPress() })
        }
    } else {
        Modifier
    }
    Column(modifier = modifier.then(longPressModifier)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Free Token: ",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (freeTokenPercent < 0) "belum terbaca"
                else "$freeTokenPercent%",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = if (freeTokenPercent < 0) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    tokenColor
                },
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        // Bar sisa token free — hanya bila sudah terbaca.
        if (freeTokenPercent >= 0) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(freeTokenPercent / 100f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(tokenColor)
                )
            }
        }
        // Baris Extra — selalu tampil, baris sendiri.
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = when {
                extraTokenUsedPercent != null && extraTokenTotalLabel.isNotBlank() ->
                    "Extra: terpakai $extraTokenUsedPercent% dari $extraTokenTotalLabel"
                extraTokenUsedPercent != null ->
                    "Extra: terpakai $extraTokenUsedPercent%"
                extraTokenTotalLabel.isNotBlank() ->
                    "Extra: total $extraTokenTotalLabel (pemakaian belum terbaca)"
                else -> "Extra: belum terbaca"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Bar pemakaian token tambahan (tipis, warna aksen ungu) —
        // hanya bila ada data.
        if (extraTokenUsedPercent != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(extraTokenUsedPercent / 100f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0xFF8B5CF6))
                )
            }
        }
    }
}
