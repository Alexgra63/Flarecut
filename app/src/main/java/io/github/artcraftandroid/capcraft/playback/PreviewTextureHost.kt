package io.github.artcraftandroid.capcraft.playback

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

/**
 * [TextureView] host (`isOpaque = true`) wired strictly to [PreviewEngine] surface callbacks,
 * plus subtle badges for compatibility mode and background clip conforming.
 */
@Composable
fun PreviewTextureHost(
    engine: PreviewEngine,
    modifier: Modifier = Modifier,
) {
    val state by engine.state.collectAsState()

    DisposableEffect(engine) {
        onDispose {
            engine.detachSurface(null)
        }
    }

    Box(modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                TextureView(context).apply {
                    isOpaque = true
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            engine.attachSurface(st, width, height)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                            engine.updateSurfaceSize(width, height)
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            engine.detachSurface(st)
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            update = { view ->
                val st = view.surfaceTexture
                if (st != null && view.isAvailable && view.width > 0 && view.height > 0) {
                    engine.updateSurfaceSize(view.width, view.height)
                }
            },
        )

        val noticeText = state.notice ?: if (state.compatibilityMode) "Compatibility mode" else null
        if (!noticeText.isNullOrBlank()) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x99121318))
                    .testTag("preview_compat_notice")
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    noticeText,
                    color = Color(0xFFEAECEF),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        if (state.conformStatus.active) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xA6121318))
                    .testTag("preview_conform_badge")
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(
                    progress = { state.conformStatus.progress.coerceIn(0.05f, 1f) },
                    color = Color(0xFFFEBD0C),
                    trackColor = Color(0x33FFFFFF),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "${state.conformStatus.label} ${(state.conformStatus.progress * 100f).roundToInt()}%",
                    color = Color.White,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}
