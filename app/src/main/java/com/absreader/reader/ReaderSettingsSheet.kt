package com.absreader.reader

import com.absreader.ui.theme.LocalEInk
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.absreader.data.prefs.ReaderColumns
import com.absreader.data.prefs.ReaderLineWidth
import com.absreader.data.prefs.ReaderSettings
import com.absreader.data.prefs.ReaderTextAlign
import com.absreader.data.prefs.ReaderTheme
import kotlin.math.roundToInt

@Composable
fun ReaderSettingsSheet(settings: ReaderSettings, update: ((ReaderSettings) -> ReaderSettings) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(bottom = 16.dp),
    ) {
        Label("Theme")
        Row(Modifier.padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ReaderTheme.entries.forEach { theme ->
                val selected = settings.theme == theme
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(48.dp)
                            .background(Color(theme.pageColor()), CircleShape)
                            .border(
                                BorderStroke(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else Color.Gray),
                                CircleShape,
                            )
                            .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.RadioButton) {
                                update { it.copy(theme = theme) }
                            }
                            .semantics { contentDescription = "${theme.name} theme" },
                    )
                    Text(theme.name, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }

        Label("Text size")
        Row(
            Modifier.padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            FilledTonalIconButton(onClick = { update { it.copy(fontSize = (it.fontSize - 0.1).coerceAtLeast(0.5)) } }) {
                Icon(Icons.Filled.Remove, "Smaller text")
            }
            Text("${(settings.fontSize * 100).roundToInt()}%", style = MaterialTheme.typography.titleMedium)
            FilledTonalIconButton(onClick = { update { it.copy(fontSize = (it.fontSize + 0.1).coerceAtMost(3.0)) } }) {
                Icon(Icons.Filled.Add, "Larger text")
            }
        }

        Label("Font")
        androidx.compose.foundation.layout.FlowRow(
            Modifier.padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReaderSettings.fontFamilies.forEach { (family, label) ->
                FilterChip(
                    selected = settings.fontFamily == family,
                    onClick = { update { it.copy(fontFamily = family) } },
                    label = { Text(if (family == null) "Original" else label) },
                )
            }
        }

        Label("Layout")
        ChoiceRow(listOf(false, true), settings.scroll, { if (it) "Scroll" else "Pages" }) { scroll -> update { it.copy(scroll = scroll) } }
        if (settings.scroll) {
            Text(
                "Scrolling keeps lines at a standard width. Switch to Pages to choose the width and columns.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
            )
        } else {
            Label("Text width")
            ChoiceRow(ReaderLineWidth.entries, settings.lineWidth, { it.name }) { w -> update { it.copy(lineWidth = w) } }
            Label("Columns")
            ChoiceRow(ReaderColumns.entries, settings.columns, { it.name }) { c -> update { it.copy(columns = c) } }
            val window = LocalConfiguration.current
            if (settings.columns == ReaderColumns.Two && !fitsTwoColumns(window.screenWidthDp, window.screenHeightDp)) {
                Text(
                    "This screen is too narrow for two columns. Turn it sideways or unfold it to see them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
                )
            }
        }
        SliderRow("Margins", settings.pageMargins.toFloat(), 0f..3f, "${"%.1f".format(settings.pageMargins)}×") { v ->
            update { it.copy(pageMargins = (v * 10).roundToInt() / 10.0) }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        ListItem(
            headlineContent = { Text("Use book's formatting") },
            supportingContent = { Text("Turn off to set line spacing, alignment and hyphenation yourself.") },
            trailingContent = {
                Switch(checked = settings.publisherStyles, onCheckedChange = { on -> update { it.copy(publisherStyles = on) } })
            },
        )
        if (!settings.publisherStyles) {
            SliderRow("Line spacing", (settings.lineHeight ?: 1.5).toFloat(), 1f..2.5f, "%.1f".format(settings.lineHeight ?: 1.5)) { v ->
                update { it.copy(lineHeight = (v * 10).roundToInt() / 10.0) }
            }
            Label("Alignment")
            ChoiceRow(ReaderTextAlign.entries, settings.textAlign, { if (it == ReaderTextAlign.Publisher) "Original" else it.name }) { align ->
                update { it.copy(textAlign = align) }
            }
            ToggleRow("Hyphenation", settings.hyphens == true) { on -> update { it.copy(hyphens = on) } }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        val eink = LocalEInk.current
        ListItem(
            headlineContent = { Text("Page turn animation") },
            supportingContent = {
                Text(
                    if (eink) "Off in e-ink mode: pages turn instantly."
                    else "Pages curl like paper as you swipe. Turn off for e-ink screens.",
                )
            },
            trailingContent = {
                Switch(
                    checked = settings.pageTurnAnimation && !eink,
                    onCheckedChange = { on -> update { it.copy(pageTurnAnimation = on) } },
                    enabled = !eink,
                )
            },
            modifier = Modifier.clickable(enabled = !eink) { update { it.copy(pageTurnAnimation = !it.pageTurnAnimation) } },
        )
        ToggleRow("Tap screen edges to turn pages", settings.tapEdgesTurnPages) { on -> update { it.copy(tapEdgesTurnPages = on) } }
        ToggleRow("Volume keys turn pages", settings.volumeKeysTurnPages) { on -> update { it.copy(volumeKeysTurnPages = on) } }
        ToggleRow("Keep screen on", settings.keepScreenOn) { on -> update { it.copy(keepScreenOn = on) } }
        ToggleRow("Hide system bars", settings.immersive) { on -> update { it.copy(immersive = on) } }
    }
}

@Composable
private fun <T> ChoiceRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.padding(horizontal = 24.dp)) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) { Text(label(option)) }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, valueLabel: String, onChange: (Float) -> Unit) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(valueLabel, style = MaterialTheme.typography.bodyMedium)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
        modifier = Modifier.clickable { onChange(!checked) },
    )
}
