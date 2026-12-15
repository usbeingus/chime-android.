package app.chime.alerts

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.provider.Telephony
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Sends the SMS text to the Chime hook link. Returns the HTTP status, or -1 if the request failed.
fun postToChime(link: String, message: String): Int = try {
    val c = URL(link).openConnection() as HttpURLConnection
    c.requestMethod = "POST"
    c.doOutput = true
    c.connectTimeout = 60000
    c.readTimeout = 60000
    c.setRequestProperty("Content-Type", "application/json")
    c.outputStream.use { it.write(JSONObject().put("message", message).toString().toByteArray()) }
    val code = c.responseCode
    c.disconnect()
    code
} catch (e: Exception) { -1 }

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val hook = ctx.getSharedPreferences("chime", Context.MODE_PRIVATE).getString("hook", "") ?: ""
        if (!hook.startsWith("https://")) return
        val text = Telephony.Sms.Intents.getMessagesFromIntent(intent).joinToString("") { it.messageBody ?: "" }
        // Only credit alerts leave the phone. OTPs and personal texts are never sent.
        if (!text.contains("credited", ignoreCase = true)) return
        val extras = PersistableBundle().apply { putString("m", text) }
        val job = JobInfo.Builder((System.nanoTime() % 100000).toInt(), ComponentName(ctx, PostJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_LINEAR)
            .setExtras(extras)
            .build()
        (ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).schedule(job)
    }
}

class PostJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        val hook = getSharedPreferences("chime", MODE_PRIVATE).getString("hook", "") ?: ""
        val msg = p.extras.getString("m") ?: ""
        Thread {
            val code = postToChime(hook, msg)
            // Retry later only if the network failed or the server had a problem.
            jobFinished(p, code == -1 || code >= 500)
        }.start()
        return true
    }
    override fun onStopJob(p: JobParameters): Boolean = true
}

class MainActivity : Activity() {
    private lateinit var sp: SharedPreferences
    private lateinit var web: WebView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var permBtn: Button
    private lateinit var settingsBtn: Button
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val smsOk get() = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun refresh() {
        status.text = if (smsOk) "SMS access is on. Chime forwards credit alerts only."
        else "SMS access is off. Chime can't see your payments until you allow it."
        permBtn.visibility = if (smsOk) View.GONE else View.VISIBLE
    }

    private fun showPanel(show: Boolean) {
        scroll.visibility = if (show) View.VISIBLE else View.GONE
        web.visibility = if (show) View.GONE else View.VISIBLE
        settingsBtn.text = if (show) "Back to dashboard" else "Settings"
    }

    private fun openDashboard() {
        val d = sp.getString("dash", "") ?: ""
        if (d.startsWith("https://")) { web.loadUrl(d); showPanel(false) }
    }

