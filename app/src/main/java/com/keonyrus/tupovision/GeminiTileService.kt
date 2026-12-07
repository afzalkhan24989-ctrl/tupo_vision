package com.keonyrus.tupovision

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile to start or stop Gemini Live from the Android notification shade.
 */
class GeminiTileService : TileService() {

  companion object {
    fun requestUpdate(context: Context) {
      runCatching {
        requestListeningState(context, ComponentName(context, GeminiTileService::class.java))
      }
    }
  }

  override fun onStartListening() {
    super.onStartListening()
    refreshTile()
  }

  override fun onClick() {
    super.onClick()
    if (Engine.state.value.running) {
      MediaWatch.beep(starting = false)
      Engine.stop()
      refreshTile()
      return
    }
    val intent =
        Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_START_GEMINI_LIVE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      val pending =
          PendingIntent.getActivity(
              this,
              101,
              intent,
              PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
          )
      startActivityAndCollapse(pending)
    } else {
      @Suppress("DEPRECATION") startActivityAndCollapse(intent)
    }
  }

  private fun refreshTile() {
    val tile = qsTile ?: return
    val state = Engine.state.value
    tile.state = if (state.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    tile.label = getString(R.string.tile_gemini_live)
    tile.subtitle = if (state.running) state.phase.label else "Tap to start"
    tile.updateTile()
  }
}
