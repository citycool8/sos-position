package fr.citycool.sosposition

import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/** Réglages enregistrés uniquement sur le téléphone. */
class Settings(ctx: Context) {
    private val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("sos", Context.MODE_PRIVATE)

    var alertHook: String
        get() = p.getString("alertHook", "") ?: ""
        set(v) = p.edit().putString("alertHook", v.trim()).apply()
    var trackHook: String
        get() = p.getString("trackHook", "") ?: ""
        set(v) = p.edit().putString("trackHook", v.trim()).apply()
    var contacts: String
        get() = p.getString("contacts", "") ?: ""
        set(v) = p.edit().putString("contacts", v.trim()).apply()
    var name: String
        get() = p.getString("name", "") ?: ""
        set(v) = p.edit().putString("name", v.trim()).apply()
    var intervalMin: Int
        get() = p.getInt("intervalMin", 5)
        set(v) = p.edit().putInt("intervalMin", v.coerceIn(1, 60)).apply()
    var ping: Boolean
        get() = p.getBoolean("ping", true)
        set(v) = p.edit().putBoolean("ping", v).apply()
    var running: Boolean
        get() = p.getBoolean("running", false)
        set(v) = p.edit().putBoolean("running", v).apply()
    var live: Boolean
        get() = p.getBoolean("live", false)
        set(v) = p.edit().putBoolean("live", v).apply()
    var lastFixAt: Long
        get() = p.getLong("lastFixAt", 0L)
        set(v) = p.edit().putLong("lastFixAt", v).apply()

    fun contactList(): List<String> =
        contacts.split(',', ';', '\n').map { it.filter { c -> c.isDigit() || c == '+' } }.filter { it.length >= 8 }

    companion object {
        val HOOK_RE = Regex("""^https://(?:(?:canary|ptb)\.)?discord(?:app)?\.com/api/webhooks/\d+/[\w-]+$""")
        fun validHook(u: String) = u.isEmpty() || HOOK_RE.matches(u.trim())
    }
}

/** Mise en forme des messages. */
object Msg {
    private val fr = Locale.FRANCE
    fun time(ts: Long): String = SimpleDateFormat("dd/MM HH:mm", fr).format(Date(ts))
    fun hm(ts: Long): String = SimpleDateFormat("HH:mm", fr).format(Date(ts))
    fun iso(ts: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ts))
    fun day(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    fun coord(v: Double): String = String.format(Locale.US, "%.5f", v)
    fun map(l: Location): String = "https://maps.google.com/?q=${coord(l.latitude)},${coord(l.longitude)}"
    fun map(lat: Double, lon: Double): String = "https://maps.google.com/?q=${coord(lat)},${coord(lon)}"
    fun dist(m: Float): String = if (m < 1000) "${m.toInt()} m" else String.format(Locale.US, "%.1f km", m / 1000f)

    fun battery(ctx: Context): Int? = try {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    } catch (e: Exception) { null }

    /** Retire accents et caractères spéciaux : un SMS reste en 1 seul message (alphabet GSM). */
    fun ascii(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("[^\\x20-\\x7e]"), "")
}

