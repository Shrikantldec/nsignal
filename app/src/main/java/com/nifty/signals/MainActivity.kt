package com.nifty.signals

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var engine = SignalEngine()
    private var poller: ScheduledExecutorService? = null
    private var rows = emptyList<StrikeView>()
    private var lotSize = 0
    private val chainAdapter = ChainAdapter()
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private lateinit var status: TextView
    private lateinit var listView: ListView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val token = prefs.getString("token", "").orEmpty()
        if (token.isEmpty()) showLogin("Upstox API key aur secret daalein") else openChain(token)
    }

    override fun onDestroy() {
        poller?.shutdownNow()
        super.onDestroy()
    }

    // ---------- Login ----------

    private fun showLogin(message: String) {
        poller?.shutdownNow()
        val keyBox = EditText(this).apply {
            hint = "API key"
            setSingleLine()
            setText(prefs.getString("key", ""))
        }
        val secretBox = EditText(this).apply {
            hint = "API secret"
            setSingleLine()
            setText(prefs.getString("secret", ""))
        }
        val loginButton = Button(this).apply {
            text = "Login"
            setOnClickListener {
                val k = keyBox.text.toString().trim()
                val s = secretBox.text.toString().trim()
                prefs.edit().putString("key", k).putString("secret", s).apply()
                if (k.isNotEmpty() && s.isNotEmpty()) showWebLogin(k, s)
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
            addView(TextView(context).apply { text = message })
            addView(keyBox)
            addView(secretBox)
            addView(loginButton)
        })
    }

    private fun showWebLogin(apiKey: String, apiSecret: String) {
        setContentView(WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    if (request.url.host != "127.0.0.1") return false
                    val code = request.url.getQueryParameter("code").orEmpty()
                    runAsync({ Upstox.login(apiKey, apiSecret, code) }) { token ->
                        prefs.edit().putString("token", token).apply()
                        openChain(token)
                    }
                    return true
                }
            }
            loadUrl(Upstox.loginUrl(apiKey))
        })
    }

    /** Network background thread par, nateeja UI thread par. Fail ho to login screen. */
    private fun <T> runAsync(work: () -> T, done: (T) -> Unit) {
        thread {
            try {
                val result = work()
                runOnUiThread { done(result) }
            } catch (e: Exception) {
                runOnUiThread { showLogin("Error: ${e.message}") }
            }
        }
    }

    // ---------- Option chain ----------

    private fun openChain(token: String) {
        rows = emptyList()
        val expiryBox = Spinner(this)
        status = TextView(this).apply {
            setPadding(20, 10, 20, 10)
            text = "Load ho raha hai..."
        }
        listView = ListView(this).apply { adapter = chainAdapter }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(expiryBox)
            addView(status)
            addView(TextView(context).apply {
                text = "CALL (CE)   |   STRIKE   |   PUT (PE)"
                gravity = Gravity.CENTER
            })
            addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        runAsync({ Upstox.expiries(token) }) { lots ->
            val dates = lots.keys.toList()
            expiryBox.adapter =
                ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, dates)
            expiryBox.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) {
                    lotSize = lots[dates[i]] ?: 0
                    startPolling(token, dates[i])
                }

                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
    }

    private fun startPolling(token: String, expiry: String) {
        poller?.shutdownNow()
        val current = SignalEngine()
        engine = current
        val service = Executors.newSingleThreadScheduledExecutor()
        poller = service
        service.scheduleWithFixedDelay({
            try {
                val (spot, chain) = Upstox.chain(token, expiry)
                runOnUiThread { if (engine === current) onData(spot, chain) }
            } catch (e: Exception) {
                runOnUiThread { if (engine === current) onError(e) }
            }
        }, 0L, Config.POLL_SECONDS, TimeUnit.SECONDS)
    }

    private fun onError(e: Exception) {
        if (e is TokenExpired) {
            showLogin("${e.message}")
        } else {
            status.text = "Error: ${e.message}"
        }
    }

    private fun onData(spot: Double, chain: List<ChainRow>) {
        val now = LocalTime.now(ZoneId.of("Asia/Kolkata"))
        engine.onChain(spot, chain, now)
        val first = rows.isEmpty()
        rows = engine.visible()
        chainAdapter.notifyDataSetChanged()
        if (first) listView.setSelection(Config.STRIKES_EACH_SIDE - 2)

        val trend = when (engine.trend) {
            1 -> "UP"
            -1 -> "DOWN"
            else -> "-"
        }
        val active = engine.active().joinToString().ifEmpty { "koi nahi" }
        status.text = "Nifty %.2f | Trend %s | %s\nActive: %s\nAaj: %d trades, %d win, net %+.1f pts"
            .format(
                engine.spot, trend, now.withNano(0), active,
                engine.trades, engine.wins, engine.net
            )
    }

    private fun cell(align: Int) = TextView(this).apply {
        gravity = align
        textSize = 12f
        setPadding(16, 16, 16, 16)
    }

    private fun fill(view: TextView, t: Tracker) {
        val label = when (t.state) {
            State.WAIT ->
                if (t.bars < Config.WARMUP) "DATA ${t.bars}/${Config.WARMUP}" else "WAIT"
            State.HOLD -> if (t.fresh) "BUY" else "HOLD"
            State.EXIT -> "EXIT: ${t.exitReason}"
        }
        val levels = "Entry %.2f\nSL %.2f | TP %.2f".format(t.entry, t.sl, t.tp)
        val rupees = t.pnl * lotSize
        val result = when (t.state) {
            State.WAIT -> ""
            State.HOLD -> "\nP&L %+.2f (₹%+.0f/lot)".format(t.pnl, rupees)
            State.EXIT ->
                "\nExit %.2f, P&L %+.2f (₹%+.0f/lot)".format(t.entry + t.pnl, t.pnl, rupees)
        }
        view.text = "₹%.2f  %s\n%s%s".format(t.ltp, label, levels, result)
        view.setTextColor(if (t.state == State.WAIT) Color.LTGRAY else Color.WHITE)
        val color = when (t.state) {
            State.WAIT -> "#1E1E1E"
            State.HOLD -> "#1B5E20"
            State.EXIT -> if (t.pnl > 0) "#0D47A1" else "#7F1D1D"
        }
        view.setBackgroundColor(Color.parseColor(color))
    }

    private inner class ChainAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(i: Int): Any = rows[i]
        override fun getItemId(i: Int): Long = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup?): View {
            val row = old as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                isBaselineAligned = false
                addView(cell(Gravity.START), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
                addView(
                    cell(Gravity.CENTER),
                    LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT)
                )
                addView(cell(Gravity.START), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            }
            val r = rows[i]
            fill(row.getChildAt(0) as TextView, r.ce)
            fill(row.getChildAt(2) as TextView, r.pe)
            val strikeCell = row.getChildAt(1) as TextView
            strikeCell.text = r.strike.toInt().toString()
            strikeCell.setTextColor(if (r.strike == engine.atm) Color.YELLOW else Color.WHITE)
            return row
        }
    }
}