package io.github.localfiles.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.database.LocalFilesDbHelper
import io.github.localfiles.app.core.search.HybridSearchEngine
import io.github.localfiles.app.core.search.VectorSlabStore
import io.github.localfiles.app.core.security.VaultCryptoManager
import io.github.localfiles.app.core.storage.DownsampledThumbnailLoader
import io.github.localfiles.app.core.storage.MediaDeltaScanner
import io.github.localfiles.app.ml.runtime.DeviceCapabilities
import io.github.localfiles.app.ml.runtime.DeviceCapabilityChecker
import io.github.localfiles.app.ml.runtime.EmbeddingGemma2Manager
import io.github.localfiles.app.ml.worker.BurstCircuitBreaker
import io.github.localfiles.app.ml.worker.ThermalGuard
import java.io.File

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val dbHelper = LocalFilesDbHelper(appContext)
    val repository = FileCatalogRepository(dbHelper)
    val vectorSlab = VectorSlabStore(File(appContext.filesDir, "slabs"))
    val embeddingManager = EmbeddingGemma2Manager(File(appContext.filesDir, "models"))
    val mediaScanner = MediaDeltaScanner(appContext, repository)
    val thumbnailLoader = DownsampledThumbnailLoader(appContext)
    val searchEngine = HybridSearchEngine(appContext, repository, vectorSlab, embeddingManager)
    val vaultManager = VaultCryptoManager(appContext, repository, vectorSlab)
    val burstBreaker = BurstCircuitBreaker()
    val thermalGuard = ThermalGuard(appContext)
    val capabilities: DeviceCapabilities = DeviceCapabilityChecker.inspect(appContext)

    init {
        vectorSlab.load()
    }
}

class LocalFilesApplication : Application() {
    var container: AppContainer? = null
        private set

    override fun onCreate() {
        super.onCreate()
        // Process-aware guard: :mlworker must skip UI/thumbnail initialization to keep PSS minimal
        if (!isWorkerProcess()) {
            container = AppContainer(this)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        container?.embeddingManager?.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            container?.thumbnailLoader?.evictAll()
        }
    }

    private fun isWorkerProcess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName().endsWith(":mlworker")
        }
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.runningAppProcesses?.any { it.pid == pid && it.processName.endsWith(":mlworker") } == true
    }
}
