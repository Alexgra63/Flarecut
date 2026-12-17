package io.github.artcraftandroid.capcraft.ui.common

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** What a pick may hold. */
enum class MediaKinds { VIDEO, IMAGE, BOTH }

/** An open request for media: what it may hold, one or many, and where the choice goes. */
class MediaRequest(
    val kinds: MediaKinds,
    val multiple: Boolean,
    val onCancel: () -> Unit,
    val onPicked: (List<Uri>) -> Unit,
    val onCollage: ((List<Uri>) -> Unit)? = null,
)

/** Global photo/video picker coordinator backed by the zero-permission Android Photo Picker. */
object MediaPick {
    var request by mutableStateOf<MediaRequest?>(null)
    var project: String? = null

    fun open(
        kinds: MediaKinds,
        multiple: Boolean,
        onCancel: () -> Unit = {},
        onCollage: ((List<Uri>) -> Unit)? = null,
        onPicked: (List<Uri>) -> Unit,
    ) {
        request = MediaRequest(kinds, multiple, onCancel, onPicked, onCollage)
    }
}

/** Hosts the system Photo Picker over the app; zero storage permissions required. */
@Composable
fun MediaPickerHost() {
    val req = MediaPick.request ?: return
    fun finish(uris: List<Uri>) {
        MediaPick.request = null
        if (uris.isEmpty()) req.onCancel() else req.onPicked(uris)
    }
    val many = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { finish(it) }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { finish(listOfNotNull(it)) }
    LaunchedEffect(req) {
        val type = when (req.kinds) {
            MediaKinds.VIDEO -> ActivityResultContracts.PickVisualMedia.VideoOnly
            MediaKinds.IMAGE -> ActivityResultContracts.PickVisualMedia.ImageOnly
            MediaKinds.BOTH -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }
        if (req.multiple) {
            many.launch(PickVisualMediaRequest(type))
        } else {
            one.launch(PickVisualMediaRequest(type))
        }
    }
}
