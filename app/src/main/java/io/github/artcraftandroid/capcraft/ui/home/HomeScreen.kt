package io.github.artcraftandroid.capcraft.ui.home

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import io.github.artcraftandroid.capcraft.R
import io.github.artcraftandroid.capcraft.core.AppSettings
import io.github.artcraftandroid.capcraft.core.BenchmarkResult
import io.github.artcraftandroid.capcraft.core.DeveloperBenchmark
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.ProjectSummary
import io.github.artcraftandroid.capcraft.core.createProject
import io.github.artcraftandroid.capcraft.core.deleteProject
import io.github.artcraftandroid.capcraft.core.listTrash
import io.github.artcraftandroid.capcraft.core.restoreProject
import io.github.artcraftandroid.capcraft.core.trashProject
import io.github.artcraftandroid.capcraft.core.duplicateProject
import io.github.artcraftandroid.capcraft.core.listProjects
import io.github.artcraftandroid.capcraft.core.renameProject
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.clock
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LocalGlassDarkTheme
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.MaterialIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.common.Toast
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import io.github.artcraftandroid.capcraft.ui.glass.GlassTopBar
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The home screens' colours: light, as the reference's are, or dark while the phone is in dark mode.
 * The editor is dark either way.
 */
private class HomeColors(
    val dark: Boolean,
    val Background: Color,
    val Ink: Color,
    /** A glyph on an [Ink] square. */
    val OnInk: Color,
    val Muted: Color,
    val Hairline: Color,
    val Tile: Color,
    /** The create cards over the picture. */
    val Card: Color,
    /** Sheets and dialogs over the tabs. */
    val Sheet: Color,
    /** Text fields and Cancel buttons. */
    val Field: Color,
    /** The handle at the top of a sheet. */
    val Grabber: Color,
    /** Tick rings, the clear button and small rules. */
    val Ring: Color,
    /** The card at the end of the recent strip. */
    val More: Color,
    /** The tools pages' wash, top to bottom, and their round buttons. */
    val Wash: List<Color>,
    val Round: Color,
)

private val LightHome = HomeColors(
    dark = false,
    Background = Color.White,
    Ink = Color(0xFF161823),
    OnInk = Color.White,
    Muted = Color(0xFF8A8B91),
    Hairline = Color(0xFFECECEE),
    Tile = Color(0xFFF1F1F3),
    Card = Color(0xC7FFFFFF),
    Sheet = Color.White,
    Field = Color(0xFFF1F2F4),
    Grabber = Color(0xFFDADADD),
    Ring = Color(0xFFC4C4C8),
    More = Color(0xFFD6C5AE),
    Wash = listOf(Color(0xFFFFE47A), Color(0xFFF5EFE0)),
    Round = Color(0xFFEFF2F5),
)

/** The same pages in the editor's blacks and greys. */
private val DarkHome = HomeColors(
    dark = true,
    Background = Palette.Black,
    Ink = Palette.Text,
    OnInk = Palette.Black,
    Muted = Color(0xFF9A9BA1),
    Hairline = Palette.Divider,
    Tile = Palette.Card,
    Card = Color(0xC71A1A1A),
    Sheet = Palette.Panel,
    Field = Palette.CardPressed,
    Grabber = Palette.DockBack,
    Ring = Color(0xFF5C5C60),
    More = Palette.CardPressed,
    Wash = listOf(Color(0xFF3A2A08), Color(0xFF000000)),
    Round = Color(0xFF1F1F1F),
)

private val Home: HomeColors
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) DarkHome else LightHome

@Composable
@ReadOnlyComposable
private fun ink(size: Float, weight: FontWeight = FontWeight.Normal, color: Color = Home.Ink) =
    TextStyle(color = color, fontSize = size.sp, fontWeight = weight)

/** New project title: `Flarecut_yyyymmdd_[n]` with per-day sequence 1, 2, 3... */
private fun newProjectName(existing: List<ProjectSummary>): String {
    val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    val pattern = Regex("^Flarecut_${day}_(?:\\[)?(\\d+)(?:])?$")
    val used = existing.mapNotNull { pattern.find(it.name.trim())?.groupValues?.get(1)?.toIntOrNull() }
    val next = (used.maxOrNull() ?: 0) + 1
    return "Flarecut_${day}_$next"
}

private fun nextDuplicateName(sourceName: String, existing: List<ProjectSummary>): String {
    val clean = sourceName.trim()
    if (clean.isEmpty() || Regex("^Flarecut_\\d{8}_(?:\\[)?\\d+(?:])?$").matches(clean)) {
        return newProjectName(existing)
    }
    val existingNames = existing.map { it.name.trim() }.toSet()
    val firstCopy = "$clean (Copy)"
    if (firstCopy !in existingNames) return firstCopy
    var idx = 2
    while (true) {
        val candidate = "$clean (Copy $idx)"
        if (candidate !in existingNames) return candidate
        idx++
    }
}

/** A home shortcut: the tool that opens on the media picked for it. */
private class Shortcut(val id: String, val label: String, val icon: ImageVector, val videoOnly: Boolean = true)

/**
 * The home tools, in the order the reference lists the ones that work on the phone alone. Shoot and
 * record hands over to the phone's camera; Audio tools opens a list of its own.
 */
private val SHORTCUTS = listOf(
    Shortcut("autocut", "AutoCut", LucideIcons.Clapperboard, videoOnly = false),
    Shortcut("retouch", "Retouch", LucideIcons.Smile, videoOnly = false),
    Shortcut("phototools", "Photo tools", LucideIcons.Image, videoOnly = false),
    Shortcut("camera", "Shoot &\nRecord", LucideIcons.Camera),
    Shortcut("enhance", "Auto Enhance", LucideIcons.WandSparkles, videoOnly = false),
    Shortcut("cover", "Cover Maker", LucideIcons.ImagePlay),
    Shortcut("captions", "Auto Captions", LucideIcons.Captions),
    Shortcut("removebg", "Remove Bg", LucideIcons.UserRoundX, videoOnly = false),
    Shortcut("speed", "Adjust Speed", LucideIcons.Gauge),
    Shortcut("audiotools", "Audio Tools", LucideIcons.AudioLines),
)

/** Photo tools' list: each a tool, with what it does in a line. */
private val PHOTO_TOOLS = listOf(
    Triple("collage", "Collage", "Lay two to nine photos or videos out together."),
    Triple("lighting", "Smart lighting", "Brighten a dark photo in one tap."),
    Triple("framecapture", "Frame capture", "Keep a still from a video as a photo."),
)

/** Audio tools' list: each a tool the picked video opens on, with what it does in a line. */
private val AUDIO_TOOLS = listOf(
    Triple("record", "Record", "Speak over a video as it plays."),
    Triple("noise", "Reduce noise", "Quiet the hiss and hum behind a voice."),
    Triple("enhancevoice", "Enhance voice", "Make a voice clearer and closer."),
    Triple("extract", "Extract audio", "Take a video's sound out as a clip of its own."),
)

