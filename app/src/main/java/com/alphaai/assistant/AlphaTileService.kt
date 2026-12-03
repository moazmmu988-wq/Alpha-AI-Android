package com.alphaai.assistant

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: toggle background listening from the notification shade. */
class AlphaTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val prefs = Prefs(this)
        if (prefs.backgroundListening) {
            AssistantService.stop(this)
            prefs.backgroundListening = false
        } else {
            AssistantService.start(this)
            prefs.backgroundListening = true
        }
        refresh()
    }

    private fun refresh() {
        qsTile?.let { tile ->
            val on = Prefs(this).backgroundListening
            tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = "Alpha listening"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                tile.subtitle = if (on) "On - mic live" else "Off"
            }
            tile.updateTile()
        }
    }
}
