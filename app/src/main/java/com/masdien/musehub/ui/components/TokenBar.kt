package com.masdien.musehub.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.masdien.musehub.ui.theme.MuseHubColors

/**
 * Bar token sesuai keputusan user (5 Des 2026):
 * - Free Token: SISA dalam % + bar warna (hijau >50%, kuning 20–50%,
 *   merah <20%).
 * - Extra Token: JUMLAH PEMAKAIAN dari total token tambahan
 *   ("Extra: terpakai 1% dari 29B").
 */
@Composable
fun TokenBar(
    freeTokenPercent: Int,
    extraTokenUsedPercent: Int,
    extraTokenTotalLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokenColor = MuseHubColors.tokenColor(freeTokenPercent)
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Free Token: ",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "$freeTokenPercent%",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = tokenColor,
            )
            Spacer(modifier = Modifier.width(16.dp))
            Text(
                text = "Extra: terpakai $extraTokenUsedPercent% dari $extraTokenTotalLabel",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        // Bar sisa token free.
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
        // Bar pemakaian token tambahan (tipis, warna aksen ungu).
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