@Composable
fun HomeScreen(
    shared: List<Uri>,
    consumeShared: () -> Unit,
    open: (path: String, incoming: List<Uri>, then: String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var projects by remember { mutableStateOf<List<ProjectSummary>?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var menuFor by remember { mutableStateOf<ProjectSummary?>(null) }
    var renaming by remember { mutableStateOf<ProjectSummary?>(null) }
    var deleting by remember { mutableStateOf<ProjectSummary?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var licences by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    /** 0 Edit, 1 Projects, 2 Me. */
    var tab by remember { mutableIntStateOf(0) }
    var focusSearchTick by remember { mutableIntStateOf(0) }
    /** Projects ticked in Select; null when not selecting. */
    var managing by remember { mutableStateOf<Set<String>?>(null) }
    var deletingMany by remember { mutableStateOf(false) }
    /** The trash: projects deleted in the last thirty days. */
    var trash by remember { mutableStateOf<List<ProjectSummary>?>(null) }
    var showingTrash by remember { mutableStateOf(false) }
    var trashMenu by remember { mutableStateOf<ProjectSummary?>(null) }
    var purging by remember { mutableStateOf<ProjectSummary?>(null) }

    // the Projects tab, however it is reached, takes the mark of the project just edited off
    LaunchedEffect(tab) { if (tab == 1) JustEdited.path = null }

    // a project opened here is the one the Projects tab shows on coming back
    fun edit(path: String, incoming: List<Uri>, then: String?) {
        JustEdited.path = path
        open(path, incoming, then)
    }

    LaunchedEffect(refresh) {
        projects = withContext(Threads.commands) { runCatching { listProjects() }.getOrDefault(emptyList()) }
        trash = withContext(Threads.commands) { runCatching { listTrash() }.getOrDefault(emptyList()) }
    }

    val context = LocalContext.current
    LaunchedEffect(Unit) { AppSettings.load(context) }

    var projectsQuery by remember { mutableStateOf("") }
    val editScroll = rememberScrollState()
    val projectsGridState = rememberLazyGridState()
    val trashGridState = rememberLazyGridState()
    val meScroll = rememberScrollState()

    val density = LocalDensity.current
    val rampPx = with(density) { 120.dp.toPx() }.coerceAtLeast(1f)
    val editTintAlpha by remember(editScroll, rampPx) {
        derivedStateOf { (editScroll.value / rampPx).coerceIn(0f, 1f) }
    }
    val projectsTintAlpha by remember(projectsGridState, showingTrash, trashGridState, rampPx) {
        derivedStateOf {
            val st = if (showingTrash) trashGridState else projectsGridState
            val px = if (st.firstVisibleItemIndex > 0) rampPx else st.firstVisibleItemScrollOffset.toFloat()
            0.72f + 0.28f * (px / rampPx).coerceIn(0f, 1f)
        }
    }
    val meTintAlpha by remember(meScroll, rampPx) {
        derivedStateOf { 0.72f + 0.28f * (meScroll.value / rampPx).coerceIn(0f, 1f) }
    }
    val topBarTintAlpha = when (tab) {
        0 -> editTintAlpha
        1 -> projectsTintAlpha
        else -> meTintAlpha
    }

    // Light bars over the light pages, light icons over the picture at the top of Edit and over the
    // dark pages; dark again for the editor.
    val activity = context as? ComponentActivity
    val view = LocalView.current
    val overPicture = tab == 0 && !licences && !about && editTintAlpha < 0.45f
    val dark = Home.dark
    DisposableEffect(activity, dark) {
        activity?.enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        onDispose {
            activity?.enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            )
        }
    }
    SideEffect {
        val window = activity?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !dark && !overPicture
        controller.isAppearanceLightNavigationBars = !dark
    }

    /** The tool the next picked media is for (a shortcut), or null for a plain new project. */
    var tool by remember { mutableStateOf<String?>(null) }

    fun startProject(uris: List<Uri>, then: String?) {
        if (uris.isEmpty()) return
        scope.launch {
            runCatching {
                withContext(Threads.commands) {
                    val existing = projects ?: runCatching { listProjects() }.getOrDefault(emptyList())
                    createProject(newProjectName(existing), 1080u, 1920u, 30u)
                }
            }.onSuccess { edit(it.path, uris, then) }
                .onFailure { message = it.userMessage }
        }
    }

    // Files shared to the app become a project of their own.
    LaunchedEffect(shared) {
        if (shared.isNotEmpty()) {
            val uris = shared
            consumeShared()
            // shared files open plainly, whatever shortcut was last begun
            startProject(uris, null)
        }
    }

    /** The media picker for a new project; the shortcut belongs to this pick only, a cancelled pick forgets it. */
    fun pick(kinds: io.github.artcraftandroid.capcraft.ui.common.MediaKinds) =
        io.github.artcraftandroid.capcraft.ui.common.MediaPick.open(kinds, multiple = true, onCancel = { tool = null }) { uris ->
            val then = tool
            tool = null
            startProject(uris, then)
        }
    fun newVideo() = pick(io.github.artcraftandroid.capcraft.ui.common.MediaKinds.BOTH)
    fun shortcut(id: String, videoOnly: Boolean) {
        tool = id
        pick(if (videoOnly) io.github.artcraftandroid.capcraft.ui.common.MediaKinds.VIDEO else io.github.artcraftandroid.capcraft.ui.common.MediaKinds.BOTH)
    }

    var audioTools by remember { mutableStateOf(false) }
    var photoTools by remember { mutableStateOf(false) }
    // Shoot and record: the phone's camera records into our cache, and what it records starts a project
    val homeContext = LocalContext.current
    var capture by remember { mutableStateOf<Uri?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo()) { recorded ->
        val uri = capture
        capture = null
        if (recorded && uri != null) startProject(listOf(uri), null)
    }
    fun shoot() {
        val folder = java.io.File(homeContext.cacheDir, "captures").apply { mkdirs() }
        val file = java.io.File(folder, "capture-${System.currentTimeMillis()}.mp4")
        val uri = androidx.core.content.FileProvider.getUriForFile(homeContext, homeContext.packageName + ".files", file)
        capture = uri
        runCatching { camera.launch(uri) }.onFailure {
            capture = null
            message = "There is no camera app to record with"
        }
    }

    androidx.activity.compose.BackHandler(enabled = tab != 0 || managing != null || showingTrash || (tab == 1 && projectsQuery.isNotEmpty())) {
        when {
            managing != null -> managing = null
            showingTrash -> showingTrash = false
            tab == 1 && projectsQuery.isNotEmpty() -> projectsQuery = ""
            else -> tab = 0
        }
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val topBarTotalDp = statusTop + GlassDefaults.TopBarContentHeight

    CompositionLocalProvider(
        LocalGlassDarkTheme provides dark,
    ) {
        Box(Modifier.fillMaxSize().background(Home.Background)) {
            // Layer 1: Scrollable tab content.
            Box(modifier = Modifier.fillMaxSize()) {
                when (tab) {
                    0 -> EditTab(
                        scrollState = editScroll,
                        topBarHeight = topBarTotalDp,
                        projects = projects.orEmpty(),
                        onNewVideo = ::newVideo,
                        onCaptions = {
                            // Edit photo: a photo of the phone's, opened as the editor's picture
                            tool = "photo"
                            io.github.artcraftandroid.capcraft.ui.common.MediaPick.open(
                                io.github.artcraftandroid.capcraft.ui.common.MediaKinds.IMAGE,
                                multiple = false,
                                onCancel = { tool = null },
                                // the picker's second tab, as the reference's photo editor has it
                                onCollage = { uris ->
                                    tool = null
                                    startProject(uris, "collage")
                                },
                            ) { uris ->
                                tool = null
                                startProject(uris, "photo")
                            }
                        },
                        onShortcut = {
                            when (it.id) {
                                "camera" -> shoot()
                                "audiotools" -> audioTools = true
                                "phototools" -> photoTools = true
                                else -> shortcut(it.id, it.videoOnly)
                            }
                        },
                        onOpen = { edit(it.path, emptyList(), null) },
                        onAllProjects = { tab = 1 },
                    )
                    1 -> ProjectsTab(
                        topBarHeight = topBarTotalDp,
                        gridState = projectsGridState,
                        trashGridState = trashGridState,
                        projects = projects,
                        query = projectsQuery,
                        onQueryChange = { projectsQuery = it },
                        focusSearchTick = focusSearchTick,
                        managing = managing,
                        onManaging = { managing = it },
                        onOpen = { edit(it.path, emptyList(), null) },
                        onMenu = { menuFor = it },
                        onCreate = ::newVideo,
                        trash = trash,
                        showingTrash = showingTrash,
                        onShowTrash = { showingTrash = it; managing = null },
                        onTrashMenu = { trashMenu = it },
                    )
                    else -> MeTab(
                        topBarHeight = topBarTotalDp,
                        scrollState = meScroll,
                        onLicences = { licences = true },
                        onAbout = { about = true },
                        onCleared = { message = it },
                    )
                }
            }

            // Layer 2: Squircle top bar.
            HomeTopBar(
                tab = tab,
                darkTheme = dark,
                tintAlphaMultiplier = topBarTintAlpha,
                onLogoClick = { tab = 0; managing = null },
                onSearchClick = { tab = 1; showingTrash = false; managing = null; focusSearchTick++ },
                onSettingsClick = { tab = 2; managing = null },
                modifier = Modifier.align(Alignment.TopCenter),
            )

            // Layer 3: Floating GlassSurface pill navigation bar (20 dp side margins) or Select capsule.
            val picked = managing
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                if (picked != null && tab == 1) {
                    SelectBar(
                        all = picked.size == projects.orEmpty().size,
                        count = picked.size,
                        darkTheme = dark,
                        onAll = { managing = if (picked.size == projects.orEmpty().size) emptySet() else projects.orEmpty().map { it.path }.toSet() },
                        onDelete = { deletingMany = true },
                    )
                } else {
                    BottomBar(
                        tab = tab,
                        darkTheme = dark,
                        latest = projects?.firstOrNull { it.path == JustEdited.path },
                        onTab = { tab = it },
                    )
                }
            }

        if (audioTools) {
            ToolsSheet("Audio tools", AUDIO_TOOLS, onClose = { audioTools = false }) { id ->
                audioTools = false
                shortcut(id, videoOnly = true)
            }
        }
        if (photoTools) {
            ToolsSheet("Photo tools", PHOTO_TOOLS, onClose = { photoTools = false }) { id ->
                photoTools = false
                val kinds = when (id) {
                    "collage" -> io.github.artcraftandroid.capcraft.ui.common.MediaKinds.BOTH
                    "lighting" -> io.github.artcraftandroid.capcraft.ui.common.MediaKinds.IMAGE
                    else -> io.github.artcraftandroid.capcraft.ui.common.MediaKinds.VIDEO
                }
                io.github.artcraftandroid.capcraft.ui.common.MediaPick.open(kinds, multiple = id == "collage", onCancel = {}) { uris ->
                    startProject(uris.take(9), id)
                }
            }
        }

        if (deletingMany) {
            val picked = managing.orEmpty()
            HomeConfirm(
                text = "Move ${picked.size} project${if (picked.size == 1) "" else "s"} to the Trash? They're kept there for 30 days.",
                confirm = "Move",
                onDismiss = { deletingMany = false },
            ) {
                deletingMany = false
                managing = null
                scope.launch {
                    withContext(Threads.commands) { picked.forEach { runCatching { trashProject(it) } } }
                    message = "Moved to the Trash"
                    refresh++
                }
            }
        }
        menuFor?.let { p ->
            ProjectSheet(
                p,
                onDismiss = { menuFor = null },
                onRename = { menuFor = null; renaming = p },
                onDuplicate = {
                    menuFor = null
                    scope.launch {
                        runCatching {
                            withContext(Threads.commands) {
                                val existing = projects ?: runCatching { listProjects() }.getOrDefault(emptyList())
                                duplicateProject(p.path, nextDuplicateName(p.name, existing))
                            }
                        }.onFailure { message = it.userMessage }
                        refresh++
                    }
                },
                onDelete = { menuFor = null; deleting = p },
            )
        }
        renaming?.let { p ->
            RenameSheet(p.name, onDismiss = { renaming = null }) { name ->
                renaming = null
                scope.launch {
                    runCatching { withContext(Threads.commands) { renameProject(p.path, name) } }
                        .onFailure { message = it.userMessage }
                    refresh++
                }
            }
        }
        deleting?.let { p ->
            HomeConfirm(
                text = "Move this project to the Trash? It's kept there for 30 days.",
                confirm = "Move",
                onDismiss = { deleting = null },
            ) {
                deleting = null
                scope.launch {
                    runCatching { withContext(Threads.commands) { trashProject(p.path) } }
                        .onSuccess { message = "Moved to the Trash" }
                        .onFailure { message = it.userMessage }
                    refresh++
                }
            }
        }
        trashMenu?.let { p ->
            TrashSheet(
                p,
                onDismiss = { trashMenu = null },
                onRestore = {
                    trashMenu = null
                    scope.launch {
                        runCatching { withContext(Threads.commands) { restoreProject(p.path) } }
                            .onSuccess { message = "Restored" }
                            .onFailure { message = it.userMessage }
                        refresh++
                    }
                },
                onDelete = { trashMenu = null; purging = p },
            )
        }
        purging?.let { p ->
            HomeConfirm(
                text = "Delete this project for good? This can't be undone.",
                confirm = "Delete",
                onDismiss = { purging = null },
            ) {
                purging = null
                scope.launch {
                    runCatching { withContext(Threads.commands) { deleteProject(p.path) } }
                        .onFailure { message = it.userMessage }
                    refresh++
                }
            }
        }
            if (about) AboutScreen(onBack = { about = false })
            if (licences) LicencesScreen(onBack = { licences = false })
            Toast(message) { message = null }
        }
    }
}

@Composable
private fun HomeTopBar(
    tab: Int,
    darkTheme: Boolean,
    tintAlphaMultiplier: Float,
    onLogoClick: () -> Unit,
    onSearchClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // At scroll 0 on Edit, the banner is dark/vibrant behind clear glass, so keep white ink
    // and smoothly cross-fade to the theme's standard ink as the frosted tint builds up.
    val targetInk = if (tab == 0 && !darkTheme) {
        lerp(Color.White, GlassDefaults.inkColor(false), tintAlphaMultiplier)
    } else {
        GlassDefaults.inkColor(darkTheme)
    }
    val inkColor by animateColorAsState(targetInk, animationSpec = tween(160), label = "topBarInk")
    val barInkShadow = if (tab == 0 && !darkTheme && tintAlphaMultiplier < 0.5f) {
        Shadow(Color(0x66000000), Offset(0f, 1f), 4f)
    } else null

    GlassTopBar(
        modifier = modifier,
        darkTheme = darkTheme,
        tintAlphaMultiplier = tintAlphaMultiplier,
        navigationContent = {
            Row(
                modifier = Modifier
                    .height(48.dp)
                    .clip(SquircleShape(12.dp))
                    .clickable(onClick = onLogoClick)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.capcraft_logo),
                    contentDescription = "Flarecut",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(28.dp).clip(SquircleShape(8.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Flarecut",
                    style = ink(17f, FontWeight.Bold, inkColor).copy(shadow = barInkShadow),
                )
            }
        },
        actionsContent = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .testTag("home_search_button")
                    .clickable(onClick = onSearchClick),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(LucideIcons.Search, inkColor, size = 22.dp, description = "Search projects")
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .testTag("home_settings_button")
                    .clickable(onClick = onSettingsClick),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(LucideIcons.Settings, inkColor, size = 22.dp, description = "Settings")
            }
        },
    )
}

