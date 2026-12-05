package com.masdien.musehub.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Avatar bulat akun.
 *
 * Foto karakter dari halaman Muse (cache per akun, [bitmap]) bila ada;
 * fallback inisial huruf bila tidak ada.
 */
@Composable
fun AccountAvatar(
    initial: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp,
    bitmap: ImageBitmap? = null,
) {
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .border(2.dp, accentColor, CircleShape),
        )
        return
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(accentColor.copy(alpha = 0.18f))
            .border(2.dp, accentColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial.uppercase().take(1),
            color = accentColor,
            fontSize = (size.value * 0.42).sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
