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
            tile.state = if (Prefs(this).backgroundListening) Tile.STATE_ACTIVE
            else Tile.STATE_INACTIVE
            tile.label = "Alpha listening"
            tile.updateTile()
        }
    }
}
