package com.deniscerri.ytdl.util

import android.content.Context
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.deniscerri.ytdl.work.DownloadWorker
import java.util.concurrent.TimeUnit

/**
 * Decides whether a failed download is worth retrying and schedules the retry.
 * Partial data (.part / fragment files) lives in the per-download cache folder and is never deleted here,
 * so yt-dlp's own "--continue" picks it up on the next attempt.
 * Retry counters are kept in a small preferences file so they survive process death.
 */
object ResumeUtil {
    private const val STORE = "resume_state"
    const val MAX_RETRIES = 6
    private val DELAYS_SEC = longArrayOf(15, 30, 60, 120, 240, 480)

    private val RECOVERABLE = listOf(
        "timed out", "timeout", "connection reset", "connection aborted", "connection refused",
        "broken pipe", "network is unreachable", "temporary failure in name resolution",
        "failed to resolve", "getaddrinfo", "unable to connect", "remote end closed",
        "incompleteread", "incomplete read", "eof occurred", "ssl:", "unexpected eof",
        "http error 500", "http error 502", "http error 503", "http error 504", "http error 429",
        "unable to download", "fragment", "transporterror", "no route to host"
    )
    private val PERMANENT = listOf(
        "http error 401", "http error 403", "http error 404", "http error 410",
        "video unavailable", "private video", "sign in", "unsupported url", "is not a valid url",
        "no space left", "permission denied", "requested format is not available", "drm"
    )

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean("resume_failed_downloads", true)

    fun isRecoverable(error: Throwable): Boolean {
        val msg = (error.message ?: error.toString()).lowercase()
        if (PERMANENT.any { msg.contains(it) }) return false
        return RECOVERABLE.any { msg.contains(it) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun retryCount(context: Context, id: Long): Int = prefs(context).getInt(id.toString(), 0)

    fun clear(context: Context, id: Long) {
        prefs(context).edit().remove(id.toString()).apply()
    }

    /** Returns the delay in ms before the next attempt, or null when no automatic retry should happen. */
    fun nextRetryDelayMs(context: Context, id: Long, error: Throwable): Long? {
        if (!isEnabled(context) || !isRecoverable(error)) {
            clear(context, id)
            return null
        }
        val attempt = retryCount(context, id)
        if (attempt >= MAX_RETRIES) {
            clear(context, id) // fresh budget if the user retries manually
            return null
        }
        prefs(context).edit().putInt(id.toString(), attempt + 1).apply()
        return TimeUnit.SECONDS.toMillis(DELAYS_SEC[attempt.coerceAtMost(DELAYS_SEC.size - 1)])
    }

    /** Waits for a connected network, then lets DownloadWorker pick the re-queued item up. */
    fun enqueueRetryWorker(context: Context, id: Long, delayMs: Long) {
        val input = Data.Builder()
            .putLongArray("priority_item_ids", longArrayOf(id))
            .putBoolean("continue_after_priority_ids", true)
            .build()
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .addTag("download")
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .setInputData(input)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "resume_$id", ExistingWorkPolicy.REPLACE, request
        )
    }

    /**
     * Called once per fresh process. Any item still marked Active has no live yt-dlp process behind it
     * (the process was killed), so it is put back in the queue; its partial files are still in the cache folder.
     * Existing download workers are cancelled first so the recovered items cannot be started twice.
     */
    suspend fun recoverInterrupted(context: Context) {
        if (!isEnabled(context)) return
        val dao = com.deniscerri.ytdl.database.DBManager.getInstance(context).downloadDao
        val interrupted = dao.getActiveDownloadsList()
        if (interrupted.isEmpty()) return
        interrupted.forEach {
            it.status = com.deniscerri.ytdl.database.repository.DownloadRepository.Status.Queued.toString()
            it.downloadStartTime = 0L
        }
        dao.updateMultiple(interrupted)
        WorkManager.getInstance(context).cancelAllWorkByTag("download")
        val input = Data.Builder()
            .putLongArray("priority_item_ids", interrupted.take(20).map { it.id }.toLongArray())
            .putBoolean("continue_after_priority_ids", true)
            .build()
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .addTag("download")
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(input)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "resume_recovery_" + System.currentTimeMillis(), ExistingWorkPolicy.REPLACE, request
        )
    }
}
