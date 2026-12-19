package app.chime.alerts
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.text.InputType
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.Gravity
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
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

val NAVY = 0xFF10233F.toInt()
val YELLOW = 0xFFF2B705.toInt()

// Sends the SMS text to the Chime hook link. Returns the HTTP status and the server's reply, or -1 if it failed.
fun postToChime(link: String, message: String, source: String = "sms"): Pair<Int, String> = try {
    val c = URL(link).openConnection() as HttpURLConnection
    c.requestMethod = "POST"
    c.doOutput = true
    c.connectTimeout = 60000
    c.readTimeout = 60000
    c.setRequestProperty("Content-Type", "application/json")
    c.outputStream.use { it.write(JSONObject().put("message", message).put("source", source).toString().toByteArray()) }
    val code = c.responseCode
    val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
    c.disconnect()
    Pair(code, txt)
} catch (e: Exception) { Pair(-1, "") }

// Finds the account digits a bank SMS mentions, such as "A/c XX1234".
fun acct4(s: String): String? {
    val a = Regex("(?:a/c|acc(?:oun)?t)\\.?\\s*(?:no\\.?)?\\s*(?:ending(?: with)?)?\\s*[:\\-]?\\s*[x*]*\\s*(\\d{3,4})(?!\\d)", RegexOption.IGNORE_CASE).find(s)
    if (a != null) return a.groupValues[1]
    return Regex("[x*]{2,}\\s*(\\d{4})(?!\\d)", RegexOption.IGNORE_CASE).find(s)?.groupValues?.get(1)
}

// Keeps a count and the last reason only (never the message text), so the settings screen can show whether SMS reading works.
fun noteSms(sp: SharedPreferences, reason: String) {
    sp.edit().putInt("s_seen", sp.getInt("s_seen", 0) + 1).putString("s_last", reason).apply()
}

fun notifyPayment(ctx: Context, title: String, text: String) {
    if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("pay", "Payments", NotificationManager.IMPORTANCE_HIGH))
    val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, "pay") else Notification.Builder(ctx)
    nm.notify((System.nanoTime() % 100000).toInt(), b.setSmallIcon(R.drawable.icon).setContentTitle(title).setContentText(text).setAutoCancel(true).build())
}

// Saves the last error so the settings screen can show it instead of the app crashing.
fun fail(sp: SharedPreferences, e: Throwable) {
    try { sp.edit().putString("err", e.toString().take(200)).apply() } catch (x: Throwable) { }
}