/** Envoi vers un webhook Discord (texte et fichier joint facultatif). Renvoie le code HTTP, -1 si pas de réseau. */
object Discord {
    fun post(url: String, content: String, ping: Boolean = false, file: ByteArray? = null, fileName: String? = null, mime: String = "application/octet-stream"): Int {
        val boundary = "----sosposition" + System.nanoTime()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15000
            readTimeout = if (file != null) 90000 else 20000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        val mentions = JSONArray()
        if (ping) mentions.put("everyone")
        val payload = JSONObject()
            .put("content", (if (ping) "@everyone\n" else "") + content)
            .put("username", "SOS Position (Android)")
            .put("allowed_mentions", JSONObject().put("parse", mentions))
        if (file != null) payload.put("attachments", JSONArray().put(JSONObject().put("id", 0).put("filename", fileName)))
        try {
            conn.outputStream.use { out ->
                fun w(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
                w("--$boundary\r\nContent-Disposition: form-data; name=\"payload_json\"\r\nContent-Type: application/json\r\n\r\n")
                w(payload.toString())
                w("\r\n")
                if (file != null) {
                    w("--$boundary\r\nContent-Disposition: form-data; name=\"files[0]\"; filename=\"$fileName\"\r\nContent-Type: $mime\r\n\r\n")
                    out.write(file)
                    w("\r\n")
                }
                w("--$boundary--\r\n")
            }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}

/** File d'attente des messages texte : sauvegardée, renvoyée dès que le réseau revient. */
object Outbox {
    private const val KEY = "outbox"
    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("sos", Context.MODE_PRIVATE)
    private fun load(ctx: Context): JSONArray = try { JSONArray(prefs(ctx).getString(KEY, "[]")) } catch (e: Exception) { JSONArray() }
    private fun save(ctx: Context, a: JSONArray) = prefs(ctx).edit().putString(KEY, a.toString()).apply()

    fun size(ctx: Context): Int = synchronized(lock) { load(ctx).length() }

    fun add(ctx: Context, url: String, content: String, ping: Boolean = false) {
        if (url.isBlank()) return
        synchronized(lock) {
            val a = load(ctx)
            a.put(JSONObject().put("url", url).put("content", content).put("ping", ping))
            while (a.length() > 500) a.remove(0)
            save(ctx, a)
        }
        flush(ctx)
    }

    fun flush(ctx: Context) {
        val app = ctx.applicationContext
        exec.execute { flushNow(app) }
    }

    private fun flushNow(ctx: Context) {
        while (true) {
            val item = synchronized(lock) { load(ctx).optJSONObject(0) } ?: return
            val code = try { Discord.post(item.getString("url"), item.getString("content"), item.optBoolean("ping")) } catch (e: Exception) { -1 }
            val done = code in 200..299 || code == 400 || code == 401 || code == 404
            if (!done) return // pas de réseau ou Discord indisponible : nouvel essai plus tard
            synchronized(lock) {
                val a = load(ctx)
                if (a.length() > 0) a.remove(0)
                save(ctx, a)
            }
        }
    }

    /** Envoi d'un fichier (non sauvegardé dans la file). */
    fun sendFile(ctx: Context, url: String, content: String, bytes: ByteArray, name: String, mime: String, done: (Boolean) -> Unit = {}) {
        if (url.isBlank()) return done(false)
        exec.execute {
            val code = try { Discord.post(url, content, false, bytes, name, mime) } catch (e: Exception) { -1 }
            done(code in 200..299)
        }
    }
}

/** Historique des positions, dans un fichier sur le téléphone. Ligne : horodatage;lat;lon;précision;source */
object History {
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "history.csv")

    fun add(ctx: Context, l: Location, src: Char) {
        val line = "${l.time};${Msg.coord(l.latitude)};${Msg.coord(l.longitude)};${l.accuracy.toInt()};$src\n"
        synchronized(this) { file(ctx).appendText(line) }
    }

    data class Pt(val t: Long, val lat: Double, val lon: Double, val acc: Int, val src: Char)

    fun all(ctx: Context): List<Pt> = synchronized(this) {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        f.readLines().mapNotNull { ln ->
            val p = ln.split(';')
            if (p.size < 5) null else try { Pt(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toInt(), p[4].firstOrNull() ?: 'p') } catch (e: Exception) { null }
        }
    }

    fun gpx(pts: List<Pt>): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"SOS Position Android\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        pts.filter { it.src == 's' }.forEach { sb.append("<wpt lat=\"${it.lat}\" lon=\"${it.lon}\"><time>${Msg.iso(it.t)}</time><name>SOS</name></wpt>\n") }
        sb.append("<trk><name>Historique SOS Position</name><trkseg>\n")
        pts.forEach { sb.append("<trkpt lat=\"${it.lat}\" lon=\"${it.lon}\"><time>${Msg.iso(it.t)}</time><desc>±${it.acc} m</desc></trkpt>\n") }
        sb.append("</trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }

    fun km(pts: List<Pt>): Float {
        var d = 0f
        val r = FloatArray(1)
        for (i in 1 until pts.size) {
            Location.distanceBetween(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon, r)
            d += r[0]
        }
        return d / 1000f
    }
}

/** SMS automatiques (sans confirmation). */
object Sms {
    fun send(ctx: Context, numbers: List<String>, text: String): Int {
        if (numbers.isEmpty()) return 0
        val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
        var ok = 0
        for (n in numbers) {
            try {
                val parts = sm.divideMessage(text)
                sm.sendMultipartTextMessage(n, null, parts, null, null)
                ok++
            } catch (e: Exception) { /* numéro invalide ou pas de réseau mobile */ }
        }
        return ok
    }
}
