package com.localskydive.agent.tile

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.localskydive.agent.MainActivity
import com.localskydive.agent.R
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.overlay.FloatingOverlayService
import com.localskydive.agent.widget.SkydiveWidgetProvider
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * Quick Settings Tile inspired by Joyride's StartTile.
 * Lets the user toggle LocalSkydive's floating assistant (or stop a running task)
 * directly from Samsung's Quick Panel, with unlockAndRun and API 34-safe launching.
 */
class SkydiveTileService : TileService() {

    private val scope = MainScope()

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
        scope.launch {
            AgentOrchestrator.state.collect { state ->
                refreshTile(agentRunning = state.isRunning)
            }
        }
    }

    override fun onStopListening() {
        scope.coroutineContext.cancelChildren()
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val overlayActive = FloatingOverlayService.isRunning
        val agentActive = AgentOrchestrator.state.value.isRunning

        when {
            overlayActive || agentActive -> {
                if (agentActive) {
                    AgentOrchestrator.stopImmediately()
                }
                if (overlayActive) {
                    stopService(Intent(this, FloatingOverlayService::class.java))
                }
                refreshTile(overlayRunning = false, agentRunning = false)
                SkydiveWidgetProvider.refreshAll(this, active = false)
            }
            qsTile?.state == Tile.STATE_ACTIVE -> {
                // Re-sync if the service stopped right before the user's tap arrived.
                refreshTile(overlayRunning = false, agentRunning = false)
            }
            isLocked -> unlockAndRun { startAssistantOrOpenApp() }
            else -> startAssistantOrOpenApp()
        }
    }

    private fun startAssistantOrOpenApp() {
        if (!Settings.canDrawOverlays(this)) {
            launchMainActivity()
            return
        }
        val started = try {
            ContextCompat.startForegroundService(this, Intent(this, FloatingOverlayService::class.java))
            true
        } catch (_: Throwable) {
            false
        }
        if (started) {
            refreshTile(overlayRunning = true, agentRunning = AgentOrchestrator.state.value.isRunning)
            SkydiveWidgetProvider.refreshAll(this, active = true)
        } else {
            launchMainActivity()
        }
    }

    private fun launchMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                TILE_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTile(
        overlayRunning: Boolean = FloatingOverlayService.isRunning,
        agentRunning: Boolean = AgentOrchestrator.state.value.isRunning
    ) {
        val tile = qsTile ?: return
        val active = overlayRunning || agentRunning
        tile.label = getString(R.string.app_name)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        // minSdk is 30, so Tile.subtitle (API 29+) is always available.
        tile.subtitle = when {
            agentRunning -> "Active · Running"
            overlayRunning -> "Active"
            else -> "Off"
        }
        tile.updateTile()
    }

    companion object {
        private const val TILE_REQUEST_CODE = 2041

        /** Requests the system to refresh this Quick Settings tile's active/inactive state. */
        fun requestSync(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context, SkydiveTileService::class.java)
                )
            } catch (_: Throwable) {
            }
        }

        /**
         * Prompts the user to add LocalSkydive's Quick Settings Tile on Android 13+ (API 33+).
         * Invokes [onResult] with true when added or already added, false otherwise.
         */
        fun requestAddTile(context: Context, onResult: ((Boolean) -> Unit)? = null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                onResult?.invoke(false)
                return
            }
            val manager = try {
                context.getSystemService(StatusBarManager::class.java)
            } catch (_: Throwable) {
                null
            }
            if (manager == null) {
                onResult?.invoke(false)
                return
            }
            try {
                manager.requestAddTileService(
                    ComponentName(context, SkydiveTileService::class.java),
                    context.getString(R.string.app_name),
                    Icon.createWithResource(context, android.R.drawable.ic_btn_speak_now),
                    ContextCompat.getMainExecutor(context)
                ) { result ->
                    val ok = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                        result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                    onResult?.invoke(ok)
                }
            } catch (_: Throwable) {
                onResult?.invoke(false)
            }
        }
    }
}
