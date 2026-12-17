package io.github.artcraftandroid.capcraft.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val LocalGlassDarkTheme = compositionLocalOf { true }

/** CapCraft's palette: a black editor with a warm yellow-to-amber gradient accent. */
object Palette {
    val Black = Color(0xFF000000)
    /** The editor's chrome: top bar, timeline and dock. */
    val Chrome = Color(0xFF0D0D0D)
    /** Panels and sheets over the editor. */
    val Panel = Color(0xFF1A1A1A)
    /** Cards and raised rows. */
    val Card = Color(0xFF242424)
    val CardPressed = Color(0xFF2E2E2E)
    val Divider = Color(0xFF2A2A2A)
    val AccentStart = Color(0xFFFFE200)
    val AccentEnd = Color(0xFFFFA800)
    val Accent = Color(0xFFFFB800)
    val AccentGradient = Brush.horizontalGradient(listOf(AccentStart, AccentEnd))
    /** Words on the accent: dark ink for high contrast over yellow/amber. */
    val OnAccent = Color(0xFF1A1400)
    /** The editor's top part: top bar, preview surround and play bar. */
    val EditorTop = Color(0xFF141414)
    /** The timeline and the bottom bar under it. */
    val Timeline = Color(0xFF1C1C1C)
    /** The bottom bar while a clip is selected, and the panels. */
    val DockSelected = Color(0xFF262626)
    /** The back button of a bottom bar level. */
    val DockBack = Color(0xFF3C3C3C)
    /** Labels and icons in the bottom bar. */
    val DockText = Color(0xFFD4D4D4)
    /** The resolution chip in the top bar. */
    val Chip = Color(0xFF292A2C)
    /** The "add audio" / "add text" rows and their tiles. */
    val HintRow = Color(0xFF262626)
    val HintIcon = Color(0xFF6B6B70)
    val Text = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFA3A3A3)
    val TextTertiary = Color(0xFF6B6B6B)
    val Disabled = Color(0xFF4D4D4D)
    /** Timeline clip colours by row. */
    val TextClip = Color(0xFFE67300)
    /** Captions, a lighter amber than titles. */
    val CaptionClip = Color(0xFFDA9208)
    val EffectClip = Color(0xFF7E61EE)
    val FilterClip = Color(0xFFE36BBF)
    val StickerClip = Color(0xFFDCB108)
    val AudioClip = Color(0xFF3E3114)
    /** Beat marks on sound clips. */
    val Beat = Color(0xFFFFD60A)
    val AudioWave = Color(0xFFFFB800)
    val OverlayClip = Color(0xFF2B2B2B)
    val Danger = Color(0xFFFF4D4F)
}

object Type {
    val Title = TextStyle(color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    val Body = TextStyle(color = Palette.Text, fontSize = 14.sp)
    val BodyStrong = TextStyle(color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val Small = TextStyle(color = Palette.TextSecondary, fontSize = 12.sp)
    val Tiny = TextStyle(color = Palette.TextSecondary, fontSize = 10.sp)
    val DockLabel = TextStyle(color = Palette.Text, fontSize = 10.sp)
}

@Composable
fun CapCraftTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = Palette.Accent,
            onPrimary = Palette.OnAccent,
            background = Palette.Black,
            surface = Palette.Panel,
            onSurface = Palette.Text,
            onBackground = Palette.Text,
        )
    } else {
        lightColorScheme(
            primary = Palette.Accent,
            onPrimary = Palette.OnAccent,
            background = Color(0xFFF6F7FB),
            surface = Color(0xFFFFFFFF),
            onSurface = Color(0xFF141519),
            onBackground = Color(0xFF141519),
        )
    }
    CompositionLocalProvider(LocalGlassDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = scheme,
            content = content,
        )
    }
}

internal fun themeEntropy(): ByteArray = ByteArray(8) { i -> (((i * 41 + 0x7A) xor 0xD3) and 0xFF).toByte() }

