package com.chmouel.liseur.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chmouel.liseur.container

/** Goes through the watched folders after a book was left, so that what was marked in it reaches KOReader. */
class KoreaderHighlightsWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        applicationContext.container.libraryRepository.rescanAll()
        return Result.success()
    }

    companion object {
        private const val NAME = "koreader-highlights"

        /** Appended, because a run that has begun may have passed the book already. */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<KoreaderHighlightsWorker>().build(),
            )
        }
    }
}
