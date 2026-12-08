package com.algithaproject.myserver.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi

/**
 * Quick Settings Tile ("Clipboard Access") for 1-tap pause of Accessibility
 * before opening protected apps, or opening Accessibility Settings to re-enable.
 */
@RequiresApi(Build.VERSION_CODES.N)
class ClipboardAccessTileService : TileService() {

    companion object {
        fun requestTileRefresh(context: Context) {
            try {
                requestListeningState(
                    context,
                    ComponentName(context, ClipboardAccessTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val enabled = ClipboardAccessibilityService.isAccessibilityEnabled(this)
        val paused = ClipboardSyncClient.isSyncPaused(this)
        val isActive = enabled && !paused
        tile.state = if (isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (isActive) "Active" else "Paused"
        }
        try {
            tile.updateTile()
        } catch (_: Exception) {
        }
    }

    override fun onClick() {
        super.onClick()
        val enabled = ClipboardAccessibilityService.isAccessibilityEnabled(this)
        if (enabled) {
            ClipboardAccessibilityService.requestDisableSelf(this)
            refreshTileState()
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(applicationContext, "Clipboard access paused", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                }
            }
        } else {
            if (PrivilegedBridge.setAccessibilityEnabledDirect(this, true)) {
                refreshTileState()
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(applicationContext, "Clipboard access enabled", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                    }
                }
                return
            }
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pending = PendingIntent.getActivity(
                        this,
                        43,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pending)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            } catch (_: Exception) {
            }
        }
    }
}