// ── Edit ──

@Composable
private fun EditTab(
    scrollState: androidx.compose.foundation.ScrollState,
    topBarHeight: androidx.compose.ui.unit.Dp,
    projects: List<ProjectSummary>,
    onNewVideo: () -> Unit,
    onCaptions: () -> Unit,
    onShortcut: (Shortcut) -> Unit,
    onOpen: (ProjectSummary) -> Unit,
    onAllProjects: () -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(scrollState)) {
        Box(Modifier.fillMaxWidth().background(Home.Background)) {
            HeroArt(Modifier.fillMaxWidth())
            val heroShadow = Shadow(Color(0x55000000), Offset(0f, 1.5f), 6f)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = topBarHeight + 12.dp),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth(0.66f)
                        .padding(start = 20.dp, end = 8.dp)
                        .clickable(onClick = onNewVideo),
                    horizontalAlignment = Alignment.Start,
                ) {
                    Text(
                        "Roll into\ncreativity.",
                        style = ink(29f, FontWeight.ExtraBold, Color.White).copy(
                            shadow = heroShadow,
                            lineHeight = 32.sp,
                            letterSpacing = (-0.4).sp,
                        ),
                    )
                    Spacer(Modifier.height(4.dp))
                    Canvas(Modifier.width(122.dp).height(16.dp)) {
                        val w = size.width
                        val h = size.height
                        val p = Path().apply {
                            moveTo(w * 0.04f, h * 0.44f)
                            quadraticTo(w * 0.56f, h * 0.14f, w * 0.90f, h * 0.28f)
                            quadraticTo(w * 0.45f, h * 0.54f, w * 0.34f, h * 0.66f)
                            quadraticTo(w * 0.60f, h * 0.66f, w * 0.78f, h * 0.88f)
                        }
                        drawPath(
                            p,
                            color = Color(0xFFFFE200),
                            style = Stroke(width = 4.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                Spacer(Modifier.height(40.dp))
                Row(
                    Modifier.fillMaxWidth().height(102.dp).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NewProjectCard(
                        modifier = Modifier.weight(1.75f).fillMaxHeight().testTag("new_project_button"),
                        onClick = onNewVideo,
                    )
                    EditPhotoCard(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onClick = onCaptions,
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        if (projects.isNotEmpty()) {
            Box(Modifier.fillMaxWidth()) {
                LazyRow(
                    contentPadding = PaddingValues(start = 16.dp, end = 72.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(projects.take(12), key = { it.path }) { p -> StripTile(p) { onOpen(p) } }
                }
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 16.dp)
                        .size(46.dp, 70.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Home.More)
                        .clickable(onClick = onAllProjects),
                    contentAlignment = Alignment.Center,
                ) { Glyph(LucideIcons.ChevronRight, Color.White, size = 22.dp, description = "All projects") }
            }
            Spacer(Modifier.height(18.dp))
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SHORTCUTS.chunked(2).forEach { row ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    row.forEach { s ->
                        Row(
                            Modifier
                                .weight(1f)
                                .height(58.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Home.Tile)
                                .clickable { onShortcut(s) }
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(s.icon, Home.Ink, size = 23.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                s.label,
                                style = ink(13.5f, FontWeight.Medium).copy(lineHeight = 16.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(4.dp))
                            Glyph(LucideIcons.ChevronRight, Home.Ink, size = 16.dp)
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.navigationBarsPadding().height(84.dp))
    }
}

/**
 * Audio tools: a frosted page over Home, its tools listed at the foot with a line each, and a round
 * button to close it, as the reference shows its own.
 */
@Composable
private fun ToolsSheet(title: String, tools: List<Triple<String, String, String>>, onClose: () -> Unit, onTool: (String) -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(Home.Wash))
            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {},
    ) {
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp)) {
            Text(title, style = ink(22f, FontWeight.Bold))
            Spacer(Modifier.height(18.dp))
            tools.forEach { (id, name, line) ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onTool(id) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(52.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Home.Round), contentAlignment = Alignment.Center) {
                        Glyph(
                            when (id) {
                                "record" -> LucideIcons.Mic
                                "noise" -> LucideIcons.AudioWaveform
                                "enhancevoice" -> LucideIcons.MicVocal
                                "collage" -> LucideIcons.LayoutTemplate
                                "lighting" -> LucideIcons.Lightbulb
                                "framecapture" -> LucideIcons.ImagePlay
                                else -> LucideIcons.AudioLines
                            },
                            Home.Ink,
                            size = 22.dp,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(name, style = ink(16f, FontWeight.Medium))
                        Text(line, style = ink(13f, color = Home.Muted))
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.size(52.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Home.Round).clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) { Glyph(LucideIcons.X, Home.Ink, size = 20.dp, description = "Close") }
        }
    }
}

/**
 * The banner at the top of Edit, masked smoothly from the bottom into the page background.
 */
@Composable
private fun HeroArt(modifier: Modifier) {
    val page = Home.Background
    Box(modifier.background(page)) {
        Image(
            painter = painterResource(R.drawable.home_hero_banner),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.CenterEnd,
            modifier = Modifier
                .fillMaxWidth()
                .height(268.dp)
                .align(Alignment.TopCenter)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        brush = Brush.verticalGradient(
                            0.0f to Color.Black,
                            0.64f to Color.Black,
                            1.0f to Color.Transparent,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                },
        )
    }
}

@Composable
private fun NewProjectCard(modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Brush.linearGradient(listOf(Color(0xFFFFB700), Color(0xFFFF7A00))))
            .clickable(onClick = onClick),
    ) {
        // SemiBold '+' text watermark flush with the top-right edges in #FFB800 (100%)
        val density = androidx.compose.ui.platform.LocalDensity.current
        var plusTx by remember { androidx.compose.runtime.mutableFloatStateOf(with(density) { 5.dp.toPx() }) }
        var plusTy by remember { androidx.compose.runtime.mutableFloatStateOf(with(density) { -25.dp.toPx() }) }
        Text(
            "+",
            style = ink(80f, FontWeight.SemiBold, Color(0xFFFFB800)).copy(
                lineHeight = 80.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
            maxLines = 1,
            onTextLayout = { layout ->
                val baseline = layout.getLineBaseline(0)
                val rect = android.graphics.Rect()
                val paint = android.graphics.Paint().apply {
                    textSize = with(density) { 80.sp.toPx() }
                    typeface = if (android.os.Build.VERSION.SDK_INT >= 28) {
                        android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
                    } else {
                        android.graphics.Typeface.DEFAULT_BOLD
                    }
                }
                paint.getTextBounds("+", 0, 1, rect)
                plusTx = (layout.size.width - rect.right).toFloat()
                plusTy = -(baseline + rect.top)
            },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .graphicsLayer {
                    translationX = plusTx
                    translationY = plusTy
                },
        )
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(start = 14.dp, top = 12.dp)
                .size(38.dp)
                .clip(CircleShape)
                .background(Color(0xD92B2108)),
            contentAlignment = Alignment.Center,
        ) {
            Glyph(LucideIcons.Plus, Color(0xFFFFC107), size = 20.dp)
        }
        Text(
            "New Project",
            style = ink(20f, FontWeight.SemiBold, Color(0xFF101010)),
            maxLines = 1,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
        )
    }
}

@Composable
private fun EditPhotoCard(modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF060608), Color(0xFF1C1C1F), Color(0xFF424246))))
            .clickable(onClick = onClick),
    ) {
        // Subtle corner photo watermark
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 6.dp, bottom = 2.dp),
        ) {
            Glyph(LucideIcons.Image, Color(0x28FFFFFF), size = 34.dp)
        }
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Glyph(LucideIcons.Image, Color.White, size = 25.dp)
            Spacer(Modifier.height(10.dp))
            Text("Edit Photo", style = ink(14.5f, FontWeight.SemiBold, Color.White), maxLines = 1)
        }
    }
}

