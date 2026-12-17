package io.github.artcraftandroid.capcraft.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.artcraftandroid.capcraft.ui.LocalGlassDarkTheme
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import kotlinx.coroutines.delay

/** A list of actions sliding up from the bottom, with a Cancel row. */
@Composable
fun ActionSheet(
    title: String? = null,
    body: String? = null,
    actions: List<Pair<String, () -> Unit>>,
    destructive: Set<String> = emptySet(),
    onDismiss: () -> Unit,
) {
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    val darkTheme = LocalGlassDarkTheme.current
    val ink = GlassDefaults.inkColor(darkTheme)
    val secondaryInk = GlassDefaults.secondaryInkColor(darkTheme)
    BackHandler(onBack = onDismiss)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(
            visibleState = shown,
            enter = slideInVertically(tween(220)) { it },
            exit = slideOutVertically(tween(180)) { it },
        ) {
            GlassSurface(
                shape = GlassDefaults.DockShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                darkTheme = darkTheme,
                tintOnly = true,
            ) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                    if (title != null || body != null) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)) {
                            title?.let { Text(it, style = Type.BodyStrong.copy(color = ink), maxLines = 1) }
                            body?.let {
                                Spacer(Modifier.height(6.dp))
                                Text(it, style = Type.Small.copy(color = secondaryInk))
                            }
                        }
                        Divider()
                    }
                    for ((label, action) in actions) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .clickable { onDismiss(); action() }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, style = Type.Body.copy(color = if (label in destructive) Palette.Danger else ink))
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(8.dp).background(if (darkTheme) Color.Black.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.06f)))
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp).clickable(onClick = onDismiss).padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("Cancel", style = Type.Body.copy(color = ink)) }
                }
            }
        }
    }
}

@Composable
fun Divider(modifier: Modifier = Modifier) {
    val darkTheme = LocalGlassDarkTheme.current
    Box(
        modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(if (darkTheme) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.10f)),
    )
}

/** A centred dialog with a message, optional content, and Cancel / [confirm] buttons. */
@Composable
fun ConfirmDialog(
    text: String,
    confirm: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    content: (@Composable () -> Unit)? = null,
    onConfirm: () -> Unit,
) {
    val darkTheme = LocalGlassDarkTheme.current
    val ink = GlassDefaults.inkColor(darkTheme)
    val secondaryInk = GlassDefaults.secondaryInkColor(darkTheme)
    Dialog(onDismissRequest = onDismiss) {
        GlassSurface(
            shape = GlassDefaults.PopupShape,
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            darkTheme = darkTheme,
            tintOnly = true,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 18.dp)) {
                    Text(text, style = Type.BodyStrong.copy(color = ink, textAlign = TextAlign.Center), modifier = Modifier.fillMaxWidth())
                    content?.let {
                        Spacer(Modifier.height(16.dp))
                        it()
                    }
                }
                Divider()
                Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Box(Modifier.weight(1f).fillMaxSize().clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                        Text("Cancel", style = Type.Body.copy(color = secondaryInk))
                    }
                    Box(Modifier.weight(1f).fillMaxSize().clickable(onClick = onConfirm), contentAlignment = Alignment.Center) {
                        Text(confirm, style = Type.BodyStrong.copy(color = if (destructive) Palette.Danger else Palette.Accent))
                    }
                }
            }
        }
    }
}

/** A short message near the bottom of the screen that goes away by itself. */
@Composable
fun Toast(message: String?, bottom: androidx.compose.ui.unit.Dp = 120.dp, onGone: () -> Unit) {
    if (message == null) return
    LaunchedEffect(message) {
        delay(2200)
        onGone()
    }
    Box(Modifier.fillMaxSize().padding(bottom = bottom), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(visible = true, enter = fadeIn(), exit = fadeOut()) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                tintOnly = true,
                shadowElevation = 8.dp,
            ) {
                Text(
                    message,
                    style = Type.Body.copy(color = GlassDefaults.inkColor(LocalGlassDarkTheme.current)),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
}
