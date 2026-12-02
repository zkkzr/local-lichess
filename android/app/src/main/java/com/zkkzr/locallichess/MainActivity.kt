package com.zkkzr.locallichess

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var menuLayout: ScrollView
    private lateinit var gameLayout: LinearLayout
    private lateinit var webView: WebView
    private lateinit var info: TextView
    private lateinit var barButton: Button
    private lateinit var addressInput: EditText
    private var hosting = false

    private val refresh = object : Runnable {
        override fun run() {
            if (hosting) {
                updateHostInfo()
                handler.postDelayed(this, 3000)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun styledButton(label: String, primary: Boolean): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor(if (primary) "#629924" else "#302e2c"))
        }
    }

    private fun params(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
        }

    private fun label(text: String, size: Float, color: String): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.parseColor(color))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#161512"))
            fitsSystemWindows = true
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
        }
        column.addView(label("local-lichess", 30f, "#f1f1f1"))
        column.addView(
            label("Play chess with a friend on the same Wi-Fi. One of you hosts, the other joins from this app or from any browser.", 15f, "#bababa"),
            params(8)
        )
        val host = styledButton("Host game", true)
        host.setOnClickListener { startHost() }
        column.addView(host, params(28))
        val hotspot = styledButton("Hotspot settings", false)
        hotspot.setOnClickListener { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
        column.addView(hotspot, params(10))
        column.addView(
            label("Turn on your phone hotspot, or connect to a Wi-Fi network, before hosting.", 13f, "#8a8a8a"),
            params(8)
        )
        column.addView(label("Join a game", 20f, "#f1f1f1"), params(36))
        addressInput = EditText(this).apply {
            hint = "Host address, for example 192.168.43.1:3000"
            setHintTextColor(Color.parseColor("#6a6a6a"))
            setTextColor(Color.parseColor("#f1f1f1"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(getSharedPreferences("settings", MODE_PRIVATE).getString("address", ""))
        }
        column.addView(addressInput, params(10))
        val join = styledButton("Join game", false)
        join.setOnClickListener { startJoin() }
        column.addView(join, params(10))

        menuLayout = ScrollView(this).apply { addView(column) }
        root.addView(menuLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        info = label("", 13f, "#bababa").apply { maxLines = 3 }
        barButton = styledButton("Menu", false).apply {
            textSize = 14f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { leaveGame() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#262421"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(barButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#161512"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        view.loadData(
                            "<html><body style='background:#161512;color:#bababa;font-family:sans-serif;padding:24px'>" +
                                "<h2>Cannot reach the host</h2>" +
                                "<p>Check the address and make sure both devices are on the same Wi-Fi.</p></body></html>",
                            "text/html",
                            "utf-8"
                        )
                    }
                }
            }
        }
        gameLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(gameLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
        if (HostService.running) {
            hosting = true
            showGame()
            enterHostView()
        }
    }

    private fun showMenu() {
        menuLayout.visibility = View.VISIBLE
        gameLayout.visibility = View.GONE
    }

    private fun showGame() {
        menuLayout.visibility = View.GONE
        gameLayout.visibility = View.VISIBLE
    }

    private fun startHost() {
        val intent = Intent(this, HostService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        hosting = true
        showGame()
        info.text = "Starting the server..."
        barButton.text = "Stop"
        waitForServer(0)
    }

    private fun waitForServer(attempt: Int) {
        if (HostService.running) {
            enterHostView()
            return
        }
        val error = HostService.lastError
        if (error != null || attempt > 40) {
            Toast.makeText(this, error ?: "The server did not start", Toast.LENGTH_LONG).show()
            stopHost()
            return
        }
        handler.postDelayed({ waitForServer(attempt + 1) }, 150)
    }

    private fun enterHostView() {
        barButton.text = "Stop"
        updateHostInfo()
        webView.loadUrl("http://127.0.0.1:${HostService.PORT}/")
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, 3000)
    }

    private fun updateHostInfo() {
        val addresses = HostService.addresses()
        info.text = if (addresses.isEmpty()) {
            "No network found. Turn on the hotspot or join a Wi-Fi network, then others can connect to you."
        } else {
            "Others join at " + addresses.joinToString("  ") { "http://$it:${HostService.PORT}" }
        }
    }

    private fun stopHost() {
        hosting = false
        handler.removeCallbacks(refresh)
        stopService(Intent(this, HostService::class.java))
        webView.loadUrl("about:blank")
        showMenu()
    }

    private fun startJoin() {
        var text = addressInput.text.toString().trim()
        if (text.isEmpty()) {
            Toast.makeText(this, "Enter the host address", Toast.LENGTH_SHORT).show()
            return
        }
        if (!text.startsWith("http://") && !text.startsWith("https://")) text = "http://$text"
        val hostPart = text.substringAfter("://").substringBefore("/")
        if (!hostPart.contains(":")) text = text.replaceFirst(hostPart, "$hostPart:${HostService.PORT}")
        getSharedPreferences("settings", MODE_PRIVATE).edit().putString("address", addressInput.text.toString().trim()).apply()
        hosting = false
        showGame()
        barButton.text = "Menu"
        info.text = "Connected to $text"
        webView.loadUrl(text)
    }

    private fun leaveGame() {
        if (hosting) {
            stopHost()
        } else {
            webView.loadUrl("about:blank")
            showMenu()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (gameLayout.visibility != View.VISIBLE) {
            super.onBackPressed()
        } else if (hosting) {
            moveTaskToBack(true)
        } else {
            leaveGame()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        webView.destroy()
        super.onDestroy()
    }
}