/** A recent project in the strip: its cover, its name over the bottom. */
@Composable
private fun StripTile(p: ProjectSummary, onClick: () -> Unit) {
    val cover = rememberCover(p)
    Box(Modifier.size(70.dp).clip(RoundedCornerShape(6.dp)).background(Home.Tile).clickable(onClick = onClick)) {
        cover?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        Box(Modifier.fillMaxWidth().height(28.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
        Row(Modifier.align(Alignment.BottomStart).padding(horizontal = 5.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(if (isPhoto(p)) LucideIcons.Image else LucideIcons.Scissors, Color.White, size = 10.dp)
            Spacer(Modifier.width(3.dp))
            Text(p.name.ifBlank { "Untitled" }, style = ink(10.5f, FontWeight.Medium, Color.White), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun rememberCover(p: ProjectSummary): android.graphics.Bitmap? {
    val cover by produceState<android.graphics.Bitmap?>(null, p.cover, p.modifiedMs) {
        value = p.cover?.let { path ->
            withContext(Threads.thumbnails) {
                runCatching { BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = 2 }) }.getOrNull()
            }
        }
    }
    return cover
}

// ── Projects ──

@Composable
private fun ProjectsTab(
    topBarHeight: androidx.compose.ui.unit.Dp,
    gridState: LazyGridState,
    trashGridState: LazyGridState,
    projects: List<ProjectSummary>?,
    query: String,
    onQueryChange: (String) -> Unit,
    focusSearchTick: Int,
    managing: Set<String>?,
    onManaging: (Set<String>?) -> Unit,
    onOpen: (ProjectSummary) -> Unit,
    onMenu: (ProjectSummary) -> Unit,
    onCreate: () -> Unit,
    trash: List<ProjectSummary>?,
    showingTrash: Boolean,
    onShowTrash: (Boolean) -> Unit,
    onTrashMenu: (ProjectSummary) -> Unit,
) {
    // All, Video and Photo, as the reference's chips sort its projects.
    var kind by remember { mutableIntStateOf(0) }
    val searchFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(focusSearchTick) {
        if (focusSearchTick > 0) runCatching { searchFocus.requestFocus() }
    }

    val shown = projects?.let { list ->
        val sorted = when (kind) {
            1 -> list.filter { !isPhoto(it) }
            2 -> list.filter { isPhoto(it) }
            else -> list
        }
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) sorted.filter { it.name.contains(trimmed, ignoreCase = true) } else sorted
    }

    Box(Modifier.fillMaxSize()) {
        val listContentBottomPadding = 98.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        if (showingTrash) {
            val bin = trash
            when {
                bin == null -> Box(Modifier.fillMaxSize().padding(top = topBarHeight + 32.dp), contentAlignment = Alignment.TopCenter) {
                    CircularProgressIndicator(color = Palette.Accent, modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    state = trashGridState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = topBarHeight + 14.dp,
                        bottom = listContentBottomPadding,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .height(40.dp)
                                        .clip(SquircleShape(10.dp))
                                        .clickable { onShowTrash(false) }
                                        .padding(end = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Glyph(LucideIcons.ChevronLeft, Home.Ink, size = 20.dp, description = "Back to projects")
                                    Spacer(Modifier.width(4.dp))
                                    Text("Trash", style = ink(16f, FontWeight.SemiBold))
                                }
                                Spacer(Modifier.weight(1f))
                                Text(
                                    "${bin.size} Item${if (bin.size == 1) "" else "s"}",
                                    style = ink(13.5f, FontWeight.Medium, Home.Muted),
                                )
                            }
                            Text(
                                "Projects here are deleted for good after 30 days.",
                                style = ink(13f, color = Home.Muted),
                                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                            )
                        }
                    }
                    if (bin.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(Modifier.fillMaxWidth().padding(top = 96.dp), contentAlignment = Alignment.Center) {
                                Text("The Trash is empty", style = ink(14f, color = Home.Muted))
                            }
                        }
                    } else {
                        items(bin, key = { it.path }) { p ->
                            ProjectGridCard(p, ticked = null, onOpen = { onTrashMenu(p) }, onMenu = { onTrashMenu(p) })
                        }
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = topBarHeight + 14.dp,
                    bottom = listContentBottomPadding + 74.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth()) {
                        // Inline search bar + accent search button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(SquircleShape(12.dp))
                                    .background(Home.Field)
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) {
                                        Text("Search projects", style = ink(15f, color = Home.Muted))
                                    }
                                    BasicTextField(
                                        value = query,
                                        onValueChange = onQueryChange,
                                        singleLine = true,
                                        textStyle = ink(15f, color = Home.Ink),
                                        cursorBrush = SolidColor(Palette.Accent),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(searchFocus)
                                            .testTag("projects_search_input"),
                                    )
                                }
                                if (query.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .clip(CircleShape)
                                            .clickable { onQueryChange("") },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Glyph(LucideIcons.X, Home.Muted, size = 16.dp, description = "Clear search")
                                    }
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(SquircleShape(12.dp))
                                    .background(Palette.AccentGradient)
                                    .testTag("projects_search_button")
                                    .clickable {
                                        if (query.isBlank()) {
                                            runCatching { searchFocus.requestFocus() }
                                        } else {
                                            focusManager.clearFocus()
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Glyph(LucideIcons.Search, Palette.OnAccent, size = 20.dp, description = "Search projects")
                            }
                        }

                        // Filter chips: All / Video / Photo
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("All", "Video", "Photo").forEachIndexed { i, name ->
                                val selected = i == kind
                                val chipShape = SquircleShape(10.dp)
                                Box(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(chipShape)
                                        .border(if (selected) 1.5.dp else 1.dp, if (selected) Home.Ink else Home.Hairline, chipShape)
                                        .clickable { kind = i }
                                        .padding(horizontal = 18.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = name,
                                        style = ink(14f, if (selected) FontWeight.Medium else FontWeight.Normal),
                                    )
                                }
                            }
                        }

                        // Project count + subtle Select / Trash actions
                        val count = shown?.size ?: 0
                        val trashCount = trash?.size ?: 0
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$count Project${if (count == 1) "" else "s"}",
                                style = ink(15f, FontWeight.SemiBold),
                                modifier = Modifier.weight(1f),
                            )
                            if (!projects.isNullOrEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .height(32.dp)
                                        .clip(SquircleShape(8.dp))
                                        .clickable { onManaging(if (managing == null) emptySet() else null) }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (managing == null) "Select" else "Done",
                                        style = ink(13.5f, FontWeight.Medium, if (managing != null) Home.Ink else Home.Muted),
                                    )
                                }
                            }
                            if (managing == null) {
                                Row(
                                    modifier = Modifier
                                        .height(32.dp)
                                        .clip(SquircleShape(8.dp))
                                        .clickable { onShowTrash(true) }
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Glyph(LucideIcons.Trash2, Home.Muted, size = 14.dp, description = "Trash")
                                    if (trashCount > 0) {
                                        Spacer(Modifier.width(4.dp))
                                        Text("$trashCount", style = ink(13f, FontWeight.Medium, Home.Muted))
                                    }
                                }
                            }
                        }
                    }
                }
                when {
                    shown == null -> item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Palette.Accent, modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                        }
                    }
                    shown.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().padding(top = 72.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (query.isNotBlank()) "No projects found" else "No projects yet",
                                style = ink(14f, color = Home.Muted),
                            )
                        }
                    }
                    else -> items(shown, key = { it.path }) { p ->
                        ProjectGridCard(
                            p = p,
                            ticked = managing?.contains(p.path),
                            onOpen = {
                                val m = managing
                                if (m != null) onManaging(if (p.path in m) m - p.path else m + p.path) else onOpen(p)
                            },
                            onMenu = { onMenu(p) },
                        )
                    }
                }
            }
        }
        if (managing == null && !showingTrash) {
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 18.dp, bottom = 96.dp)
                    .height(48.dp)
                    .clip(SquircleShape.Capsule)
                    .background(Palette.AccentGradient)
                    .testTag("create_project_fab")
                    .clickable(onClick = onCreate)
                    .padding(start = 14.dp, end = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(20.dp).clip(RoundedCornerShape(5.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                    Glyph(LucideIcons.Plus, Palette.OnAccent, size = 16.dp)
                }
                Spacer(Modifier.width(8.dp))
                Text("Create", style = ink(17f, FontWeight.SemiBold, Palette.OnAccent))
            }
        }
    }
}