// Asks Android to send the payment to the server. Runs right away when the phone allows it, and retries if the server is asleep.
fun scheduleSend(ctx: Context, extras: PersistableBundle) {
    val sched = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    val id = (System.nanoTime() % 100000).toInt()
    fun build(fast: Boolean): JobInfo {
        val b = JobInfo.Builder(id, ComponentName(ctx, PostJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_LINEAR)
            .setExtras(extras)
        if (fast && Build.VERSION.SDK_INT >= 30) b.setExpedited(true)
        return b.build()
    }
    try { sched.schedule(build(true)) } catch (e: Throwable) {
        try { sched.schedule(build(false)) } catch (e2: Throwable) {
            // Last resort: send it directly in the background.
            val sp = ctx.getSharedPreferences("chime", Context.MODE_PRIVATE)
            fail(sp, e2)
            val hook = sp.getString("hook", "") ?: ""
            Thread { postToChime(hook, extras.getString("m") ?: "", extras.getString("s") ?: "sms") }.start()
        }
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val sp = ctx.getSharedPreferences("chime", Context.MODE_PRIVATE)
        try {
            if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
            val hook = sp.getString("hook", "") ?: ""
            if (!hook.startsWith("https://")) { noteSms(sp, "ignored, no dashboard set up"); return }
            val text = Telephony.Sms.Intents.getMessagesFromIntent(intent).joinToString("") { it.messageBody ?: "" }
            // Only credit alerts leave the phone. OTPs and personal texts are never sent.
            if (!text.contains("credited", ignoreCase = true)) { noteSms(sp, "ignored, no word credited"); return }
            // If you named your receiving account, credits to another account stay on the phone too.
            val mine = (sp.getString("acct", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val seen = acct4(text)
            if (mine.isNotEmpty() && seen != null && mine.none { it.endsWith(seen) || seen.endsWith(it) }) { noteSms(sp, "ignored, other account"); return }
            scheduleSend(ctx, PersistableBundle().apply { putString("m", text) })
            noteSms(sp, "sent to Chime")
        } catch (e: Throwable) { fail(sp, e) }
    }
}

// Reads payment notifications from apps that send no bank SMS (for example a prepaid card app).
class PayListener : NotificationListenerService() {
    // Keeps a count and the last reason only (never the notification text).
    private fun note(sp: SharedPreferences, pkg: String, reason: String) {
        sp.edit().putInt("n_seen", sp.getInt("n_seen", 0) + 1).putString("n_last", "$pkg: $reason").apply()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val sp = getSharedPreferences("chime", MODE_PRIVATE)
        try {
            if (sbn.packageName == packageName) return
            val pkg = sbn.packageName
            val hook = sp.getString("hook", "") ?: ""
            if (!hook.startsWith("https://")) { note(sp, pkg, "ignored, no dashboard set up"); return }
            val e = sbn.notification.extras
            val text = listOfNotNull(e.getCharSequence(Notification.EXTRA_TITLE), e.getCharSequence(Notification.EXTRA_TEXT), e.getCharSequence(Notification.EXTRA_BIG_TEXT))
                .joinToString(" ").trim()
            val ic = RegexOption.IGNORE_CASE
            if (!Regex("(₹|rs\\.?|inr)\\s*[\\d,]+", ic).containsMatchIn(text)) { note(sp, pkg, "ignored, no amount"); return }
            if (Regex("debited|paid to|sent to|you paid|withdrawn|failed|declined|requested|refund", ic).containsMatchIn(text)) { note(sp, pkg, "ignored, looks like money going out"); return }
            val credit = Regex("credited|received|deposited|paid you|sent you|added to (your )?(wallet|account|balance|card)|money in", ic)
            if (!credit.containsMatchIn(text)) { note(sp, pkg, "ignored, no payment word"); return }
            val mine = (sp.getString("acct", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val seen = acct4(text)
            if (mine.isNotEmpty() && seen != null && mine.none { it.endsWith(seen) || seen.endsWith(it) }) { note(sp, pkg, "ignored, other account"); return }
            // The server looks for the word credited or received, so add one if the app used different words.
            val msg = if (Regex("credited|received", ic).containsMatchIn(text)) text else "$text received"
            scheduleSend(this, PersistableBundle().apply { putString("m", msg); putString("s", "notification") })
            note(sp, pkg, "sent to Chime")
        } catch (e: Throwable) { fail(sp, e) }
    }
}

class PostJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        val sp = getSharedPreferences("chime", MODE_PRIVATE)
        return try {
            val hook = sp.getString("hook", "") ?: ""
            val msg = p.extras.getString("m") ?: ""
            val src = p.extras.getString("s") ?: "sms"
            Thread {
                var retry = false
                try {
                    val (code, body) = postToChime(hook, msg, src)
                    // A payment app's own notification already told you, so only SMS payments get a Chime notification.
                    if (code in 200..299 && src == "sms") {
                        try {
                            val j = JSONObject(body)
                            if (j.optBoolean("ok")) notifyPayment(this, "Payment received", "₹" + j.optDouble("amt").toLong() + " from " + j.optString("name"))
                        } catch (e: Throwable) { fail(sp, e) }
                    }
                    // Retry later only if the network failed or the server had a problem.
                    retry = code == -1 || code >= 500
                } catch (e: Throwable) { fail(sp, e) }
                jobFinished(p, retry)
            }.start()
            true
        } catch (e: Throwable) { fail(sp, e); false }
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
    private lateinit var notifStatus: TextView
    private lateinit var settingsBtn: Button
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val smsOk get() = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun style(b: Button, bg: Int, fg: Int) {
        b.background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(10).toFloat() }
        b.setTextColor(fg); b.isAllCaps = false; b.setTypeface(null, Typeface.BOLD)
    }

    private fun refresh() {
        val sn = sp.getInt("s_seen", 0)
        status.text = (if (smsOk) "SMS access is on. Chime forwards credit alerts only."
        else "SMS access is off. Chime can't see your payments until you allow it.") +
            "\nMessages seen so far: $sn" + (if (sn > 0) "\nLast one: " + (sp.getString("s_last", "") ?: "") else "\nNothing yet. If this stays at 0 after you get an SMS, Android isn't passing messages to Chime.") +
            (if ((sp.getString("err", "") ?: "").isNotEmpty()) "\nLast error: " + sp.getString("err", "") else "")
        permBtn.visibility = if (smsOk) View.GONE else View.VISIBLE
        val on = (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
        val seenN = sp.getInt("n_seen", 0)
        notifStatus.text = (if (on) "Notification access is on. Chime reads payment notifications." else "Notification access is off. Tap the button below and switch Chime on.") +
            "\nNotifications seen so far: $seenN" + (if (seenN > 0) "\nLast one: " + (sp.getString("n_last", "") ?: "") else if (on) "\nNothing yet. If this stays at 0, switch Chime off and on again in the access list." else "")
    }

    private fun showPanel(show: Boolean) {
        scroll.visibility = if (show) View.VISIBLE else View.GONE
        web.visibility = if (show) View.GONE else View.VISIBLE
        settingsBtn.text = if (show) "Dashboard" else "Settings"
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
            .setMessage("Chime reads incoming text messages to spot payment alerts. Only messages containing the word “credited” are sent to your Chime dashboard. Every other message stays on your phone.\n\nIt will also ask to send you a notification when a payment arrives.")
            .setPositiveButton("Continue") { _, _ ->
                val want = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.POST_NOTIFICATIONS)
                else arrayOf(Manifest.permission.RECEIVE_SMS)
                requestPermissions(want, 1)
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun digits(s: String) = s.split(",", " ").map { it.trim() }.filter { Regex("\\d{4}").matches(it) }.distinct().take(5)

    // Tells the server which account(s) receive payments, so credits to other accounts are ignored there as well.
    private fun pushAccounts() {
        val view = (sp.getString("dash", "") ?: "").trimEnd('/').substringAfterLast('/')
        val base = (sp.getString("dash", "") ?: "").substringBefore("/c/")
        val list = (sp.getString("acct", "") ?: "").split(",").filter { it.isNotEmpty() }
        if (list.isEmpty() || view.isEmpty() || !base.startsWith("https://")) return
        Thread {
            try {
                val c = URL("$base/api/accounts/$view").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 60000; c.readTimeout = 60000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(JSONObject().put("accounts", JSONArray(list)).toString().toByteArray()) }
                c.responseCode; c.disconnect()
            } catch (e: Exception) { }
        }.start()
    }

    // Signs up or logs in, then saves the dashboard and hook links the server returns.
    private fun auth(server: String, path: String, body: JSONObject) {
        info.text = "Please wait. The free server can take up to a minute to wake up…"
        Thread {
            try {
                val base = server.trim().trimEnd('/')
                val c = URL("$base$path").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 60000; c.readTimeout = 60000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                if (code !in 200..299) throw Exception(try { JSONObject(txt).getString("error") } catch (e: Exception) { "The server said $code" })
                val j = JSONObject(txt)
                if (!j.has("key")) throw Exception(j.optString("message", "Check your email, then log in."))
                sp.edit().putString("server", base).putString("hook", "$base/hook/" + j.getString("key")).putString("dash", "$base/c/" + j.getString("view")).apply()
                pushAccounts()
                runOnUiThread { info.text = ""; openDashboard(); refresh(); askSms() }
            } catch (e: Exception) {
                runOnUiThread { info.text = e.message ?: "Could not connect. Check the server address and your internet." }
            }
        }.start()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        sp = getSharedPreferences("chime", MODE_PRIVATE)
        window.statusBarColor = NAVY
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top bar
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(NAVY); setPadding(dp(16), dp(8), dp(8), dp(8)) }
        val title = TextView(this).apply { text = "Chime"; textSize = 20f; setTextColor(0xFFFFFFFF.toInt()); setTypeface(null, Typeface.BOLD) }
        val browser = Button(this).apply { text = "Browser"; background = null; setTextColor(YELLOW); isAllCaps = false }
        settingsBtn = Button(this).apply { text = "Settings"; background = null; setTextColor(YELLOW); isAllCaps = false }
        top.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(browser, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        top.addView(settingsBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        // Settings panel
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(28)) }
        fun label(t: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; setTextColor(NAVY); setPadding(0, dp(14), 0, dp(4))
            if (bold) setTypeface(null, Typeface.BOLD)
        }
        val server = EditText(this).apply { hint = "Server address"; setText(sp.getString("server", "https://forcreators-1xf6.onrender.com")); setSingleLine() }
        val name = EditText(this).apply { hint = "Your name or channel (new accounts only)"; setSingleLine() }
        val email = EditText(this).apply { hint = "Email"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val pass = EditText(this).apply { hint = "Password (8 or more characters)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val login = Button(this).apply { text = "Log in" }
        val acct = EditText(this).apply { hint = "Last 4 digits, e.g. 1234"; setText(sp.getString("acct", "")); setSingleLine() }
        val create = Button(this).apply { text = "Create account" }
        info = TextView(this).apply { setPadding(0, dp(8), 0, 0); setTextColor(NAVY) }
        val hook = EditText(this).apply { hint = "Private hook link (has /hook/ in it)"; setText(sp.getString("hook", "")); setSingleLine() }
        val dash = EditText(this).apply { hint = "Dashboard link (has /c/ in it)"; setText(sp.getString("dash", "")); setSingleLine() }
        val saveLinks = Button(this).apply { text = "Save links" }
        status = TextView(this).apply { setPadding(0, dp(4), 0, dp(8)); setTextColor(NAVY) }
        permBtn = Button(this).apply { text = "Allow SMS access" }
        notifStatus = TextView(this).apply { setPadding(0, dp(4), 0, dp(8)); setTextColor(NAVY) }
        val notifBtn = Button(this).apply { text = "Allow notification access" }
        style(notifBtn, 0xFFDDE3EC.toInt(), NAVY)
        style(create, NAVY, 0xFFFFFFFF.toInt()); style(login, 0xFFDDE3EC.toInt(), NAVY); style(saveLinks, 0xFFDDE3EC.toInt(), NAVY); style(permBtn, YELLOW, NAVY)

        panel.addView(label("Get an alert the moment a supporter pays you", 22f, true))
        panel.addView(label("Chime reads your bank’s “credited” text messages and shows each one on your dashboard and your stream."))
        panel.addView(label("1. Set up", 17f, true))
        panel.addView(server); panel.addView(name); panel.addView(email); panel.addView(pass)
        panel.addView(label("Account that receives your payments (last 4 digits). Credits to any other account are ignored. Separate several with commas."))
        panel.addView(acct); panel.addView(create); panel.addView(login); panel.addView(info)
        panel.addView(label("Already have a dashboard? Paste its links instead."))
        panel.addView(hook); panel.addView(dash); panel.addView(saveLinks)
        panel.addView(label("2. Allow SMS", 17f, true))
        panel.addView(status); panel.addView(permBtn)
        panel.addView(label("3. Payment app notifications (optional)", 17f, true))
        panel.addView(label("Some payment apps, like a prepaid card app, send only a notification and no SMS. Allow notification access so Chime can read them. Only notifications that say money was credited or received, with an amount, are sent. Everything else is ignored."))
        panel.addView(notifStatus); panel.addView(notifBtn)
        scroll = ScrollView(this).apply { addView(panel); setBackgroundColor(0xFFEEF2F7.toInt()) }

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

        fun go(path: String, signup: Boolean) {
            val sv = server.text.toString().trim(); val n = name.text.toString().trim()
            val em = email.text.toString().trim(); val pw = pass.text.toString()
            if (!sv.startsWith("https://")) { info.text = "The server address must start with https://"; return }
            if (em.isEmpty() || pw.isEmpty()) { info.text = "Enter your email and password."; return }
            if (signup && n.isEmpty()) { info.text = "Enter your name or channel."; return }
            sp.edit().putString("acct", digits(acct.text.toString()).joinToString(",")).apply()
            val body = JSONObject().put("email", em).put("password", pw)
            if (signup) body.put("name", n)
            auth(sv, path, body)
        }
        create.setOnClickListener { go("/api/signup", true) }
        login.setOnClickListener { go("/api/login", false) }
        saveLinks.setOnClickListener {
            val h = hook.text.toString().trim(); val d = dash.text.toString().trim()
            if (!h.startsWith("https://") || !h.contains("/hook/") || !d.startsWith("https://")) {
                info.text = "Check the links. They must start with https:// and the hook link must contain /hook/."
                return@setOnClickListener
            }
            sp.edit().putString("hook", h).putString("dash", d).putString("acct", digits(acct.text.toString()).joinToString(",")).apply()
            pushAccounts()
            info.text = ""; openDashboard(); refresh(); askSms()
        }
        permBtn.setOnClickListener { askSms() }
        notifBtn.setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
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
