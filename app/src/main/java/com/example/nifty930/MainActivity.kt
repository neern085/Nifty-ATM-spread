package com.example.nifty930

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.LocalDate
import java.time.DayOfWeek
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { BacktestScreen() } }
    }
}

data class TradeResult(
    val index: String, val date: String, val spot: Double, val ceStrike: Double, val peStrike: Double,
    val ceEntry: Double, val peEntry: Double, val lot: Int,
    val pnl30: Double?, val pnl60: Double?, val pnl120: Double?
)

class UpstoxApi(private val token: String) {
    private val client = OkHttpClient.Builder()
        .callTimeout(45, TimeUnit.SECONDS).build()
    private fun get(path: String): JSONObject {
        val req = Request.Builder().url("https://api.upstox.com$path")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token").get().build()
        client.newCall(req).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw Exception("Upstox HTTP ${response.code}: $body")
            val obj = JSONObject(body)
            if (obj.optString("status") == "error") throw Exception(obj.toString())
            return obj.optJSONObject("data") ?: JSONObject().put("items", obj.optJSONArray("data") ?: JSONArray())
        }
    }
    private fun array(data: JSONObject, key: String = "items"): JSONArray =
        data.optJSONArray(key) ?: JSONArray()

    fun expiries(indexKey: String): List<String> {
        val encodedKey = URLEncoder.encode(indexKey, "UTF-8")
        val d = get("/v2/expired-instruments/expiries?instrument_key=$encodedKey")
        val a = d.optJSONArray("items") ?: d.optJSONArray("expiries") ?: JSONArray()
        return (0 until a.length()).map { a.getString(it) }.sorted()
    }

    fun contracts(indexKey: String, expiry: String): List<JSONObject> {
        val key = URLEncoder.encode(indexKey, "UTF-8")
        val d = get("/v2/expired-instruments/option/contract?instrument_key=$key&expiry_date=$expiry")
        val a = d.optJSONArray("items") ?: d.optJSONArray("contracts") ?: JSONArray()
        return (0 until a.length()).map { a.getJSONObject(it) }
    }

    fun candles(instrumentKey: String, day: String, expired: Boolean): List<JSONArray> {
        val key = URLEncoder.encode(instrumentKey, "UTF-8").replace("+", "%20")
        val path = if (expired)
            "/v2/expired-instruments/historical-candle/$key/1minute/$day/$day"
        else
            "/v3/historical-candle/$key/minutes/1/$day/$day"
        val d = get(path)
        val a = d.optJSONArray("candles") ?: JSONArray()
        return (0 until a.length()).map { a.getJSONArray(it) }
    }

    private fun priceAt(rows: List<JSONArray>, hhmm: String, field: Int): Double? {
        val found = rows.firstOrNull { row ->
            val ts = row.optString(0)
            ts.contains("T$hhmm:") || ts.contains("T$hhmm+")
        } ?: return null
        return found.optDouble(field).takeIf { !it.isNaN() }
    }

    fun runDay(indexName: String, indexKey: String, day: String, expiryList: List<String>, charges: Double): TradeResult? {
        val expiry = expiryList.firstOrNull { it >= day } ?: return null
        val spotRows = candles(indexKey, day, false)
        // Use close of 09:29 candle as spot reference for selecting strikes.
        val spot = priceAt(spotRows, "09:29", 4) ?: priceAt(spotRows, "09:30", 1) ?: return null
        val cs = contracts(indexKey, expiry)
        val calls = cs.filter { it.optString("instrument_type") == "CE" }
        val puts = cs.filter { it.optString("instrument_type") == "PE" }
        // Select ATM PE nearest to spot, then the closest listed ITM call strike below spot.
        val pe = puts.minByOrNull { kotlin.math.abs(it.optDouble("strike_price") - spot) } ?: return null
        val peStrike = pe.optDouble("strike_price")
        val ce = calls.filter { it.optDouble("strike_price") < spot }
            .maxByOrNull { it.optDouble("strike_price") } ?: return null
        val ceKey = ce.optString("instrument_key")
        val peKey = pe.optString("instrument_key")
        val ceRows = candles(ceKey, day, true)
        val peRows = candles(peKey, day, true)
        val ceBuy = priceAt(ceRows, "09:30", 1) ?: return null
        val peBuy = priceAt(peRows, "09:30", 1) ?: return null
        val lot = ce.optInt("lot_size", pe.optInt("lot_size", 0))
        if (lot <= 0) return null
        fun pnl(exitCandle: String): Double? {
            val ceSell = priceAt(ceRows, exitCandle, 4) ?: return null
            val peSell = priceAt(peRows, exitCandle, 4) ?: return null
            return ((ceSell - ceBuy) + (peSell - peBuy)) * lot - charges
        }
        // Exit candle close: 09:59, 10:29, 11:29.
        return TradeResult(indexName, day, spot, ce.optDouble("strike_price"), pe.optDouble("strike_price"),
            ceBuy, peBuy, lot, pnl("09:59"), pnl("10:29"), pnl("11:29"))
    }
}