    // Plain explanation first, then the system permission box where the user taps Allow.
    private fun askSms() {
        if (smsOk) return
        AlertDialog.Builder(this)
            .setTitle("Allow SMS access?")
            .setMessage("Chime reads incoming text messages to spot payment alerts. Only messages containing the word “credited” are sent to your Chime dashboard. Every other message stays on your phone.")
            .setPositiveButton("Continue") { _, _ -> requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 1) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun setupNetwork(server: String, name: String) {
        info.text = "Creating your dashboard. The free server can take up to a minute to wake up…"
        Thread {
            try {
                val base = server.trim().trimEnd('/')
                val c = URL("$base/api/creators").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 60000; c.readTimeout = 60000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(JSONObject().put("name", name).toString().toByteArray()) }
                if (c.responseCode != 201) throw Exception("The server said " + c.responseCode)
                val view = JSONObject(c.inputStream.bufferedReader().readText()).getString("view")
                val m = URL("$base/api/me/$view").openConnection() as HttpURLConnection
                m.connectTimeout = 60000; m.readTimeout = 60000
                val key = JSONObject(m.inputStream.bufferedReader().readText()).getString("key")
                sp.edit().putString("server", base).putString("hook", "$base/hook/$key").putString("dash", "$base/c/$view").apply()
                runOnUiThread { info.text = ""; openDashboard(); refresh(); askSms() }
            } catch (e: Exception) {
                runOnUiThread { info.text = "Could not set up: " + (e.message ?: "no connection") + ". Check the server address and your internet." }
            }
        }.start()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        sp = getSharedPreferences("chime", MODE_PRIVATE)
        val navy = 0xFF10233F.toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsBtn = Button(this).apply { text = "Settings" }
        val browser = Button(this).apply { text = "Open in browser" }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(settingsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(browser, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(24)) }
        fun label(t: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; setTextColor(navy); setPadding(0, dp(10), 0, dp(4))
            if (bold) setTypeface(null, Typeface.BOLD)
        }
        val server = EditText(this).apply { hint = "Server address"; setText(sp.getString("server", "https://forcreators-1xf6.onrender.com")); setSingleLine() }
        val name = EditText(this).apply { hint = "Your name or channel"; setSingleLine() }
        val create = Button(this).apply { text = "Create my dashboard" }
        info = TextView(this).apply { setPadding(0, dp(8), 0, 0) }
        val hook = EditText(this).apply { hint = "Private hook link (has /hook/ in it)"; setText(sp.getString("hook", "")); setSingleLine() }
        val dash = EditText(this).apply { hint = "Dashboard link (has /c/ in it)"; setText(sp.getString("dash", "")); setSingleLine() }
        val saveLinks = Button(this).apply { text = "Save links" }
        status = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        permBtn = Button(this).apply { text = "Allow SMS access" }

        panel.addView(label("Chime", 24f, true))
        panel.addView(label("Get an alert the moment a supporter pays you. Chime reads your bank’s “credited” text messages and shows them on your dashboard and stream."))
        panel.addView(label("1. Set up", 17f, true))
        panel.addView(server); panel.addView(name); panel.addView(create); panel.addView(info)
        panel.addView(label("Already have a dashboard? Paste its links here instead."))
        panel.addView(hook); panel.addView(dash); panel.addView(saveLinks)
        panel.addView(label("2. Allow SMS", 17f, true))
        panel.addView(status); panel.addView(permBtn)
        scroll = ScrollView(this).apply { addView(panel) }

        web = WebView(this)
        web.webViewClient = WebViewClient()
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        // Lets the dashboard's QR image picker open your gallery.
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null)
                chooser = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
                startActivityForResult(i, 2)
                return true
            }
        }

        root.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        create.setOnClickListener {
            val s = server.text.toString().trim(); val n = name.text.toString().trim()
            if (!s.startsWith("https://")) { info.text = "The server address must start with https://"; return@setOnClickListener }
            if (n.isEmpty()) { info.text = "Enter your name or channel."; return@setOnClickListener }
            setupNetwork(s, n)
        }
        saveLinks.setOnClickListener {
            val h = hook.text.toString().trim(); val d = dash.text.toString().trim()
            if (!h.startsWith("https://") || !h.contains("/hook/") || !d.startsWith("https://")) {
                info.text = "Check the links. They must start with https:// and the hook link must contain /hook/."
                return@setOnClickListener
            }
            sp.edit().putString("hook", h).putString("dash", d).apply()
            info.text = ""; openDashboard(); refresh(); askSms()
        }
        permBtn.setOnClickListener { askSms() }
        settingsBtn.setOnClickListener { showPanel(scroll.visibility != View.VISIBLE) }
        browser.setOnClickListener {
            val d = sp.getString("dash", "") ?: ""
            if (d.startsWith("https://")) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(d)))
        }

        if ((sp.getString("dash", "") ?: "").startsWith("https://")) openDashboard() else showPanel(true)
        refresh()
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == 2) {
            val u = data?.data
            chooser?.onReceiveValue(if (res == RESULT_OK && u != null) arrayOf(u) else null)
            chooser = null
        } else super.onActivityResult(req, res, data)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        refresh()
        if (!smsOk) {
            AlertDialog.Builder(this)
                .setTitle("SMS access is off")
                .setMessage("Chime can't spot payments without it. Open the app settings and allow SMS. On Android 13 or newer, first tap the three dots there and choose “Allow restricted settings”.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    override fun onBackPressed() {
        if (web.visibility == View.VISIBLE && web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
