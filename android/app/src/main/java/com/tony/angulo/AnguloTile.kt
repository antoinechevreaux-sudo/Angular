package com.tony.angulo

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/* Botón «Ángulo» en los ajustes rápidos (desliza desde arriba): toca para empezar un ciclo, toca otra vez para pararlo.
   Funciona con Waze delante y desde la pantalla de bloqueo. */
class AnguloTile : TileService() {
    companion object {
        fun refresh(c: Context) { try { requestListeningState(c, ComponentName(c, AnguloTile::class.java)) } catch (_: Exception) {} }
    }
    override fun onStartListening() { pinta() }
    override fun onClick() {
        val s = AnguloService.instance
        if (AnguloService.running && s != null) { s.toggle(); qsMain.postDelayed({ pinta() }, 300); return }
        // el servicio no está en marcha: abrimos la app, que lo arranca (Android no deja encender el micrófono desde aquí)
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("activar", true)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
    private val qsMain = android.os.Handler(android.os.Looper.getMainLooper())
    private fun pinta() {
        val t = qsTile ?: return
        t.state = if (AnguloService.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Ángulo"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (AnguloService.active) "Midiendo" else if (AnguloService.running) "Listo" else "Apagado"
        t.updateTile()
    }
}
