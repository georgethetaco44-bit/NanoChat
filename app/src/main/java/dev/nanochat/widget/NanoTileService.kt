package dev.nanochat.widget

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.nanochat.R

/**
 * Quick Settings tile ("Ask Nano") that opens the floating [QuickAskActivity] overlay from
 * anywhere in the system shade.
 */
class NanoTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.subtitle = getString(R.string.tile_subtitle)
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun { launchQuickAsk() }
    }

    private fun launchQuickAsk() {
        val intent = QuickAskActivity.launchIntent(this, voice = false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
