package box.dicts.app.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import box.dicts.app.ui.theme.DictTheme
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu as MiuixGlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.overlay.OverlayDialog as MiuixOverlayDialog
import top.yukonga.miuix.kmp.window.WindowDialog as MiuixWindowDialog

/** Preserve each Miuix host, layout and motion; override only the requested popup surface. */
@Composable
fun DictOverlayDialog(show: Boolean, modifier: Modifier = Modifier, title: String? = null,
    summary: String? = null, onDismissRequest: (() -> Unit)? = null, content: @Composable () -> Unit) {
    MiuixOverlayDialog(show = show, modifier = modifier, title = title, summary = summary,
        backgroundColor = DictTheme.palette.popup, onDismissRequest = onDismissRequest, content = content)
}

@Composable
fun DictWindowDialog(show: Boolean, modifier: Modifier = Modifier, title: String? = null,
    summary: String? = null, onDismissRequest: (() -> Unit)? = null, content: @Composable () -> Unit) {
    MiuixWindowDialog(show = show, modifier = modifier, title = title, summary = summary,
        backgroundColor = DictTheme.palette.popup, onDismissRequest = onDismissRequest, content = content)
}

/** No blended press mask: the settled pressed fill must be exactly the requested RGB. */
@Composable
fun DictDialogCancelButton(text: String = "取消", onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val idle = ButtonDefaults.textButtonColors()
    val pressedColor = if (DictTheme.palette.isDark) Color(0xFF5E5E5E) else Color(0xFFD3D3D3)
    TextButton(text = text, onClick = onClick, modifier = modifier, enabled = enabled,
        colors = idle.copy(color = if (enabled && pressed) pressedColor else idle.color),
        interactionSource = interaction, indication = null)
}

/** Both shader and fallback paths are opaque, so page content cannot alter the popup RGB. */
@Composable
fun BoxScope.DictGlassIconDropdownMenu(show: Boolean, onDismissRequest: () -> Unit,
    anchor: GlassPopupAnchor, anchorContent: @Composable () -> Unit, entries: List<DropdownEntry>,
    backdrop: Backdrop?, modifier: Modifier = Modifier, secondaryBackdrop: Backdrop? = backdrop,
    sizing: GlassPopupSizing = GlassPopupSizing(), horizontalAlignment: Alignment.Horizontal = Alignment.End,
    collapseOnSelection: Boolean = entries.size <= 1) {
    val color = DictTheme.palette.popup
    val fill = remember(color) { GlassMaterial(blurRadius = 0.dp,
        first = GlassColorLayer(color, GlassColorBlendMode.SrcOver)) }
    MiuixGlassIconDropdownMenu(show = show, onDismissRequest = onDismissRequest,
        anchor = anchor, anchorContent = anchorContent, entries = entries, backdrop = backdrop,
        modifier = modifier, secondaryBackdrop = secondaryBackdrop, sizing = sizing,
        horizontalAlignment = horizontalAlignment,
        visuals = GlassPopupDefaults.visuals(containerColor = color, material = fill),
        collapseOnSelection = collapseOnSelection)
}
