package com.huaweigms.screenlens

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class GameTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (GameTranslateService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Перевод игр"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (GameTranslateService.isRunning) {
            stopService(Intent(this, GameTranslateService::class.java))
            qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() }
            return
        }
        val intent = Intent(this, ScreenCaptureActivity::class.java).apply {
            putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_GAME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
