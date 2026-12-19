package com.localskydive.agent.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import java.lang.ref.WeakReference

data class PickerRequest(
    val title: String,
    val items: List<String>,
    val multiSelect: Boolean = true,
    val confirmLabel: String = "تأكيد الاختيار"
)

data class PickerResult(
    val cancelled: Boolean,
    val selectedItems: List<String>
)

/**
 * Coordinates suspending requests from AgentOrchestrator with ItemPickerActivity so
 * the user can interactively search & select items and pass them back into the loop.
 */
object ItemPickerBridge {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var currentRequest: PickerRequest? = null
        private set

    private var pendingDeferred: CompletableDeferred<PickerResult>? = null
    private var activeActivity: WeakReference<Activity>? = null

    suspend fun requestSelection(context: Context, request: PickerRequest): PickerResult {
        val deferred = CompletableDeferred<PickerResult>()
        val previousDeferred: CompletableDeferred<PickerResult>?
        val previousActivity: Activity?

        synchronized(lock) {
            previousDeferred = pendingDeferred
            previousActivity = activeActivity?.get()
            currentRequest = request
            pendingDeferred = deferred
        }

        previousDeferred?.complete(PickerResult(cancelled = true, selectedItems = emptyList()))
        if (previousActivity != null && !previousActivity.isFinishing) {
            mainHandler.post {
                if (!previousActivity.isFinishing) previousActivity.finish()
            }
        }

        val intent = Intent(context, ItemPickerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)

        return try {
            deferred.await()
        } finally {
            val activityToClose: Activity?
            synchronized(lock) {
                if (pendingDeferred === deferred) {
                    pendingDeferred = null
                    currentRequest = null
                }
                activityToClose = activeActivity?.get()
            }
            if (!deferred.isCompleted && activityToClose != null && !activityToClose.isFinishing) {
                mainHandler.post {
                    if (!activityToClose.isFinishing) activityToClose.finish()
                }
            }
        }
    }

    fun registerActivity(activity: Activity) {
        synchronized(lock) {
            activeActivity = WeakReference(activity)
        }
    }

    fun unregisterActivity(activity: Activity) {
        synchronized(lock) {
            if (activeActivity?.get() === activity) {
                activeActivity = null
            }
        }
    }

    fun complete(result: PickerResult) {
        val deferred: CompletableDeferred<PickerResult>?
        synchronized(lock) {
            deferred = pendingDeferred
            pendingDeferred = null
            currentRequest = null
        }
        deferred?.complete(result)
    }

    fun cancelActive() {
        val deferred: CompletableDeferred<PickerResult>?
        val activity: Activity?
        synchronized(lock) {
            deferred = pendingDeferred
            pendingDeferred = null
            currentRequest = null
            activity = activeActivity?.get()
        }
        deferred?.complete(PickerResult(cancelled = true, selectedItems = emptyList()))
        if (activity != null && !activity.isFinishing) {
            mainHandler.post {
                if (!activity.isFinishing) activity.finish()
            }
        }
    }
}
