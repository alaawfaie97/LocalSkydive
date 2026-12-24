package com.localskydive.agent.mcp

import com.localskydive.agent.R

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.localskydive.agent.config.AgentPreferences

class McpServerService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LocalMcpServer.stop()
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = AgentPreferences(this)
        val res = LocalMcpServer.start(
            context = this,
            port = prefs.mcpServerPort,
            bindLan = prefs.mcpBindLan,
            authToken = prefs.mcpAuthToken
        )
        val endpoint = res.getOrElse { "Error: ${it.message}" }
        startForegroundWithStatus(endpoint)
        return START_STICKY
    }

    override fun onDestroy() {
        LocalMcpServer.stop()
        super.onDestroy()
    }

    private fun startForegroundWithStatus(endpoint: String) {
        val channelId = "local_skydive_mcp_server"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "LocalSkydive MCP Server",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val stopIntent = Intent(this, McpServerService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            4001,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_skydive)
            .setContentTitle("🔌 MCP Server Running")
            .setContentText(endpoint)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop MCP", stopPending)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(4002, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(4002, notif)
        }
    }

    companion object {
        const val ACTION_STOP = "com.localskydive.agent.ACTION_STOP_MCP"
    }
}
