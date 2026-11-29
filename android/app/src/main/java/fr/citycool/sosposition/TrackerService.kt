package fr.citycool.sosposition

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Service de premier plan : fonctionne écran verrouillé.
 * - Mode normal : une position toutes les N minutes (historique + salon de suivi Discord).
 * - Alerte : position précise, SMS automatiques, message Discord, puis suivi en direct
 *   (chaque minute si déplacement > 30 m, sinon toutes les 5 min) jusqu'à « Arrêter le suivi ».
 */
class TrackerService : Service() {

    companion object {
        const val ACTION_START = "fr.citycool.sosposition.START"
        const val ACTION_STOP = "fr.citycool.sosposition.STOP"
        const val ACTION_SOS = "fr.citycool.sosposition.SOS"
        const val ACTION_TRACK_STOP = "fr.citycool.sosposition.TRACK_STOP"
        const val ACTION_OK = "fr.citycool.sosposition.OK"
        private const val CHANNEL = "localisation"
        private const val NOTIF_ID = 42
        private const val LIVE_EVERY = 60_000L
        private const val LIVE_MOVE = 30f
        private const val SOS_WAIT = 12_000L

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, TrackerService::class.java).setAction(action)
            try { ctx.startForegroundService(i) } catch (e: Exception) {
                try { ctx.startService(i) } catch (_: Exception) { }
            }
        }
    }

    private lateinit var st: Settings
    private lateinit var lm: LocationManager
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var updatesEvery = 0L
    private var lastRecordAt = 0L
    private var lastFix: Location? = null

    // Alerte et suivi en direct
    private var sosPending = false
    private var sosBest: Location? = null
    private var origin: Location? = null
    private var lastSent: Location? = null
    private var lastSentAt = 0L

    private val listener = LocationListener { loc -> onLocation(loc) }
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        st = Settings(this)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createChannel()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { Outbox.flush(this@TrackerService) }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCallback = cb } catch (_: Exception) { }
    }

    override fun onDestroy() {
        try { lm.removeUpdates(listener) } catch (_: Exception) { }
        netCallback?.let { try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) { } }
        releaseWake()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Perms.hasLocation(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
            ACTION_SOS -> startSos()
            ACTION_TRACK_STOP -> stopLive(true)
            ACTION_OK -> sendOk()
            else -> {
                st.running = true
                if (st.live) startUpdates(15_000L) else startUpdates(normalEvery())
            }
        }
        Outbox.flush(this)
        refreshNotification()
        return START_STICKY
    }

    private fun normalEvery() = st.intervalMin * 60_000L

    // ---------- Localisation ----------
    @SuppressLint("MissingPermission")
    private fun startUpdates(everyMs: Long) {
        if (everyMs == updatesEvery) return
        updatesEvery = everyMs
        try { lm.removeUpdates(listener) } catch (_: Exception) { }
        val providers = lm.allProviders
        try {
            if (providers.contains("fused")) lm.requestLocationUpdates("fused", everyMs, 0f, listener, Looper.getMainLooper())
            if (providers.contains(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, everyMs, 0f, listener, Looper.getMainLooper())
            if (providers.contains(LocationManager.NETWORK_PROVIDER)) lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, everyMs, 0f, listener, Looper.getMainLooper())
        } catch (_: SecurityException) { }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(): Location? {
        var best: Location? = lastFix
        for (p in lm.allProviders) {
            val l = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
            if (best == null || l.time > best.time + 60_000 || (l.time >= best.time - 60_000 && l.accuracy < best.accuracy)) best = l
        }
        return best
    }

    private fun onLocation(loc: Location) {
        // Garde la meilleure position récente (plusieurs sources : fused, GPS, réseau)
        val prev = lastFix
        if (prev == null || loc.time - prev.time > 20_000 || loc.accuracy <= prev.accuracy) lastFix = loc
        st.lastFixAt = System.currentTimeMillis()

        if (sosPending) {
            if (sosBest == null || loc.accuracy < sosBest!!.accuracy) sosBest = loc
            if (loc.accuracy <= 50f) fireSos()
            return
        }
        if (st.live) liveTick(lastFix!!) else normalTick(lastFix!!)
        Outbox.flush(this)
    }

    private fun normalTick(l: Location) {
        val now = System.currentTimeMillis()
        if (now - lastRecordAt < normalEvery() - 20_000) return
        lastRecordAt = now
        History.add(this, l, 'p')
        val bat = Msg.battery(this)
        if (st.trackHook.isNotEmpty()) {
            Outbox.add(this, st.trackHook,
                "📍 Position · ${Msg.map(l)} · ±${l.accuracy.toInt()} m · ${Msg.time(l.time)}${if (bat != null) " · batterie $bat%" else ""}")
        }
        refreshNotification()
    }

    // ---------- Alerte ----------
    private fun startSos() {
        acquireWake(3 * 60_000L)
        sosPending = true
        sosBest = null
        updatesEvery = 0L
        startUpdates(5_000L)
        val fresh = lastFix
        if (fresh != null && System.currentTimeMillis() - fresh.time < 30_000 && fresh.accuracy <= 50f) { sosBest = fresh; fireSos(); return }
        main.postDelayed({ if (sosPending) fireSos() }, SOS_WAIT)
        refreshNotification("Alerte : recherche de la position…")
    }

    private fun fireSos() {
        if (!sosPending) return
        sosPending = false
        val l = sosBest ?: lastKnown()
        val now = System.currentTimeMillis()
        val bat = Msg.battery(this)
        val who = st.name.takeIf { it.isNotBlank() }
        // 1. SMS automatiques (fonctionnent sans internet)
        val sms = if (l != null)
            "SOS URGENCE${if (who != null) " " + Msg.ascii(who).take(20) else ""}: besoin d'aide. ${Msg.map(l)} (+/-${l.accuracy.toInt()} m, ${Msg.hm(l.time)}${if (bat != null) ", batt $bat%" else ""})"
        else "SOS URGENCE${if (who != null) " " + Msg.ascii(who).take(20) else ""}: besoin d'aide. Position indisponible (${Msg.hm(now)})"
        val smsSent = if (Perms.hasSms(this)) Sms.send(this, st.contactList(), sms) else 0
        // 2. Discord
        val text = if (l != null)
            "🆘 URGENCE${if (who != null) " – $who" else ""} : j'ai besoin d'aide.\nMa position : ${Msg.map(l)}\nPrécision ±${l.accuracy.toInt()} m · relevée à ${Msg.time(l.time)}${if (bat != null) " · batterie $bat%" else ""}\n(SMS envoyés à $smsSent contact(s) · suivi en direct activé)"
        else "🆘 URGENCE${if (who != null) " – $who" else ""} : j'ai besoin d'aide. Position indisponible pour le moment (${Msg.time(now)}). Suivi en direct activé."
        Outbox.add(this, st.alertHook, text, st.ping)
        if (l != null) History.add(this, l, 's')
        // 3. Suivi en direct
        origin = l
        lastSent = l
        lastSentAt = now
        st.live = true
        updatesEvery = 0L
        startUpdates(15_000L)
        refreshNotification()
    }

    private fun liveTick(l: Location) {
        val now = System.currentTimeMillis()
        val ref = lastSent
        val moved = if (ref != null) ref.distanceTo(l) else Float.MAX_VALUE
        val since = now - lastSentAt
        val movedEnough = moved >= LIVE_MOVE && since >= LIVE_EVERY - 5_000
        val heartbeat = since >= 5 * LIVE_EVERY - 5_000
        if (!movedEnough && !heartbeat) return
        val far = origin?.distanceTo(l)
        val text = if (movedEnough)
            "📍 Suivi en direct · ${Msg.map(l)} · ±${l.accuracy.toInt()} m · ${Msg.hm(l.time)}${if (far != null) " · à ${Msg.dist(far)} du point d'alerte" else ""}"
        else
            "⏱️ Suivi en direct · toujours au même endroit · ${Msg.map(l)} · ±${l.accuracy.toInt()} m · ${Msg.hm(now)}"
        Outbox.add(this, st.alertHook, text)
        if (origin == null) origin = l
        if (movedEnough) History.add(this, l, 't')
        lastSent = l
        lastSentAt = now
        refreshNotification()
    }

    private fun stopLive(announce: Boolean) {
        if (!st.live && !sosPending) return
        sosPending = false
        st.live = false
        if (announce) Outbox.add(this, st.alertHook, "⏹️ Suivi en direct arrêté · ${Msg.hm(System.currentTimeMillis())}")
        releaseWake()
        updatesEvery = 0L
        startUpdates(normalEvery())
        refreshNotification()
    }

    private fun sendOk() {
        stopLive(false)
        val now = System.currentTimeMillis()
        Outbox.add(this, st.alertHook, "✅ Je vais bien · fausse alerte ou situation réglée · ${Msg.hm(now)}")
        if (Perms.hasSms(this)) Sms.send(this, st.contactList(), "SOS Position: je vais bien, fausse alerte ou situation reglee (${Msg.hm(now)}).")
        refreshNotification()
    }

    private fun stopEverything() {
        st.running = false
        st.live = false
        sosPending = false
        try { lm.removeUpdates(listener) } catch (_: Exception) { }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- Réveil du processeur pendant l'alerte ----------
    private fun acquireWake(ms: Long) {
        try {
            if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sosposition:alerte")
            wake?.acquire(ms)
        } catch (_: Exception) { }
    }

    private fun releaseWake() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) { }
    }

    // ---------- Notification (discrète, visible sur l'écran verrouillé) ----------
    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL, "Localisation", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannel(ch)
    }

    private fun action(label: String, act: String, req: Int): Notification.Action {
        val pi = PendingIntent.getForegroundService(this, req, Intent(this, TrackerService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_mylocation), label, pi).build()
    }

    private fun buildNotification(status: String? = null): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val fix = lastFix
        val text = status ?: when {
            st.live -> "Suivi en direct actif" + (if (fix != null) " · dernière position ${Msg.hm(fix.time)}" else "")
            fix != null -> "Dernière position ${Msg.hm(fix.time)} · toutes les ${st.intervalMin} min"
            else -> "En attente du premier signal GPS…"
        }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Localisation active")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (st.live || sosPending) {
            b.addAction(action("Arrêter le suivi", ACTION_TRACK_STOP, 2))
            b.addAction(action("Je vais bien", ACTION_OK, 3))
        } else {
            b.addAction(action("Alerte", ACTION_SOS, 1))
        }
        return b.build()
    }

    private fun refreshNotification(status: String? = null) {
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(status)) } catch (_: Exception) { }
    }
}
