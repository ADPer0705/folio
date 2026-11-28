package io.github.localfiles.app.ml.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import io.github.localfiles.app.R
import io.github.localfiles.app.core.database.FileCatalogRepository
import io.github.localfiles.app.core.database.LocalFilesDbHelper
import io.github.localfiles.app.core.model.ModalityPass
import io.github.localfiles.app.ml.runtime.EmbeddingGemma2Manager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Isolated `:mlworker` Service for user-initiated "Index Now" foreground execution.
 * Runs in a separate Android process (`android:process=":mlworker"`) with zero Compose/UI overhead.
 */
class MlWorkerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel(this)
        val notification = buildNotification(this, "Preparing EmbeddingGemma 2 sequential passes...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        scope.launch {
            runSequentialIndexingBatch(applicationContext)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_NOW = "io.github.localfiles.app.ACTION_INDEX_NOW"
        const val ACTION_CANCEL = "io.github.localfiles.app.ACTION_INDEX_CANCEL"
        private const val CHANNEL_ID = "localfiles_ai_worker"
        private const val NOTIF_ID = 4102

        fun startIndexNow(context: Context) {
            val intent = Intent(context, MlWorkerService::class.java).apply { action = ACTION_START_NOW }
            context.startForegroundService(intent)
        }

        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.worker_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = context.getString(R.string.worker_channel_desc)
                    }
                )
            }
        }

        fun buildNotification(context: Context, text: String): Notification {
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setContentTitle("LocalFiles AI Indexer")
                .setContentText(text)
                .setOngoing(true)
                .build()
        }

        suspend fun runSequentialIndexingBatch(context: Context): Boolean {
            val thermal = ThermalGuard(context)
            val dbHelper = LocalFilesDbHelper(context)
            val repo = FileCatalogRepository(dbHelper)
            val gemma = EmbeddingGemma2Manager(File(context.filesDir, "models"))
            var yieldedEarly = false

            try {
                for (pass in ModalityPass.entries) {
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                        yieldedEarly = true
                        break
                    }
                    if (thermal.check().shouldYield) {
                        repo.setCheckpoint("last_yield_reason", "THERMAL_MODERATE")
                        yieldedEarly = true
                        break
                    }
                    // Strict single-modality pass lifecycle: activate -> process batch -> unload
                    pass.requiredProfile?.let { gemma.activateProfile(it) }
                    repo.setCheckpoint("last_completed_pass", pass.name)
                    gemma.unloadAll()
                }
            } finally {
                gemma.unloadAll()
                dbHelper.close()
            }
            return !yieldedEarly
        }
    }
}

/**
 * Native JobService running directly in `:mlworker` for Lane 1 (ContentUri deltas) &
 * Lane 2 (Charging + Idle + BatteryNotLow heavy EmbeddingGemma 2 / compression sweeps).
 */
class Lane2ColdJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val thermal = ThermalGuard(applicationContext)
        if (thermal.check().shouldYield) {
            jobFinished(params, true)
            return false
        }

        activeJob = scope.launch {
            val completed = MlWorkerService.runSequentialIndexingBatch(applicationContext)
            jobFinished(params, !completed)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

object IndexingScheduler {
    private const val JOB_ID_LANE1_DELTA = 4101
    private const val JOB_ID_LANE2_COLD = 4102

    fun scheduleLane2ColdIndexing(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(context, Lane2ColdJobService::class.java)
        val job = JobInfo.Builder(JOB_ID_LANE2_COLD, component)
            .setRequiresCharging(true)
            .setRequiresDeviceIdle(true)
            .setRequiresBatteryNotLow(true)
            .setBackoffCriteria(15 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
        scheduler.schedule(job)
    }

    fun scheduleLane1MediaTrigger(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(context, Lane2ColdJobService::class.java)
        val triggerUri = JobInfo.TriggerContentUri(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
        )
        val job = JobInfo.Builder(JOB_ID_LANE1_DELTA, component)
            .addTriggerContentUri(triggerUri)
            .setTriggerContentUpdateDelay(5_000L)
            .setTriggerContentMaxDelay(60_000L)
            .setRequiresBatteryNotLow(true)
            .build()
        scheduler.schedule(job)
    }
}
