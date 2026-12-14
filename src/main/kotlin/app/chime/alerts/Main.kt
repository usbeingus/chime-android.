package app.chime.alerts

import android.Manifest
import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Telephony
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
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
    private lateinit var status: TextView

    private fun refreshStatus() {
        val ok = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        status.text = if (ok) "SMS permission: allowed. Credit alerts are being forwarded."
        else "SMS permission: not allowed yet. On Android 13 or newer, open Settings, Apps, Chime, the three dots, and choose Allow restricted settings. Then allow SMS."
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val sp = getSharedPreferences("chime", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toggle = Button(this).apply { text = "Settings" }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val hook = EditText(this).apply { hint = "Private hook link (ends with /hook/...)"; setText(sp.getString("hook", "")); setSingleLine() }
        val dash = EditText(this).apply { hint = "Dashboard link (ends with /c/...)"; setText(sp.getString("dash", "")); setSingleLine() }
        status = TextView(this).apply { setPadding(0, pad, 0, pad) }
        val save = Button(this).apply { text = "Save and start" }
        val web = WebView(this)
        web.webViewClient = WebViewClient()
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false

        panel.addView(hook); panel.addView(dash); panel.addView(status); panel.addView(save)
        root.addView(toggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        val savedDash = sp.getString("dash", "") ?: ""
        if (savedDash.startsWith("https://")) { web.loadUrl(savedDash); panel.visibility = View.GONE }
        toggle.setOnClickListener { panel.visibility = if (panel.visibility == View.GONE) View.VISIBLE else View.GONE }
        save.setOnClickListener {
            val h = hook.text.toString().trim(); val d = dash.text.toString().trim()
            if (!h.startsWith("https://") || !h.contains("/hook/") || !d.startsWith("https://")) {
                status.text = "Check the links. They must start with https:// and the hook link must contain /hook/."
                return@setOnClickListener
            }
            sp.edit().putString("hook", h).putString("dash", d).apply()
            if (checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 1)
            refreshStatus()
            web.loadUrl(d); panel.visibility = View.GONE
        }
        refreshStatus()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        refreshStatus()
    }
}
