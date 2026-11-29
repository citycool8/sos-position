package fr.citycool.sosposition

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Écran unique, construit en code : état, bouton d'alerte, autorisations, réglages. */
class MainActivity : Activity() {

    private lateinit var st: Settings
    private lateinit var status: TextView
    private lateinit var permsBox: LinearLayout
    private lateinit var liveRow: LinearLayout
    private lateinit var toggleBtn: Button
    private lateinit var alertHook: EditText
    private lateinit var trackHook: EditText
    private lateinit var contacts: EditText
    private lateinit var name: EditText
    private lateinit var interval: EditText
    private lateinit var ping: CheckBox
    private val main = Handler(Looper.getMainLooper())

    private val bg = Color.parseColor("#0F0F10")
    private val card = Color.parseColor("#1C1C1F")
    private val txt = Color.parseColor("#F4F4F5")
    private val mut = Color.parseColor("#A1A1AA")
    private val ok = Color.parseColor("#4ADE80")
    private val warn = Color.parseColor("#FBBF24")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        st = Settings(this)
        window.statusBarColor = bg
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(40))
            setBackgroundColor(bg)
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); addView(root) }
        setContentView(scroll)

        root.addView(label("SOS Position · Android", 20f, txt, true))
        status = label("", 14f, mut, false).also { root.addView(it) }

        // Bouton d'alerte discret
        root.addView(button("Envoyer ma position", Color.parseColor("#1D1D21"), 64) {
            TrackerService.send(this, TrackerService.ACTION_SOS)
            toast("Alerte en cours : position, SMS et Discord")
            main.postDelayed({ refresh() }, 1500)
        })
        liveRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        liveRow.addView(button("Arrêter le suivi en direct", Color.parseColor("#27272A")) { TrackerService.send(this, TrackerService.ACTION_TRACK_STOP); main.postDelayed({ refresh() }, 800) })
        liveRow.addView(button("Envoyer « Je vais bien »", Color.parseColor("#27272A")) { TrackerService.send(this, TrackerService.ACTION_OK); toast("« Je vais bien » envoyé"); main.postDelayed({ refresh() }, 800) })
        root.addView(liveRow)

        toggleBtn = button("", Color.parseColor("#27272A")) {
            if (st.running) {
                TrackerService.send(this, TrackerService.ACTION_STOP)
                st.running = false
            } else {
                if (!Perms.hasLocation(this)) { toast("Autorise d'abord la position (étape 1)"); return@button }
                st.running = true
                TrackerService.send(this, TrackerService.ACTION_START)
            }
            main.postDelayed({ refresh() }, 800)
        }
        root.addView(toggleBtn)

        // Autorisations
        root.addView(section("Autorisations (à faire une fois)"))
        permsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(permsBox)

        // Réglages
        root.addView(section("Réglages"))
        alertHook = field(root, "Webhook Discord des alertes (#alertes)", st.alertHook, InputType.TYPE_TEXT_VARIATION_URI)
        trackHook = field(root, "Webhook du suivi permanent (#suivi, facultatif : sinon rien n'est envoyé toutes les 5 min)", st.trackHook, InputType.TYPE_TEXT_VARIATION_URI)
        contacts = field(root, "Numéros pour les SMS automatiques (séparés par des virgules, ex. +33612345678, +5521999999999)", st.contacts, InputType.TYPE_CLASS_PHONE)
        name = field(root, "Ton prénom (facultatif)", st.name, InputType.TYPE_CLASS_TEXT)
        interval = field(root, "Intervalle du suivi permanent (minutes)", st.intervalMin.toString(), InputType.TYPE_CLASS_NUMBER)
        ping = CheckBox(this).apply {
            text = "Mentionner @everyone dans les alertes"
            setTextColor(txt)
            isChecked = st.ping
        }
        root.addView(ping)
        root.addView(button("Enregistrer les réglages", Color.parseColor("#2563EB")) { save() })

        // Outils
        root.addView(section("Tests et historique"))
        root.addView(button("Tester Discord (message de test)", Color.parseColor("#5865F2")) { testDiscord() })
        root.addView(button("Tester les SMS (envoie « test » à tes contacts)", Color.parseColor("#27272A")) { testSms() })
        root.addView(button("Envoyer l'historique complet (GPX) sur Discord", Color.parseColor("#27272A")) { sendHistory() })
        root.addView(label("Astuce : ajoute le bouton « Alerte » dans les réglages rapides (glisse deux fois vers le bas > ✎ > fais glisser « Alerte »). Il marche téléphone verrouillé, comme le bouton « Alerte » de la notification.", 13f, mut, false))
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val running = st.running
        val pts = History.all(this)
        val last = st.lastFixAt
        val lines = mutableListOf<String>()
        lines += if (running) "✓ Suivi permanent actif, toutes les ${st.intervalMin} min, même téléphone verrouillé" else "✗ Suivi permanent arrêté"
        if (st.live) lines += "● Suivi en direct après alerte en cours"
        lines += if (last > 0) "Dernier signal GPS : ${Msg.time(last)}" else "Aucun signal GPS reçu pour l'instant"
        lines += "Historique : ${pts.size} position(s) · ${Outbox.size(this)} message(s) en attente de réseau"
        lines += if (st.alertHook.isNotEmpty()) "✓ Salon des alertes configuré" else "! Aucun webhook d'alerte"
        lines += if (st.contactList().isNotEmpty()) "✓ ${st.contactList().size} contact(s) SMS" else "! Aucun contact SMS"
        status.text = lines.joinToString("\n")
        liveRow.visibility = if (st.live) View.VISIBLE else View.GONE
        toggleBtn.text = if (running) "Arrêter le suivi permanent" else "Démarrer le suivi permanent"
        renderPerms()
    }

    private fun renderPerms() {
        permsBox.removeAllViews()
        fun row(done: Boolean, title: String, action: () -> Unit) {
            permsBox.addView(button((if (done) "✓ " else "○ ") + title, if (done) Color.parseColor("#14361F") else Color.parseColor("#3F2A05")) { if (!done) action() })
        }
        row(Perms.hasPrecise(this), "1. Position précise") {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
        row(Perms.hasBackground(this), "2. Position « Toujours autoriser » (téléphone verrouillé)") {
            if (!Perms.hasLocation(this)) { toast("Fais d'abord l'étape 1"); return@row }
            toast("Choisis « Toujours autoriser »")
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
        }
        row(Perms.hasNotif(this), "3. Notifications") {
            if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        }
        row(Perms.hasSms(this), "4. Envoi de SMS automatiques") {
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 4)
        }
        row(Perms.batteryFree(this), "5. Batterie : ne pas restreindre l'appli") {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
        permsBox.addView(label("Samsung : Paramètres > Batterie > Limites d'utilisation en arrière-plan > Applications jamais en veille > ajoute SOS Position. Sinon Samsung peut couper le suivi.", 13f, mut, false))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && !Perms.hasBackground(this)) {
            // Android envoie parfois directement vers les réglages : on ouvre la fiche de l'appli
            toast("Dans Autorisations > Position, choisis « Toujours autoriser »")
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        refresh()
    }

    private fun save() {
        val a = alertHook.text.toString().trim()
        val t = trackHook.text.toString().trim()
        if (!Settings.validHook(a) || !Settings.validHook(t)) {
            toast("URL de webhook invalide : elle doit commencer par https://discord.com/api/webhooks/")
            return
        }
        st.alertHook = a
        st.trackHook = t
        st.contacts = contacts.text.toString()
        st.name = name.text.toString()
        st.intervalMin = interval.text.toString().toIntOrNull() ?: 5
        st.ping = ping.isChecked
        interval.setText(st.intervalMin.toString())
        if (st.running) TrackerService.send(this, TrackerService.ACTION_START)
        toast("Réglages enregistrés")
        refresh()
    }

    private fun testDiscord() {
        save()
        if (st.alertHook.isEmpty()) { toast("Renseigne d'abord le webhook des alertes"); return }
        Outbox.add(this, st.alertHook, "✅ Test SOS Position (Android) : ce salon reçoit bien les alertes (pas une urgence).")
        if (st.trackHook.isNotEmpty()) Outbox.add(this, st.trackHook, "✅ Test SOS Position (Android) : ce salon reçoit bien le suivi permanent.")
        toast("Message de test envoyé : vérifie Discord")
        main.postDelayed({ refresh() }, 3000)
    }

    private fun testSms() {
        save()
        if (!Perms.hasSms(this)) { toast("Autorise d'abord les SMS (étape 4)"); return }
        val n = Sms.send(this, st.contactList(), "Test SOS Position: ceci est un test, pas une urgence.")
        toast(if (n > 0) "SMS de test envoyé à $n contact(s)" else "Aucun contact valide")
    }

    private fun sendHistory() {
        save()
        val hook = st.trackHook.ifEmpty { st.alertHook }
        val pts = History.all(this)
        if (hook.isEmpty() || pts.isEmpty()) { toast("Pas de webhook ou historique vide"); return }
        val a = pts.first()
        val z = pts.last()
        val text = "🗺️ Historique complet (Android) : ${pts.size} positions du ${Msg.time(a.t)} au ${Msg.time(z.t)} (≈ ${String.format(java.util.Locale.US, "%.1f", History.km(pts))} km)\nDernière position : ${Msg.map(z.lat, z.lon)} (±${z.acc} m)"
        Outbox.sendFile(this, hook, text, History.gpx(pts).toByteArray(), "historique-android-${Msg.day()}.gpx", "application/gpx+xml") { okSent ->
            main.post { toast(if (okSent) "Historique envoyé" else "Échec de l'envoi (réseau ?)") }
        }
    }

    // ---------- Petits outils d'interface ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun section(t: String) = label(t, 16f, txt, true).apply { setPadding(0, dp(22), 0, dp(4)) }

    private fun button(t: String, color: Int, heightDp: Int = 52, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 16f
        setTextColor(txt)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(color) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun field(root: LinearLayout, hint: String, value: String, type: Int): EditText {
        root.addView(label(hint, 13f, mut, false))
        val e = EditText(this).apply {
            setText(value)
            inputType = type
            setTextColor(txt)
            setHintTextColor(mut)
            textSize = 15f
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(card) }
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(e)
        return e
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
