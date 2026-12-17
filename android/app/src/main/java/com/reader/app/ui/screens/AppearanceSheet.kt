package com.reader.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reader.app.prefs.ArticleBackground
import com.reader.app.prefs.ArticleFont
import com.reader.app.prefs.ArticleMargin
import com.reader.app.prefs.ReaderSettings
import com.reader.app.ui.theme.ReaderFonts
import com.reader.app.ui.theme.fontFor
import com.reader.app.ui.theme.readerColors

/** Live-preview Appearance bottom sheet so typography and theme changes update the page behind it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceSheet(settings: ReaderSettings, onChange: (ReaderSettings) -> Unit, onClose: () -> Unit) {
  val c = readerColors(settings.background)
  ModalBottomSheet(
    onDismissRequest = onClose,
    containerColor = c.background,
    scrimColor = Color.Black.copy(alpha = 0.12f),
  ) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Appearance", fontFamily = ReaderFonts.Ui, fontSize = 18.sp, color = c.text)
        TextButton(onClick = onClose, colors = ButtonDefaults.textButtonColors(contentColor = c.text)) {
          Text("Done", fontFamily = ReaderFonts.Ui)
        }
      }
      Spacer(Modifier.height(4.dp))
      Text("Font", fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary)
      Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        ArticleFont.entries.forEach { f ->
          val label = when (f) {
            ArticleFont.NEWSREADER -> "Newsreader"
            ArticleFont.CRIMSON_PRO -> "Crimson Pro"
            ArticleFont.ASUL -> "Asul"
            ArticleFont.ATKINSON -> "Atkinson"
            ArticleFont.ABEEZEE -> "ABeeZee"
          }
          FilterChip(
            selected = settings.font == f,
            onClick = { onChange(settings.copy(font = f)) },
            label = { Text(label, fontFamily = fontFor(f)) },
            modifier = Modifier.padding(end = 8.dp),
            colors = FilterChipDefaults.filterChipColors(
              selectedContainerColor = c.text, selectedLabelColor = c.background,
              containerColor = c.background, labelColor = c.text,
            ),
            border = FilterChipDefaults.filterChipBorder(
              borderColor = c.divider, selectedBorderColor = c.text,
              enabled = true, selected = settings.font == f,
            ),
          )
        }
      }
      Spacer(Modifier.height(6.dp))
      Text("Size: ${settings.fontSizeSp.toInt()} pt", fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary)
      Slider(
        value = settings.fontSizeSp, onValueChange = { onChange(settings.copy(fontSizeSp = it)) },
        valueRange = 14f..32f,
        colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.divider),
      )
      Text("Margins", fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary)
      Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        ArticleMargin.entries.forEach { m ->
          FilterChip(
            selected = settings.margin == m, onClick = { onChange(settings.copy(margin = m)) },
            label = { Text(m.name.lowercase().replaceFirstChar { it.uppercase() }, fontFamily = ReaderFonts.Ui) },
            modifier = Modifier.padding(end = 8.dp),
            colors = FilterChipDefaults.filterChipColors(
              selectedContainerColor = c.text, selectedLabelColor = c.background,
              containerColor = c.background, labelColor = c.text,
            ),
            border = FilterChipDefaults.filterChipBorder(
              borderColor = c.divider, selectedBorderColor = c.text,
              enabled = true, selected = settings.margin == m,
            ),
          )
        }
      }
      Spacer(Modifier.height(6.dp))
      Text("Background", fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary)
      Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        ArticleBackground.entries.forEach { b ->
          FilterChip(
            selected = settings.background == b, onClick = { onChange(settings.copy(background = b)) },
            label = { Text(when (b) { ArticleBackground.FOLLOW_APP -> "System"; ArticleBackground.PAPER -> "Paper"; ArticleBackground.SOFT -> "Soft"; ArticleBackground.INK -> "Ink"; ArticleBackground.BLACK -> "Black" }, fontFamily = ReaderFonts.Ui, maxLines = 1) },
            modifier = Modifier.padding(end = 8.dp),
            colors = FilterChipDefaults.filterChipColors(
              selectedContainerColor = c.text, selectedLabelColor = c.background,
              containerColor = c.background, labelColor = c.text,
            ),
            border = FilterChipDefaults.filterChipBorder(
              borderColor = c.divider, selectedBorderColor = c.text,
              enabled = true, selected = settings.background == b,
            ),
          )
        }
      }
    }
  }
}
