@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.pdsl.reader.reader.epub

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FormatAlignJustify
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.TextAlign
import org.readium.r2.navigator.preferences.Theme
import kotlin.math.roundToInt
import org.readium.r2.navigator.preferences.Color as ReadiumColor

/** Combinação de cores oferecida no menu. As três primeiras são os temas do Readium. */
private data class ColorPreset(
    val label: String,
    val theme: Theme,
    val background: Int? = null,
    val text: Int? = null,
) {
    val swatchBackground: Int get() = background ?: theme.backgroundColor
    val swatchText: Int get() = text ?: theme.contentColor

    fun matches(p: EpubPreferences): Boolean =
        (p.theme ?: Theme.LIGHT) == theme && p.backgroundColor?.int == background && p.textColor?.int == text

    fun applyTo(p: EpubPreferences) = p.copy(
        theme = theme,
        backgroundColor = background?.let(::ReadiumColor),
        textColor = text?.let(::ReadiumColor),
    )
}

private val presets = listOf(
    ColorPreset("Claro", Theme.LIGHT),
    ColorPreset("Sépia", Theme.SEPIA),
    ColorPreset("Escuro", Theme.DARK),
    ColorPreset("Papel", Theme.LIGHT, background = 0xFFF1EEE6.toInt(), text = 0xFF2E2A24.toInt()),
    ColorPreset("Menta", Theme.LIGHT, background = 0xFFE3EEE2.toInt(), text = 0xFF1F2E1C.toInt()),
    ColorPreset("Cinza", Theme.DARK, background = 0xFF2C2C2E.toInt(), text = 0xFFE3E3E6.toInt()),
    ColorPreset("Noite", Theme.DARK, background = 0xFF0E1A2B.toInt(), text = 0xFFC6D3E3.toInt()),
    ColorPreset("OLED", Theme.DARK, background = 0xFF000000.toInt(), text = 0xFFB8B8B8.toInt()),
)

private data class FontOption(val label: String, val family: FontFamily?, val preview: ComposeFontFamily)

private val fonts = listOf(
    FontOption("Original", null, ComposeFontFamily.Default),
    FontOption("Serifa", FontFamily.SERIF, ComposeFontFamily.Serif),
    FontOption("Sem serifa", FontFamily.SANS_SERIF, ComposeFontFamily.SansSerif),
    FontOption("Mono", FontFamily.MONOSPACE, ComposeFontFamily.Monospace),
    FontOption("OpenDyslexic", FontFamily.OPEN_DYSLEXIC, ComposeFontFamily.Default),
)

