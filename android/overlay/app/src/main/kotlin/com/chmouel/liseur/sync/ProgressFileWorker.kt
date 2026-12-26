package com.chmouel.liseur.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chmouel.liseur.container

/** Brings the progress file in the watched folders up to date. */
class ProgressFileWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    // A folder that cannot be written is tried again when a book is next left.
    override suspend fun doWork(): Result {
        applicationContext.container.progressFile.update()
        return Result.success()
    }

    companion object {
        private const val NAME = "progress-file"

        /** Appended, because stopping a run halfway would leave half a file. */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ProgressFileWorker>().build(),
            )
        }
    }
}