/** Whether [p] was made as a photo (Edit photo, Smart lighting, a collage of photos). */
private fun isPhoto(p: ProjectSummary) = java.io.File(p.path, io.github.artcraftandroid.capcraft.ui.editor.PHOTO_MARK).exists()

private val CARD_PLACEHOLDER_GRADIENTS = listOf(
    listOf(Color(0xFFF59E0B), Color(0xFFD97706)),
    listOf(Color(0xFF2CE6C5), Color(0xFF0EA59A)),
    listOf(Color(0xFF818CF8), Color(0xFF5B63EB)),
    listOf(Color(0xFFF453EC), Color(0xFFD936C6)),
)

@Composable
private fun ProjectGridCard(
    p: ProjectSummary,
    ticked: Boolean?,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val cover = rememberCover(p)
    val photo = isPhoto(p)
    val cardShape = SquircleShape(16.dp)
    val placeholderColors = remember(p.path) {
        val idx = (p.path.hashCode() and 0x7FFFFFFF) % CARD_PLACEHOLDER_GRADIENTS.size
        CARD_PLACEHOLDER_GRADIENTS[idx]
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.94f)
            .clip(cardShape)
            .background(Brush.verticalGradient(placeholderColors))
            .then(
                if (ticked == true) {
                    Modifier.border(2.dp, Palette.Accent, cardShape)
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onOpen),
    ) {
        if (cover != null) {
            Image(
                bitmap = cover.asImageBitmap(),
                contentDescription = p.name.ifBlank { "Untitled" },
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Glyph(
                image = if (photo) LucideIcons.Image else LucideIcons.Film,
                tint = Color(0x4DFFFFFF),
                size = 34.dp,
                modifier = Modifier.align(Alignment.Center).padding(bottom = 20.dp),
            )
        }

        // Bottom dark scrim so white project title & metadata stay legible over any cover.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.45f to Color(0x1C000000),
                        1f to Color(0xDD000000),
                    ),
                ),
        )

        if (ticked != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (ticked) Palette.AccentGradient else SolidColor(Color(0x66000000)))
                    .then(if (ticked) Modifier else Modifier.border(1.5.dp, Color.White, CircleShape)),
                contentAlignment = Alignment.Center,
            ) {
                if (ticked) Glyph(LucideIcons.Check, Palette.OnAccent, size = 15.dp)
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Column(modifier = Modifier.weight(1f).padding(bottom = 9.dp)) {
                Text(
                    text = p.name.ifBlank { "Untitled" },
                    style = ink(13.5f, FontWeight.Medium, Color.White),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(
                        image = if (photo) LucideIcons.Image else LucideIcons.Scissors,
                        tint = Color(0xFFD2D5DC),
                        size = 11.dp,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = size(p.sizeBytes),
                        style = ink(11.5f, color = Color(0xFFD2D5DC)),
                        maxLines = 1,
                    )
                    if (!photo) {
                        Box(
                            Modifier
                                .padding(horizontal = 5.dp)
                                .size(1.dp, 9.dp)
                                .background(Color(0x99D2D5DC)),
                        )
                        Text(
                            text = clock(p.durationUs),
                            style = ink(11.5f, color = Color(0xFFD2D5DC)),
                            maxLines = 1,
                        )
                    }
                }
            }
            if (ticked == null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMenu),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.EllipsisVertical, Color.White, size = 18.dp, description = "More")
                }
            } else {
                Spacer(Modifier.width(10.dp))
            }
        }
    }
}

/** When a project was last changed, in the phone's own order of day, month and year. */
private fun stamp(ms: Long): String {
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMddyyyyHHmm").replace(", ", " ")
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
}

private fun size(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.0fGB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.0fMB".format(bytes / (1L shl 20).toDouble())
    else -> "%.0fKB".format(bytes / 1024.0)
}

/** In Select, in place of the tab bar: all or none, and delete the ticked. */
@Composable
private fun SelectBar(all: Boolean, count: Int, darkTheme: Boolean, onAll: () -> Unit, onDelete: () -> Unit) {
    GlassSurface(
        shape = GlassDefaults.PillShape,
        darkTheme = darkTheme,
        modifier = Modifier.fillMaxWidth().height(54.dp),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.height(48.dp).clip(GlassDefaults.PillShape).clickable(onClick = onAll).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (all) "Deselect all" else "Select all",
                    style = ink(15f, FontWeight.Medium, GlassDefaults.inkColor(darkTheme)),
                )
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.height(48.dp).clip(GlassDefaults.PillShape).clickable(enabled = count > 0, onClick = onDelete).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Delete ($count)",
                    style = ink(15f, FontWeight.SemiBold, if (count == 0) GlassDefaults.secondaryInkColor(darkTheme) else Palette.Danger),
                )
            }
        }
    }
}

/** The project last opened in the editor this run, until the Projects tab is opened. */
private object JustEdited {
    var path by mutableStateOf<String?>(null)
}

/**
 * Floating frosted-glass capsule bottom bar (`Edit`, `Projects`, `Me`) with a spring-animated
 * sliding highlight pill behind the active tab and cross-fading icon/label colors.
 */
@Composable
private fun BottomBar(tab: Int, darkTheme: Boolean, latest: ProjectSummary?, onTab: (Int) -> Unit) {
    val cover = latest?.let { rememberCover(it) }
    val selectedInk = GlassDefaults.inkColor(darkTheme)
    val unselectedInk = GlassDefaults.secondaryInkColor(darkTheme)
    val pillFill = if (darkTheme) Color(0xFF222226) else Color(0xFFE8ECF4)
    val pillBorder = if (darkTheme) Color(0xFF34343A) else Color(0xFFD5DBE6)

    GlassSurface(
        shape = GlassDefaults.PillShape,
        darkTheme = darkTheme,
        shadowElevation = 14.dp,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(4.dp)) {
            val slotWidth = maxWidth / 3f
            val indicatorOffset by animateDpAsState(
                targetValue = slotWidth * tab,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
                label = "bottomBarPillOffset",
            )

            Box(
                Modifier
                    .offset { IntOffset(indicatorOffset.roundToPx(), 0) }
                    .width(slotWidth)
                    .fillMaxHeight()
                    .clip(GlassDefaults.PillShape)
                    .background(pillFill)
                    .border(1.dp, pillBorder, GlassDefaults.PillShape),
            )

            Row(Modifier.fillMaxSize()) {
                listOf(
                    Triple("Edit", LucideIcons.Scissors, 0),
                    Triple("Projects", LucideIcons.Folder, 1),
                    Triple("Me", LucideIcons.UserRound, 2),
                ).forEach { (label, icon, i) ->
                    val on = tab == i
                    val contentColor by animateColorAsState(
                        targetValue = if (on) selectedInk else unselectedInk,
                        animationSpec = tween(220),
                        label = "bottomTabColor_$i",
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(GlassDefaults.PillShape)
                            .testTag("home_tab_${label.lowercase(Locale.US)}")
                            .clickable { onTab(i) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        when {
                            i == 1 && on -> Glyph(MaterialIcons.FolderFill, contentColor, size = 23.dp)
                            i == 0 && on -> Glyph(MaterialIcons.ContentCut, contentColor, size = 22.dp)
                            i == 1 && cover != null -> Image(
                                cover.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(22.dp).clip(SquircleShape(6.dp)),
                            )
                            else -> Glyph(icon, contentColor, size = 22.dp)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            label,
                            style = ink(11f, if (on) FontWeight.SemiBold else FontWeight.Medium, contentColor),
                        )
                    }
                }
            }
        }
    }
}

// ── Me ──

