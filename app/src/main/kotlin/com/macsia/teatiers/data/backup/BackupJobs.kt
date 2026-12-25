package com.macsia.teatiers.data.backup

import android.content.Context
import androidx.room.InvalidationTracker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.macsia.teatiers.BuildConfig
import com.macsia.teatiers.data.db.TeaDatabase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BackupEntry {
    fun backups(): ScheduledBackups
    fun jobs(): BackupJobs
    fun database(): TeaDatabase
}

@Singleton
class BackupJobs @Inject constructor(@ApplicationContext private val context: Context) {
    private val work by lazy { WorkManager.getInstance(context) }
    // A LAN-only route can work without Android's validated internet capability.
    private val constraints = Constraints.Builder().setRequiresStorageNotLow(true).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val observer = object : InvalidationTracker.Observer(
        "boards", "tiers", "catalog_refs", "tea_samples", "placements", "tea_flavors", "purchase_locations", "tea_photos",
    ) {
        override fun onInvalidated(tables: Set<String>) {
            work.enqueueUniqueWork(
                "collection-change", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<CollectionWorker>().setInitialDelay(2, TimeUnit.MINUTES)
                    .setConstraints(constraints).build(),
            )
        }
    }

    fun observe(entry: BackupEntry) {
        scope.launch {
            entry.backups().settings.map { it.automatic && it.connected }.distinctUntilChanged().collect { active ->
                if (active) {
                    entry.database().invalidationTracker.addObserver(observer)
                    schedule()
                } else {
                    entry.database().invalidationTracker.removeObserver(observer)
                    cancel()
                }
            }
        }
    }

    fun schedule() {
        work.enqueueUniquePeriodicWork(
            "collection-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CollectionWorker>(6, TimeUnit.HOURS).setConstraints(constraints).build(),
        )
    }

    fun cancel() {
        work.cancelUniqueWork("collection-periodic")
        work.cancelUniqueWork("collection-change")
    }
}

class CollectionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (BuildConfig.BACKUP_BASE_URL.isEmpty()) return Result.success()
        val entry = EntryPointAccessors.fromApplication(applicationContext, BackupEntry::class.java)
        return try {
            entry.backups().save(background = true)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is AccessDenied, is BackupConflict, is EmptyCollection, is BackupArchive.TooLargeException -> Result.success()
                else -> if (runAttemptCount < 5) Result.retry() else Result.failure()
            }
        }
    }
}
