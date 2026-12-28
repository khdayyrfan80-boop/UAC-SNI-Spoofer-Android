package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Full screen page shared by Pilot and Configs. */
@Composable
internal fun StudioPage(title: String, accent: Color, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF111C2E), Color(0xFF060A12))))
                .padding(18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = accent, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                Text("\u2715", color = Color.White, fontSize = 22.sp, modifier = Modifier.clickable(onClick = onClose).padding(10.dp))
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun StudioCard(accent: Color, highlight: Boolean = false, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(accent.copy(alpha = if (highlight) 0.18f else 0.06f))
            .border(1.dp, accent.copy(alpha = if (highlight) 0.9f else 0.25f), shape)
            .clickable(enabled = onClick != null) { onClick?.invoke() }.padding(14.dp),
        content = content,
    )
}

@Composable
internal fun StudioButton(label: String, accent: Color, modifier: Modifier = Modifier.fillMaxWidth(), enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.height(52.dp).clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = if (enabled) 1f else 0.35f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color(0xFF07101C), fontSize = 16.sp, fontWeight = FontWeight.Bold) }
}

/** Large pill that opens a page from the home screen. */
@Composable
internal fun StudioChip(label: String, accent: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Text(
        label, color = accent, fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(shape).background(accent.copy(alpha = 0.14f)).border(1.dp, accent.copy(alpha = 0.7f), shape)
            .clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 7.dp),
    )
}