/** The app's settings: one tall row a setting, its value or a chevron at the right. */
@Composable
private fun MeTab(
    topBarHeight: androidx.compose.ui.unit.Dp,
    scrollState: androidx.compose.foundation.ScrollState,
    onLicences: () -> Unit,
    onAbout: () -> Unit,
    onCleared: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember { appVersion(context) }
    var cache by remember { mutableStateOf<Long?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var editingAiCap by remember { mutableStateOf(false) }
    var benchmarkRunning by remember { mutableStateOf(false) }
    var benchmarkActiveMode by remember { mutableStateOf(io.github.artcraftandroid.capcraft.core.BenchmarkMode.FULL_30S) }
    var benchmarkProgress by remember { mutableStateOf(0f) }
    var benchmarkStage by remember { mutableStateOf("") }
    var benchmarkCancelFlag = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var benchmarkReport by remember { mutableStateOf<BenchmarkResult?>(null) }
    var benchmarkError by remember { mutableStateOf<String?>(null) }
    var pipelineOverride by remember { mutableStateOf(io.github.artcraftandroid.capcraft.playback.DeviceProfileStore.getPipelineOverride(context)) }
    var deviceProfile by remember { mutableStateOf(io.github.artcraftandroid.capcraft.playback.DeviceProfileStore.load(context)) }
    var selfTestRunning by remember { mutableStateOf(false) }
    var showProfileDialog by remember { mutableStateOf(false) }
    var diagnosticsText by remember { mutableStateOf<String?>(null) }
    var diagnosticsLoading by remember { mutableStateOf(false) }
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current

    fun launchBenchmark(mode: io.github.artcraftandroid.capcraft.core.BenchmarkMode) {
        if (benchmarkRunning) return
        benchmarkActiveMode = mode
        benchmarkCancelFlag.set(false)
        benchmarkRunning = true
        benchmarkProgress = 0.02f
        benchmarkStage = "Initializing 1080p benchmark..."
        benchmarkReport = null
        benchmarkError = null
        scope.launch {
            val res = withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching {
                    DeveloperBenchmark.runMode(
                        context = context,
                        mode = mode,
                        shouldCancel = { benchmarkCancelFlag.get() },
                        onProgress = { p, st ->
                            benchmarkProgress = p
                            benchmarkStage = st
                        },
                    )
                }
            }
            benchmarkRunning = false
            res.onSuccess { benchmarkReport = it }
                .onFailure { t ->
                    if (!benchmarkCancelFlag.get()) {
                        benchmarkError = t.message ?: "Benchmark failed"
                    }
                }
        }
    }

    LaunchedEffect(Unit) {
        AppSettings.load(context)
        cache = withContext(Threads.commands) { cacheSize(context) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(scrollState)) {
        Spacer(Modifier.height(topBarHeight + 8.dp))
        Row(Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", style = ink(22f, FontWeight.Bold))
        }
        SettingToggleRow(
            label = "Debug performance HUD",
            checked = AppSettings.debugHud,
            onToggle = { AppSettings.setDebugHud(context, !AppSettings.debugHud) },
            testTag = "setting_debug_hud",
        )
        SettingToggleRow(
            label = "Smooth GPU preview",
            checked = AppSettings.gpuPreview,
            onToggle = { AppSettings.setGpuPreview(context, !AppSettings.gpuPreview) },
            testTag = "setting_gpu_preview",
        )
        SettingRow(
            "AI daily limit",
            "${AppSettings.dailyAiUsed} / ${AppSettings.dailyAiCap} today",
            onClick = { editingAiCap = true },
        )
        SettingRow("Clear cache", cache?.let(::size) ?: "") { clearing = true }
        SettingRow("Licences", null, onClick = onLicences)
        SettingRow("About Flarecut", null, onClick = onAbout)
        SettingRow("Version", version, onClick = null)

        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth().height(42.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Developer", style = ink(16f, FontWeight.Bold, Home.Muted))
        }
        SettingRow(
            "Active pipeline",
            "${deviceProfile?.chosenPipeline?.shortLabel ?: PerfMonitor.backend} · ${io.github.artcraftandroid.capcraft.BuildConfig.BUILD_TYPE}",
            onClick = { showProfileDialog = true },
        )
        SettingRow(
            label = "Playback pipeline",
            value = pipelineOverride.shortLabel,
            testTag = "setting_playback_pipeline",
        ) {
            val all = io.github.artcraftandroid.capcraft.playback.PipelineMode.entries
            val next = all[(all.indexOf(pipelineOverride) + 1) % all.size]
            pipelineOverride = next
            io.github.artcraftandroid.capcraft.playback.DeviceProfileStore.setPipelineOverride(context, next)
            io.github.artcraftandroid.capcraft.playback.PreviewMemoryCoordinator.onSettingsChanged()
            onCleared("Playback pipeline: ${next.label}")
        }
        SettingRow(
            label = if (selfTestRunning) "Running device self-test..." else "Re-run device self-test",
            value = deviceProfile?.let { if (it.passed) it.chosenPipeline.shortLabel else "Fallback" } ?: "Not run",
            testTag = "rerun_selftest_button",
        ) {
            if (!selfTestRunning) {
                selfTestRunning = true
                scope.launch {
                    val prof = withContext(kotlinx.coroutines.Dispatchers.Default) {
                        io.github.artcraftandroid.capcraft.playback.DeviceSelfTest.run(context, force = true)
                    }
                    selfTestRunning = false
                    deviceProfile = prof
                    showProfileDialog = true
                }
            }
        }
        SettingRow(
            label = if (diagnosticsLoading) "Collecting diagnostics..." else "Export diagnostics",
            value = null,
            testTag = "export_diagnostics_button",
        ) {
            if (!diagnosticsLoading) {
                diagnosticsLoading = true
                scope.launch {
                    val rep = withContext(kotlinx.coroutines.Dispatchers.Default) {
                        io.github.artcraftandroid.capcraft.playback.PlaybackDiagnostics.buildReport(context)
                    }
                    diagnosticsLoading = false
                    diagnosticsText = rep
                }
            }
        }
        SettingToggleRow(
            label = "Timeline debug overlay",
            checked = AppSettings.timelineDebugOverlay,
            onToggle = { AppSettings.setTimelineDebugOverlay(context, !AppSettings.timelineDebugOverlay) },
            testTag = "setting_timeline_debug",
        )
        SettingRow(
            label = "Decoder preference",
            value = AppSettings.decoderPreference.label,
            testTag = "setting_decoder_preference",
        ) {
            val all = io.github.artcraftandroid.capcraft.core.DecoderPreference.entries
            val next = all[(all.indexOf(AppSettings.decoderPreference) + 1) % all.size]
            AppSettings.setDecoderPreference(context, next)
            io.github.artcraftandroid.capcraft.core.VideoDecoderPool.releaseAll()
            io.github.artcraftandroid.capcraft.playback.PreviewMemoryCoordinator.onSettingsChanged()
        }
        SettingToggleRow(
            label = "Bypass preview proxies",
            checked = AppSettings.bypassProxies,
            onToggle = {
                AppSettings.setBypassProxies(context, !AppSettings.bypassProxies)
                io.github.artcraftandroid.capcraft.core.VideoDecoderPool.releaseAll()
                io.github.artcraftandroid.capcraft.playback.PreviewMemoryCoordinator.onSettingsChanged()
            },
            testTag = "setting_bypass_proxies",
        )
        SettingRow(
            label = "Run 30s playback benchmark",
            value = null,
            testTag = "benchmark_run_button",
        ) {
            launchBenchmark(io.github.artcraftandroid.capcraft.core.BenchmarkMode.FULL_30S)
        }
        SettingRow(
            label = "Run 10s decode-only benchmark",
            value = null,
            testTag = "benchmark_decode_only_button",
        ) {
            launchBenchmark(io.github.artcraftandroid.capcraft.core.BenchmarkMode.DECODE_ONLY_10S)
        }
        SettingRow(
            label = "Run 10s render-only benchmark",
            value = null,
            testTag = "benchmark_render_only_button",
        ) {
            launchBenchmark(io.github.artcraftandroid.capcraft.core.BenchmarkMode.RENDER_ONLY_10S)
        }
        Spacer(Modifier.navigationBarsPadding().height(84.dp))
    }

    if (benchmarkRunning || benchmarkReport != null || benchmarkError != null) {
        Scrim(
            onDismiss = {
                if (!benchmarkRunning) {
                    benchmarkReport = null
                    benchmarkError = null
                }
            },
            alignment = Alignment.Center,
        ) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                tintOnly = true,
                modifier = Modifier.padding(horizontal = 22.dp).fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text(
                        if (benchmarkRunning) benchmarkActiveMode.title else if (benchmarkError != null) "Benchmark Error" else (benchmarkReport?.title ?: "Benchmark Report"),
                        style = ink(17f, FontWeight.SemiBold),
                    )
                    Spacer(Modifier.height(10.dp))
                    when {
                        benchmarkRunning -> {
                            Text(benchmarkStage, style = ink(13f, color = Home.Muted))
                            Spacer(Modifier.height(12.dp))
                            androidx.compose.material3.LinearProgressIndicator(
                                progress = { benchmarkProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                color = Palette.Accent,
                                trackColor = Home.Tile,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text("${(benchmarkProgress * 100).toInt()}%", style = ink(12f, color = Home.Muted))
                            Spacer(Modifier.height(16.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .clip(SquircleShape(10.dp))
                                    .background(Home.Field)
                                    .testTag("benchmark_cancel_button")
                                    .clickable {
                                        benchmarkCancelFlag.set(true)
                                        benchmarkStage = "Stopping..."
                                    },
                                contentAlignment = Alignment.Center,
                            ) { Text("Cancel", style = ink(14f, FontWeight.Medium)) }
                        }
                        benchmarkError != null -> {
                            Text(benchmarkError.orEmpty(), style = ink(14f, color = Palette.Danger))
                            Spacer(Modifier.height(16.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .clip(SquircleShape(10.dp))
                                    .background(Palette.AccentGradient)
                                    .clickable { benchmarkError = null },
                                contentAlignment = Alignment.Center,
                            ) { Text("Close", style = ink(14f, FontWeight.SemiBold, Palette.OnAccent)) }
                        }
                        benchmarkReport != null -> {
                            val reportText = remember(benchmarkReport) { benchmarkReport!!.formatReport() }
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(
                                    reportText,
                                    style = ink(11.5f).copy(
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                        lineHeight = 16.sp,
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(SquircleShape(10.dp))
                                        .background(Home.Field)
                                        .padding(12.dp),
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(SquircleShape(10.dp))
                                        .background(Home.Field)
                                        .testTag("benchmark_copy_button")
                                        .clickable {
                                            clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(reportText))
                                            onCleared("Benchmark report copied")
                                        },
                                    contentAlignment = Alignment.Center,
                                ) { Text("Copy", style = ink(14f, FontWeight.Medium)) }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(SquircleShape(10.dp))
                                        .background(Palette.AccentGradient)
                                        .testTag("benchmark_share_button")
                                        .clickable {
                                            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(android.content.Intent.EXTRA_SUBJECT, benchmarkReport?.title ?: "Flarecut Benchmark")
                                                putExtra(android.content.Intent.EXTRA_TEXT, reportText)
                                            }
                                            context.startActivity(android.content.Intent.createChooser(send, "Share benchmark report"))
                                        },
                                    contentAlignment = Alignment.Center,
                                ) { Text("Share report", style = ink(14f, FontWeight.SemiBold, Palette.OnAccent)) }
                            }
                            Spacer(Modifier.height(8.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .clip(SquircleShape(10.dp))
                                    .background(Home.Field)
                                    .clickable { benchmarkReport = null },
                                contentAlignment = Alignment.Center,
                            ) { Text("Done", style = ink(14f, FontWeight.Medium)) }
                        }
                    }
                }
            }
        }
    }
    if (showProfileDialog) {
        Scrim(onDismiss = { showProfileDialog = false }, alignment = Alignment.Center) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                tintOnly = true,
                modifier = Modifier.padding(horizontal = 22.dp).fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("Device Playback Profile", style = ink(17f, FontWeight.SemiBold))
                    Spacer(Modifier.height(10.dp))
                    val text = deviceProfile?.formatHumanReadable() ?: "No cached profile yet. Tap Re-run below."
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            text,
                            style = ink(11.5f).copy(
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                lineHeight = 16.sp,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(SquircleShape(10.dp))
                                .background(Home.Field)
                                .padding(12.dp),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(SquircleShape(10.dp))
                                .background(Home.Field)
                                .clickable {
                                    if (!selfTestRunning) {
                                        selfTestRunning = true
                                        scope.launch {
                                            val prof = withContext(kotlinx.coroutines.Dispatchers.Default) {
                                                io.github.artcraftandroid.capcraft.playback.DeviceSelfTest.run(context, force = true)
                                            }
                                            selfTestRunning = false
                                            deviceProfile = prof
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text(if (selfTestRunning) "Testing..." else "Re-run", style = ink(14f, FontWeight.Medium)) }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(SquircleShape(10.dp))
                                .background(Palette.AccentGradient)
                                .clickable { showProfileDialog = false },
                            contentAlignment = Alignment.Center,
                        ) { Text("Close", style = ink(14f, FontWeight.SemiBold, Palette.OnAccent)) }
                    }
                }
            }
        }
    }
    if (diagnosticsText != null) {
        val report = diagnosticsText.orEmpty()
        Scrim(onDismiss = { diagnosticsText = null }, alignment = Alignment.Center) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                tintOnly = true,
                modifier = Modifier.padding(horizontal = 18.dp).fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Text("Playback Diagnostics", style = ink(17f, FontWeight.SemiBold))
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(340.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Home.Field)
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(
                                report,
                                style = ink(10.5f).copy(
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    lineHeight = 14.5.sp,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(SquircleShape(10.dp))
                                .background(Home.Field)
                                .testTag("diagnostics_copy_button")
                                .clickable {
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(report))
                                    onCleared("Diagnostics copied")
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text("Copy", style = ink(14f, FontWeight.Medium)) }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(SquircleShape(10.dp))
                                .background(Palette.AccentGradient)
                                .testTag("diagnostics_share_button")
                                .clickable {
                                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(android.content.Intent.EXTRA_SUBJECT, "Flarecut Playback Diagnostics")
                                        putExtra(android.content.Intent.EXTRA_TEXT, report)
                                    }
                                    context.startActivity(android.content.Intent.createChooser(send, "Share playback diagnostics"))
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text("Share", style = ink(14f, FontWeight.SemiBold, Palette.OnAccent)) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Home.Field)
                            .clickable { diagnosticsText = null },
                        contentAlignment = Alignment.Center,
                    ) { Text("Close", style = ink(14f, FontWeight.Medium)) }
                }
            }
        }
    }
    if (clearing) {
        HomeConfirm(
            text = "Clear the cache? Previews and waveforms are made again when needed; projects are kept.",
            confirm = "Clear",
            onDismiss = { clearing = false },
        ) {
            clearing = false
            scope.launch {
                val freed = withContext(Threads.commands) { clearCaches(context) }
                cache = withContext(Threads.commands) { cacheSize(context) }
                onCleared("Cleared ${size(freed)}")
            }
        }
    }
    if (editingAiCap) {
        var capDraft by remember { mutableIntStateOf(AppSettings.dailyAiCap) }
        Scrim(onDismiss = { editingAiCap = false }, alignment = Alignment.Center) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                tintOnly = true,
                modifier = Modifier.padding(horizontal = 28.dp).fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("Daily AI request limit", style = ink(17f, FontWeight.SemiBold))
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Protects your AI credits by capping online requests per day. Used today: ${AppSettings.dailyAiUsed}.",
                        style = ink(13f, color = Home.Muted),
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(20, 60, 120, 250).forEach { preset ->
                            val active = capDraft == preset
                            Box(
                                Modifier.weight(1f).height(48.dp).clip(SquircleShape(10.dp))
                                    .background(if (active) Palette.AccentGradient else SolidColor(Home.Field))
                                    .clickable { capDraft = preset },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("$preset", style = ink(14f, FontWeight.SemiBold, if (active) Palette.OnAccent else Home.Ink))
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    androidx.compose.material3.Slider(
                        value = capDraft.toFloat(),
                        onValueChange = { capDraft = it.toInt().coerceIn(5, 500) },
                        valueRange = 5f..500f,
                    )
                    Text("Max requests/day: $capDraft", style = ink(14f, FontWeight.Medium))
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.weight(1f).height(48.dp).clip(SquircleShape(10.dp)).background(Home.Field)
                                .clickable {
                                    AppSettings.resetDailyAiUsed(context)
                                    onCleared("Daily counter reset")
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text("Reset today", style = ink(13.5f, FontWeight.Medium)) }
                        Box(
                            Modifier.weight(1f).height(48.dp).clip(SquircleShape(10.dp)).background(Palette.AccentGradient)
                                .clickable {
                                    AppSettings.setDailyAiCap(context, capDraft)
                                    editingAiCap = false
                                    onCleared("Daily AI limit set to $capDraft")
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text("Save", style = ink(14f, FontWeight.SemiBold, Palette.OnAccent)) }
                    }
                }
            }
        }
    }
}