/**
 * Painel "Aparência" do leitor EPUB, aberto de baixo para cima. Cada mudança é aplicada na
 * hora e salva no aparelho por quem chama ([onChange], [onBrightness]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceSheet(
    preferences: EpubPreferences,
    brightness: Float?,
    onChange: (EpubPreferences) -> Unit,
    onBrightness: (Float?) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Ajustes "avançados" (fonte, espaçamento, alinhamento…) só valem com o estilo do livro desligado.
    fun advanced(transform: (EpubPreferences) -> EpubPreferences) =
        onChange(transform(preferences).copy(publisherStyles = false))

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Aparência", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = onReset) {
                    Icon(Icons.Filled.RestartAlt, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Restaurar")
                }
            }

            // ---------------------------------------------------------------- Cores
            SectionLabel("Tema")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                presets.forEach { preset ->
                    ThemeSwatch(preset, selected = preset.matches(preferences)) { onChange(preset.applyTo(preferences)) }
                }
            }

            // ---------------------------------------------------------------- Brilho
            SectionLabel("Brilho")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.BrightnessLow, null)
                Slider(
                    value = brightness ?: 0.5f,
                    onValueChange = { onBrightness(it.coerceIn(0.01f, 1f)) },
                    enabled = brightness != null,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Icon(Icons.Filled.BrightnessHigh, null)
            }
            SwitchRow("Usar o brilho do sistema", brightness == null) { auto -> onBrightness(if (auto) null else 0.5f) }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            // ---------------------------------------------------------------- Texto
            SectionLabel("Tamanho da letra")
            val size = preferences.fontSize ?: 1.0
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(onClick = { onChange(preferences.copy(fontSize = (size - 0.1).coerceAtLeast(0.5).round2())) }) {
                    Icon(Icons.Filled.Remove, "Diminuir")
                }
                Text(
                    "${(size * 100).roundToInt()}%",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                FilledTonalIconButton(onClick = { onChange(preferences.copy(fontSize = (size + 0.1).coerceAtMost(3.0).round2())) }) {
                    Icon(Icons.Filled.Add, "Aumentar")
                }
            }

            SectionLabel("Fonte")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                fonts.forEach { font ->
                    val selected = preferences.fontFamily == font.family
                    FilterChip(
                        selected = selected,
                        onClick = {
                            if (font.family == null) onChange(preferences.copy(fontFamily = null))
                            else advanced { it.copy(fontFamily = font.family) }
                        },
                        label = { Text(font.label, fontFamily = font.preview) },
                        leadingIcon = if (selected) {
                            { Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
                        } else null,
                    )
                }
            }

            SectionLabel("Peso da letra")
            LabeledSlider(
                value = (preferences.fontWeight ?: 1.0).toFloat(), range = 0.5f..2f,
                label = { weightLabel(it) },
            ) { v -> advanced { it.copy(fontWeight = v.toDouble().round2()) } }

            SectionLabel("Alinhamento")
            val align = preferences.textAlign
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val options = listOf<Triple<TextAlign?, String, ImageVector?>>(
                    Triple(null, "Original", null),
                    Triple(TextAlign.START, "Esquerda", Icons.AutoMirrored.Filled.FormatAlignLeft),
                    Triple(TextAlign.JUSTIFY, "Justificado", Icons.Filled.FormatAlignJustify),
                )
                options.forEachIndexed { i, (value, label, icon) ->
                    SegmentedButton(
                        selected = align == value,
                        onClick = { if (value == null) onChange(preferences.copy(textAlign = null)) else advanced { it.copy(textAlign = value) } },
                        shape = SegmentedButtonDefaults.itemShape(i, options.size),
                        icon = { if (icon != null) Icon(icon, null, Modifier.size(18.dp)) },
                    ) { Text(label) }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            // ---------------------------------------------------------------- Espaçamento
            SectionLabel("Entrelinhas")
            LabeledSlider((preferences.lineHeight ?: 1.5).toFloat(), 1f..2.2f, { "%.1f".format(it) }) { v ->
                advanced { it.copy(lineHeight = v.toDouble().round2()) }
            }
            SectionLabel("Margens")
            LabeledSlider((preferences.pageMargins ?: 1.0).toFloat(), 0.5f..2.5f, { "%.1fx".format(it) }) { v ->
                onChange(preferences.copy(pageMargins = v.toDouble().round2()))
            }
            SectionLabel("Espaço entre parágrafos")
            LabeledSlider((preferences.paragraphSpacing ?: 0.0).toFloat(), 0f..2f, { "%.1f".format(it) }) { v ->
                advanced { it.copy(paragraphSpacing = v.toDouble().round2()) }
            }
            SectionLabel("Espaço entre letras")
            LabeledSlider((preferences.letterSpacing ?: 0.0).toFloat(), 0f..0.5f, { "${(it * 100).roundToInt()}%" }) { v ->
                advanced { it.copy(letterSpacing = v.toDouble().round2()) }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            // ---------------------------------------------------------------- Layout
            SectionLabel("Modo de leitura")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = preferences.scroll != true,
                    onClick = { onChange(preferences.copy(scroll = false)) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                ) { Text("Páginas") }
                SegmentedButton(
                    selected = preferences.scroll == true,
                    onClick = { onChange(preferences.copy(scroll = true)) },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("Rolagem") }
            }
            Spacer(Modifier.height(8.dp))
            SwitchRow("Hifenização", preferences.hyphens == true) { on -> advanced { it.copy(hyphens = on) } }
            SwitchRow(
                "Estilo original do livro",
                preferences.publisherStyles != false,
                supporting = "Desligue para que fonte, espaçamento e alinhamento acima valham.",
            ) { on -> onChange(preferences.copy(publisherStyles = on)) }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun ThemeSwatch(preset: ColorPreset, selected: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        Box(
            Modifier
                .size(56.dp)
                .background(Color(preset.swatchBackground), CircleShape)
                .border(
                    width = if (selected) 3.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text("Aa", color = Color(preset.swatchText), fontSize = 18.sp, fontWeight = FontWeight.Medium)
        }
        Text(preset.label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun LabeledSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    label: (Float) -> String,
    onChange: (Float) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(
            label(value),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(64.dp).padding(start = 12.dp),
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, supporting: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun weightLabel(v: Float) = when {
    v < 0.8f -> "Fina"
    v < 1.2f -> "Normal"
    v < 1.6f -> "Média"
    else -> "Negrito"
}

private fun Double.round2() = Math.round(this * 100) / 100.0
