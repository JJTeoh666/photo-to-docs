package com.jjteo.phototodocs.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jjteo.phototodocs.R

/** Ocean gradient in light mode, cool slate in dark mode; only the capsule blocks content. */
private data class DockPalette(
    val container: Color, val border: Color, val selectedInk: Color, val idle: Color,
    val selected: Color = Color.White,
)
private val LightDock = DockPalette(Color.Transparent, Color.White.copy(alpha = .18f), Color(0xFF184CB8), Color.White)
private val DarkDock = DockPalette(Color(0xFF141C27), Color(0xFF344357), Color(0xFF202D3D), Color(0xFFC0CCDC))

@Composable
internal fun NavigationDock(
    darkTheme: Boolean, allNotes: Boolean, onHome: () -> Unit, onNotes: () -> Unit,
    onSearch: () -> Unit, onSettings: () -> Unit, onNew: () -> Unit,
    modifier: Modifier = Modifier, newEnabled: Boolean = true,
) {
    val palette = if (darkTheme) DarkDock else LightDock
    val accent = LocalWorkspaceAccent.current
    val fill = Brush.horizontalGradient(if (darkTheme) listOf(palette.container, palette.container) else listOf(accent.start, accent.end))
    Box(modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
        .padding(horizontal = 20.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().testTag("navigation-dock"),
            shape = CircleShape, color = Color.Transparent,
            border = BorderStroke(1.dp, palette.border), shadowElevation = 4.dp,
        ) {
            Row(Modifier.background(fill).height(68.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                DockItem("Home", R.drawable.ic_nav_home, "home-tab", !allNotes, onHome, palette, Modifier.weight(1f))
                DockItem("Notes", R.drawable.ic_nav_notes, "notes-tab", allNotes, onNotes, palette, Modifier.weight(1f))
                DockItem("Search notes", R.drawable.ic_search, "search-shortcut", null, onSearch, palette, Modifier.weight(1f))
                DockItem("Settings", R.drawable.ic_settings, "settings-shortcut", null, onSettings, palette, Modifier.weight(1f))
                DockItem("New note", R.drawable.ic_nav_add, "new-note-shortcut", null, onNew, palette, Modifier.weight(1f), newEnabled)
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun DockItem(
    label: String, @DrawableRes icon: Int, tag: String, selected: Boolean?, onClick: () -> Unit,
    palette: DockPalette, modifier: Modifier, enabled: Boolean = true,
) {
    Box(modifier.height(52.dp), contentAlignment = Alignment.Center) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
        ) {
            val base = Modifier.size(48.dp).testTag(tag).clip(CircleShape)
                .background(if (selected == true) palette.selected else Color.Transparent)
                .semantics { contentDescription = label }
            if (selected != null) {
                Box(base.selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick), contentAlignment = Alignment.Center) {
                    AppIcon(icon, tint = if (selected) palette.selectedInk else palette.idle)
                }
            } else {
                IconButton(onClick = onClick, enabled = enabled, modifier = base,
                    colors = IconButtonDefaults.iconButtonColors(contentColor = palette.idle, disabledContentColor = palette.idle.copy(alpha = .38f))) {
                    AppIcon(icon)
                }
            }
        }
    }
}