private fun appVersion(context: android.content.Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""

/** One settings row: the label, then a value or (when it opens something) a chevron. */
@Composable
private fun SettingRow(label: String, value: String?, testTag: String = "", onClick: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth()
            .then(if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = ink(16f), modifier = Modifier.weight(1f))
            if (!value.isNullOrEmpty()) Text(value, style = ink(15f, color = Home.Muted))
            if (onClick != null && value == null) Glyph(LucideIcons.ChevronRight, Home.Muted, size = 20.dp)
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(1.dp).background(Home.Hairline))
    }
}

@Composable
private fun SettingToggleRow(label: String, checked: Boolean, onToggle: () -> Unit, testTag: String = "") {
    Column(Modifier.fillMaxWidth().then(if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier).clickable(onClick = onToggle)) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = ink(16f), modifier = Modifier.weight(1f))
            androidx.compose.material3.Switch(
                checked = checked,
                onCheckedChange = { onToggle() },
                colors = androidx.compose.material3.SwitchDefaults.colors(
                    checkedThumbColor = Palette.OnAccent,
                    checkedTrackColor = Palette.Accent,
                    uncheckedThumbColor = Home.Muted,
                    uncheckedTrackColor = Home.Tile,
                ),
            )
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(1.dp).background(Home.Hairline))
    }
}

/** A page over the tabs, with a back chevron and a title. */
@Composable
private fun Page(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(Home.Background).statusBarsPadding().navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(50.dp), contentAlignment = Alignment.Center) {
            Text(title, style = ink(17f, FontWeight.SemiBold))
            Box(Modifier.align(Alignment.CenterStart).padding(start = 4.dp).size(44.dp).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                Glyph(LucideIcons.ChevronLeft, Home.Ink, size = 24.dp, description = "Back")
            }
        }
        content()
    }
}

/** Where the app's source lives. */
private const val SOURCE_URL = "https://github.com/artcraft-android/capcraft-android"

