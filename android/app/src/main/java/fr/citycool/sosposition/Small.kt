package fr.citycool.sosposition

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Vérification des autorisations. */
object Perms {
    private fun has(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    fun hasLocation(ctx: Context) = has(ctx, Manifest.permission.ACCESS_FINE_LOCATION) || has(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)
    fun hasPrecise(ctx: Context) = has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
    fun hasBackground(ctx: Context) = has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    fun hasSms(ctx: Context) = has(ctx, Manifest.permission.SEND_SMS)
    fun hasNotif(ctx: Context) = android.os.Build.VERSION.SDK_INT < 33 || has(ctx, Manifest.permission.POST_NOTIFICATIONS)
    fun batteryFree(ctx: Context) = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
}

/** Relance le suivi après un redémarrage du téléphone ou une mise à jour de l'appli. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Settings(context).running && Perms.hasLocation(context)) TrackerService.send(context, TrackerService.ACTION_START)
    }
}

/** Bouton « Alerte » dans les réglages rapides (volet du haut), utilisable téléphone verrouillé. */
class AlertTileService : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "Alerte"
            updateTile()
        }
    }

    override fun onClick() {
        TrackerService.send(this, TrackerService.ACTION_SOS)
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = "Alerte envoyée"
            updateTile()
        }
    }
}
