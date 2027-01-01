package com.nifty.signals

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

class TokenExpired : IOException("Token expire ho gaya, dobara login karein")

/** Doosra broker lagana ho to sirf yeh file badalni hai. */
object Upstox {
    const val REDIRECT = "https://127.0.0.1:5000/"
    private const val NIFTY = "NSE_INDEX%7CNifty%2050"

    fun loginUrl(key: String): String =
        "https://api.upstox.com/v2/login/authorization/dialog?response_type=code" +
            "&client_id=${enc(key)}&redirect_uri=${enc(REDIRECT)}"

    fun login(key: String, secret: String, code: String): String {
        val form = "code=${enc(code)}&client_id=${enc(key)}&client_secret=${enc(secret)}" +
            "&redirect_uri=${enc(REDIRECT)}&grant_type=authorization_code"
        return request("login/authorization/token", null, form).getString("access_token")
    }

    /** expiry date -> lot size */
    fun expiries(token: String): Map<String, Int> {
        val data = request("option/contract?instrument_key=$NIFTY", token).getJSONArray("data")
        val lots = sortedMapOf<String, Int>()
        for (i in 0 until data.length()) {
            val c = data.getJSONObject(i)
            lots[c.getString("expiry")] = c.optInt("lot_size")
        }
        return lots
    }

    /** Nifty spot aur saari strikes */
    fun chain(token: String, expiry: String): Pair<Double, List<ChainRow>> {
        val path = "option/chain?instrument_key=$NIFTY&expiry_date=$expiry"
        val data = request(path, token).getJSONArray("data")
        var spot = 0.0
        val rows = (0 until data.length()).map { i ->
            val o = data.getJSONObject(i)
            spot = o.optDouble("underlying_spot_price", spot)
            ChainRow(o.getDouble("strike_price"), quote(o, "call_options"), quote(o, "put_options"))
        }
        return spot to rows
    }

    private fun quote(row: JSONObject, side: String): Quote? {
        val m = row.optJSONObject(side)?.optJSONObject("market_data") ?: return null
        return Quote(
            m.optDouble("ltp", 0.0),
            m.optDouble("bid_price", 0.0),
            m.optDouble("ask_price", 0.0),
            m.optLong("volume", 0L)
        )
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun request(path: String, token: String?, form: String? = null): JSONObject {
        val c = URL("https://api.upstox.com/v2/$path").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("Accept", "application/json")
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            if (form != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(form.toByteArray()) }
            }
            val code = c.responseCode
            if (code == 401 && token != null) throw TokenExpired()
            val ok = code in 200..299
            val body = (if (ok) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (!ok) throw IOException("Upstox error $code: ${body.take(200)}")
            return JSONObject(body)
        } finally {
            c.disconnect()
        }
    }
}