/** What Flarecut is, who made the engine under it, and that it is nobody else's app. */
@Composable
private fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val version = remember { appVersion(context) }
    Page("About Flarecut", onBack) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(16.dp))
            Image(
                painter = painterResource(R.drawable.capcraft_logo),
                contentDescription = "Flarecut logo",
                modifier = Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.height(14.dp))
            Text("Flarecut", style = ink(26f, FontWeight.Bold))
            Spacer(Modifier.height(6.dp))
            Text("Version $version", style = ink(13f, color = Home.Muted))
            Spacer(Modifier.height(28.dp))
            Text(
                "A free video editor that keeps your work on your phone. Built on Concat's engine; free " +
                    "software under the GNU Affero General Public License, version 3 or later.",
                style = ink(13f, color = Home.Muted).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "Not affiliated with or endorsed by ByteDance or CapCut.",
                style = ink(13f, color = Home.Muted).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center),
            )
            Spacer(Modifier.height(28.dp))
            // the source, as the licence asks of every copy handed on
            Text("Source code", style = ink(13f, color = Home.Muted))
            Spacer(Modifier.height(4.dp))
            Text(
                SOURCE_URL.removePrefix("https://"),
                style = ink(14f, FontWeight.SemiBold).copy(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline),
                modifier = Modifier.clickable {
                    runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(SOURCE_URL))) }
                }.padding(8.dp),
            )
        }
    }
}

/** How much the engine could make again if it were deleted (see [clearCaches]). */
private fun cacheSize(context: android.content.Context): Long {
    fun sizeOf(f: java.io.File): Long = if (f.isDirectory) f.listFiles().orEmpty().sumOf { sizeOf(it) } else f.length()
    val app = context.cacheDir.listFiles().orEmpty().filter { it.name != "exports" }.sumOf { sizeOf(it) }
    val projects = java.io.File(context.filesDir, "projects").listFiles().orEmpty().sumOf { p ->
        java.io.File(p, "cache").listFiles().orEmpty().filterNot(::kept).sumOf(::sizeOf)
    }
    return app + projects
}

/** A file in a project's cache that a clip shows instead of its media (a reversed, enhanced or steadied copy): never cleared. */
private fun kept(f: java.io.File): Boolean = listOf("reverse-", "enhance-", "stabilize-").any { f.name.startsWith(it) } && !f.name.contains(".part.")

/** Deletes what the engine can make again: the app's cache and each project's cache folder. */
private fun clearCaches(context: android.content.Context): Long {
    io.github.artcraftandroid.capcraft.core.clearRuntimeCaches()
    io.github.artcraftandroid.capcraft.playback.PreviewMemoryCoordinator.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    fun sizeOf(f: java.io.File): Long = if (f.isDirectory) f.listFiles().orEmpty().sumOf { sizeOf(it) } else f.length()
    var freed = 0L
    context.cacheDir.listFiles().orEmpty().filter { it.name != "exports" }.forEach { freed += sizeOf(it); it.deleteRecursively() }
    java.io.File(context.filesDir, "projects").listFiles().orEmpty().forEach { p ->
        java.io.File(p, "cache").listFiles().orEmpty().filterNot(::kept).forEach { freed += sizeOf(it); it.deleteRecursively() }
    }
    return freed
}

/** The licences the app ships with, one after another. */
@Composable
private fun LicencesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val files = listOf(
        "NOTICE.md" to "Flarecut",
        "LICENSE.txt" to "GNU Affero General Public License",
        "THIRD_PARTY_NOTICES.md" to "Engine third-party notices",
        "LICENSE-lucide.txt" to "Lucide icons",
        "LICENSE-material-symbols.txt" to "Material Symbols",
    )
    var open by remember { mutableStateOf<String?>(null) }
    Page(files.firstOrNull { it.first == open }?.second ?: "Licences", onBack = { if (open != null) open = null else onBack() }) {
        val file = open
        if (file == null) {
            files.forEach { (name, title) ->
                SettingRow(title, null) { open = name }
            }
        } else {
            val text = remember(file) {
                runCatching { context.assets.open("licences/$file").bufferedReader().readText() }.getOrDefault("")
            }
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    text,
                    style = ink(12f).copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                )
            }
        }
    }
}

// ── Sheets and dialogs ──

/** A dimmed backdrop that closes what sits on it when tapped. */
@Composable
private fun Scrim(onDismiss: () -> Unit, alignment: Alignment, content: @Composable () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    Box(
        Modifier.fillMaxSize().background(Color(0x66000000)).clickable(
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            indication = null,
            onClick = onDismiss,
        ),
        contentAlignment = alignment,
    ) {
        Box(Modifier.clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}) {
            content()
        }
    }
}

/** How long ago a project was changed, briefly. */
private fun ago(ms: Long): String {
    val minutes = (System.currentTimeMillis() - ms) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "${minutes}m ago"
        minutes < 60 * 24 -> "${minutes / 60}h ago"
        minutes < 60 * 24 * 30 -> "${minutes / (60 * 24)}d ago"
        else -> stamp(ms).substringBefore(' ')
    }
}

/** A trashed project's menu: put it back, or delete it for good. */
@Composable
private fun TrashSheet(p: ProjectSummary, onDismiss: () -> Unit, onRestore: () -> Unit, onDelete: () -> Unit) {
    val cover = rememberCover(p)
    Scrim(onDismiss, Alignment.BottomCenter) {
        GlassSurface(shape = GlassDefaults.DockShape, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 12.dp)) {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Home.Grabber))
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(SquircleShape(8.dp)).background(Home.Tile)) {
                        cover?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(p.name.ifBlank { "Untitled" }, style = ink(15f, FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text(size(p.sizeBytes), style = ink(12f, color = Home.Muted))
                    }
                }
                Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp).height(1.dp).background(Home.Hairline))
                SheetRow(LucideIcons.RotateCcw, "Restore", onRestore)
                SheetRow(LucideIcons.Trash2, "Delete for good", onDelete)
            }
        }
    }
}

/** A project's menu: its cover and name at the top, then one row an action. */
@Composable
private fun ProjectSheet(p: ProjectSummary, onDismiss: () -> Unit, onRename: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    val cover = rememberCover(p)
    Scrim(onDismiss, Alignment.BottomCenter) {
        GlassSurface(shape = GlassDefaults.DockShape, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 12.dp)) {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Home.Grabber))
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(SquircleShape(8.dp)).background(Home.Tile)) {
                        cover?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(p.name.ifBlank { "Untitled" }, style = ink(15f, FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text("${size(p.sizeBytes)} · Updated ${ago(p.modifiedMs)}", style = ink(12f, color = Home.Muted))
                    }
                }
                Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp).height(1.dp).background(Home.Hairline))
                SheetRow(LucideIcons.Pencil, "Rename", onRename)
                SheetRow(LucideIcons.Copy, "Duplicate", onDuplicate)
                SheetRow(LucideIcons.Trash2, "Delete", onDelete)
            }
        }
    }
}

@Composable
private fun SheetRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(54.dp).clickable(onClick = onClick).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, Home.Ink, size = 22.dp)
        Spacer(Modifier.width(14.dp))
        Text(label, style = ink(16f))
    }
}

/** Renaming, in a sheet over the keyboard: the name to change and a Confirm button. */
@Composable
private fun RenameSheet(current: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(current, androidx.compose.ui.text.TextRange(current.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Scrim(onDismiss, Alignment.BottomCenter) {
        GlassSurface(shape = GlassDefaults.DockShape, modifier = Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 16.dp).padding(bottom = 12.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(50.dp), contentAlignment = Alignment.Center) {
                    Text("Rename", style = ink(16f, FontWeight.Bold))
                    Box(Modifier.align(Alignment.CenterEnd).size(48.dp).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                        Glyph(LucideIcons.X, Home.Ink, size = 22.dp, description = "Close")
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(46.dp).clip(SquircleShape(10.dp)).background(Home.Field).padding(start = 14.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it.copy(text = it.text.take(50)) },
                        singleLine = true,
                        textStyle = ink(15f),
                        cursorBrush = SolidColor(Palette.Accent),
                        modifier = Modifier.weight(1f).focusRequester(focus),
                    )
                    if (text.text.isNotEmpty()) {
                        Box(Modifier.size(34.dp).clickable { text = androidx.compose.ui.text.input.TextFieldValue("") }, contentAlignment = Alignment.Center) {
                            Box(Modifier.size(18.dp).clip(RoundedCornerShape(9.dp)).background(Home.Ring), contentAlignment = Alignment.Center) {
                                Glyph(LucideIcons.X, Color.White, size = 12.dp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                val ok = text.text.isNotBlank()
                Box(
                    Modifier.fillMaxWidth().height(48.dp).clip(SquircleShape(10.dp))
                        .background(if (ok) Palette.AccentGradient else SolidColor(Palette.Accent.copy(alpha = 0.4f)))
                        .clickable(enabled = ok) { onDone(text.text.trim()) },
                    contentAlignment = Alignment.Center,
                ) { Text("Confirm", style = ink(15f, FontWeight.SemiBold, Palette.OnAccent)) }
            }
        }
    }
}

/** A question in a card: Cancel, or the action. */
@Composable
private fun HomeConfirm(text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Scrim(onDismiss, Alignment.Center) {
        GlassSurface(shape = GlassDefaults.PopupShape, modifier = Modifier.padding(horizontal = 36.dp).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text, style = ink(16f).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center))
                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier.weight(1f).height(48.dp).clip(SquircleShape(10.dp)).background(Home.Field).clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) { Text("Cancel", style = ink(15f, FontWeight.Medium)) }
                    Box(
                        Modifier.weight(1f).height(48.dp).clip(SquircleShape(10.dp)).background(Palette.AccentGradient).clickable(onClick = onConfirm),
                        contentAlignment = Alignment.Center,
                    ) { Text(confirm, style = ink(15f, FontWeight.SemiBold, Palette.OnAccent)) }
                }
            }
        }
    }
}
