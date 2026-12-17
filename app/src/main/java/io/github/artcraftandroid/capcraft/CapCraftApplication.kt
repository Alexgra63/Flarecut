package io.github.artcraftandroid.capcraft

import android.app.Application
import android.content.ComponentCallbacks2
import io.github.artcraftandroid.capcraft.core.AppSettings
import io.github.artcraftandroid.capcraft.core.CoreEnv
import io.github.artcraftandroid.capcraft.core.init
import io.github.artcraftandroid.capcraft.core.trimMemory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class CapCraftApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The engine, started once per process on a background thread. */
    val engine: Deferred<Result<Unit>> by lazy {
        scope.async {
            runCatching {
                File(cacheDir, "exports").mkdirs()
                CoreEnv.appContext = applicationContext
                CoreEnv.configureMemoryBudgets(applicationContext)
                AppSettings.load(applicationContext)
                io.github.artcraftandroid.capcraft.ui.editor.Thumbs.configureMemoryBudget(applicationContext)
                io.github.artcraftandroid.capcraft.core.CapCraftDecode.logStartupAudit(applicationContext)
                init(filesDir.absolutePath, cacheDir.absolutePath)
                engineLoaded = true
            }
        }
    }

    @Volatile
    private var engineLoaded = false

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        io.github.artcraftandroid.capcraft.playback.PreviewMemoryCoordinator.onTrimMemory(level)
        if (!engineLoaded) return
        val critical = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (critical || level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            scope.launch { runCatching { trimMemory(force = critical) } }
        }
    }
}