@Composable
fun BacktestScreen() {
    var token by remember { mutableStateOf("") }
    var start by remember { mutableStateOf(LocalDate.now().minusDays(35).toString()) }
    var end by remember { mutableStateOf(LocalDate.now().minusDays(1).toString()) }
    var charges by remember { mutableStateOf("100") }
    var selectedIndex by remember { mutableStateOf("NIFTY") }
    var status by remember { mutableStateOf("Enter your Upstox access token and date range.") }
    var busy by remember { mutableStateOf(false) }
    var trades by remember { mutableStateOf<List<TradeResult>>(emptyList()) }
    val scope = rememberCoroutineScope()

    fun summary(selector: (TradeResult) -> Double?): String {
        val values = trades.mapNotNull(selector)
        if (values.isEmpty()) return "No completed trades"
        val wins = values.count { it > 0 }
        val gp = values.filter { it > 0 }.sum()
        val gl = -values.filter { it < 0 }.sum()
        return "Trades ${values.size} | Win rate %.1f%% | Avg P&L ₹%.0f | Net ₹%.0f | PF %.2f".format(
            wins * 100.0 / values.size, values.average(), values.sum(),
            if (gl == 0.0) 0.0 else gp / gl
        )
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("NIFTY + SENSEX 9:30 CE + PE Backtester", style = MaterialTheme.typography.headlineSmall)
        Text("Choose an index, then buy one ITM CE + one ATM PE at 09:30. Compare exits at 10:00, 10:30 and 11:30.")
        Text("Underlying index", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            RadioButton(selected = selectedIndex == "NIFTY", onClick = { selectedIndex = "NIFTY" })
            Text("NIFTY", modifier = Modifier.padding(end = 18.dp))
            RadioButton(selected = selectedIndex == "SENSEX", onClick = { selectedIndex = "SENSEX" })
            Text("SENSEX")
        }
        OutlinedTextField(token, { token = it }, label = { Text("Upstox access token") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(start, { start = it }, label = { Text("Start date (YYYY-MM-DD)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(end, { end = it }, label = { Text("End date (YYYY-MM-DD)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(charges, { charges = it }, label = { Text("Estimated charges per 2-leg trade (₹)") }, modifier = Modifier.fillMaxWidth())
        Button(enabled = !busy && token.isNotBlank(), modifier = Modifier.fillMaxWidth(), onClick = {
            scope.launch {
                busy = true; trades = emptyList(); status = "Connecting to Upstox..."
                try {
                    val results = withContext(Dispatchers.IO) {
                        val from = LocalDate.parse(start); val to = LocalDate.parse(end)
                        require(!from.isAfter(to)) { "Start date must be before end date." }
                        require(ChronoUnit.DAYS.between(from, to) <= 175) { "Use a date range of 175 days or less." }
                        val api = UpstoxApi(token.trim())
                        val indexKey = if (selectedIndex == "SENSEX") "BSE_INDEX|SENSEX" else "NSE_INDEX|Nifty 50"
                        val expiryList = api.expiries(indexKey)
                        val output = mutableListOf<TradeResult>()
                        var day = from
                        while (!day.isAfter(to)) {
                            if (day.dayOfWeek != DayOfWeek.SATURDAY && day.dayOfWeek != DayOfWeek.SUNDAY) {
                                try { api.runDay(selectedIndex, indexKey, day.toString(), expiryList, charges.toDoubleOrNull() ?: 100.0)?.let { output.add(it) } }
                                catch (_: Exception) { /* Missing/holiday/unavailable session is skipped. */ }
                            }
                            day = day.plusDays(1)
                        }
                        output
                    }
                    trades = results
                    status = "Finished. ${results.size} sessions returned valid prices. Check API access and sample dates."
                } catch (e: Exception) { status = "Error: ${e.message}" }
                busy = false
            }
        }) { Text(if (busy) "Running..." else "Run backtest") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(status, style = MaterialTheme.typography.bodyMedium)
        if (trades.isNotEmpty()) {
            HorizontalDivider()
            Text("30 minutes — exit 10:00", style = MaterialTheme.typography.titleMedium)
            Text(summary { it.pnl30 })
            Text("60 minutes — exit 10:30", style = MaterialTheme.typography.titleMedium)
            Text(summary { it.pnl60 })
            Text("Until 11:30", style = MaterialTheme.typography.titleMedium)
            Text(summary { it.pnl120 })
            HorizontalDivider()
            Text("Trade log", style = MaterialTheme.typography.titleMedium)
            trades.forEach { t ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp)) {
                        Text("${t.index} | ${t.date} | Spot %.1f".format(t.spot))
                        Text("CE %.0f @ %.2f | PE %.0f @ %.2f | Lot ${t.lot}".format(
                            t.ceStrike, t.ceEntry, t.peStrike, t.peEntry))
                        Text("P&L: 30m ${t.pnl30?.let { "₹%.0f".format(it) } ?: "N/A"} | 60m ${t.pnl60?.let { "₹%.0f".format(it) } ?: "N/A"} | 11:30 ${t.pnl120?.let { "₹%.0f".format(it) } ?: "N/A"}")
                    }
                }
            }
        }
        HorizontalDivider()
        Text("Rules: ATM PE is the listed put strike nearest spot; ITM CE is the closest listed call strike below spot. This derives strike spacing from each index's actual contract chain. Same nearest upcoming expiry; 09:30 candle open entry; exit on 09:59 / 10:29 / 11:29 candle close. One lot each.")
        Text("Research only. Uses candle OHLC, not bid/ask fills. Slippage, taxes and API availability affect results. Never paste your token into GitHub.")
    }
}
