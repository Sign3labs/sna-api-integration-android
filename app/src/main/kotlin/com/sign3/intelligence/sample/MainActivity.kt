package com.sign3.intelligence.sample

import android.os.Bundle
import android.util.Base64
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.sign3.intelligence.BuildConfig
import com.sign3.intelligence.Sign3SimUtils
import com.sign3.intelligence.SimResponse
import com.sign3.intelligence.api.SnaTracker
import com.sign3.intelligence.sim.isCellularDataUsable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.random.Random

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SampleTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    DemoScreen()
                }
            }
        }
    }
}

/** A single timestamped log entry rendered in the result list. */
private data class LogEntry(
    val label: String,
    val content: String,
    val isError: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
) {
    val timeText: String
        get() = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date(timestamp))
}

// Sign3 backend: returns the short-lived link the app must open over cellular.
private const val INITIATE_URL = "https://intelligence.sign3.in/auth/v1/sna/initiate"
// Sign3 backend: polls the SNA verdict.
private const val STATUS_URL = "https://intelligence.sign3.in/auth/v1/sna/status"

private val AUTH_HEADERS: Map<String, String> = mapOf(
    "Authorization" to "Basic " + Base64.encodeToString(
        "${BuildConfig.SNA_USER}:${BuildConfig.SNA_SECRET}".toByteArray(Charsets.UTF_8),
        Base64.NO_WRAP,
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DemoScreen() {
    val entries = remember { mutableStateListOf<LogEntry>() }
    var busy by remember { mutableStateOf(false) }
    var phone by remember { mutableStateOf("") }
    var verdict by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    val activity = androidx.compose.ui.platform.LocalContext.current as ComponentActivity
    val context = androidx.compose.ui.platform.LocalContext.current

    fun append(label: String, content: Any?, isError: Boolean = false) {
        val text = content?.toString() ?: "(void)"
        entries.add(LogEntry(label = label, content = text, isError = isError))
        uiScope.launch { listState.animateScrollToItem(entries.lastIndex.coerceAtLeast(0)) }
    }

    // Telemetry -> on-screen log. Marshal to the main thread before touching Compose state, and
    // never let a logging failure propagate into the request path.
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val tracker = remember {
        SnaTracker { name, attrs ->
            runCatching {
                mainHandler.post { append("telemetry: $name", attrs.toString()) }
            }
        }
    }
    val simUtils = remember { Sign3SimUtils(context.applicationContext, tracker) }

    // Gate on busy, run the suspend action, log the value or the error.
    fun run(label: String, action: suspend () -> Any?) {
        if (busy) return
        busy = true
        activity.lifecycleScope.launch {
            try {
                append(label, action())
            } catch (e: Exception) {
                append(label, e.message ?: e.toString(), isError = true)
            } finally {
                busy = false
            }
        }
    }

    fun generateCorrelationId(): String {
        val ts = System.currentTimeMillis()
        val suffix = Random.nextInt().toUInt().toString(16)
        return "login-req-$ts-$suffix"
    }

    // Polls GET /auth/v1/sna/status?requestId=... for the authoritative verdict. The link fetch
    // only acknowledges the handshake; SUCCESS / FAILED comes from here.
    suspend fun checkStatus(requestId: String) {
        append("status: checking", "requestId: $requestId")
        val statusUrl = "$STATUS_URL?requestId=${URLEncoder.encode(requestId, "UTF-8")}"
        repeat(10) { attempt ->
            when (val res = simUtils.fetchOverCellular(
                statusUrl,
                headers = AUTH_HEADERS,
            )) {
                is SimResponse.Error -> {
                    append("status", res.errorMessage, isError = true)
                    return
                }

                is SimResponse.Api -> {
                    val status = runCatching { JSONObject(res.body ?: "").optString("status") }
                        .getOrNull().orEmpty()
                    if (status == "SUCCESS" || status == "FAILED" || status == "EXPIRED") {
                        verdict = status
                        append(
                            "status: $status",
                            "HTTP ${res.statusCode}\n\n${res.body ?: ""}",
                            isError = status != "SUCCESS",
                        )
                        return
                    }
                    if (res.statusCode !in 200..299) {
                        append(
                            "status: HTTP ${res.statusCode}",
                            res.body ?: "",
                            isError = true,
                        )
                        return
                    }
                    append("status: ${status.ifEmpty { "?" }}", "attempt ${attempt + 1}, polling...")
                }
            }
            delay(2000)
        }
        append("status", "Timed out waiting for a final status.", isError = true)
    }

    fun initiateSnaAndFetch() {
        if (busy) return
        val trimmed = phone.trim()
        if (trimmed.isEmpty()) {
            append("initiate", "Enter a phone number first.", isError = true)
            return
        }
        if (BuildConfig.SNA_USER.isBlank() || BuildConfig.SNA_SECRET.isBlank()) {
            append(
                "initiate",
                "Missing SNA credentials. Add sna.user / sna.secret to secrets.properties (see secrets.properties.example).",
                isError = true,
            )
            return
        }
        busy = true
        verdict = null
        activity.lifecycleScope.launch {
            try {
                // Gate: SNA needs cellular. Tiered check that survives OEMs hiding cellular under Wi-Fi.
                if (!isCellularDataUsable(context)) {
                    append(
                        "initiate",
                        "Cellular data is not usable. Turn on mobile data (and disable Wi-Fi if needed).",
                        isError = true,
                    )
                    return@launch
                }

                // Step 1: SIM detail.
                val simDetail = simUtils.getDataSimDetail()
                val mcc = simDetail["mcc"]
                val mnc = simDetail["mnc"]
                append(
                    "initiate: sim detail",
                    "mcc=$mcc  mnc=$mnc  carrier=${simDetail["carrierName"]}",
                )

                // Step 2: POST /initiate/sna.
                val correlationId = generateCorrelationId()
                val payload = JSONObject().apply {
                    put("phoneNumber", "91$trimmed")
                    if (!mcc.isNullOrEmpty()) put("mcc", mcc)
                    if (!mnc.isNullOrEmpty()) put("mnc", mnc)
                    put("correlationId", correlationId)
                    put("metadata", JSONObject())
                }
                append(
                    "initiate: POST",
                    "$INITIATE_URL\n\n${payload.toString(2)}",
                )

                val response = simUtils.postOverCellular(
                    INITIATE_URL,
                    headers = AUTH_HEADERS,
                    body = payload.toString(),
                )
                val statusCode: Int
                val responseBody: String
                when (response) {
                    is SimResponse.Error -> {
                        append("initiate: response", response.errorMessage, isError = true)
                        return@launch
                    }

                    is SimResponse.Api -> {
                        statusCode = response.statusCode
                        responseBody = response.body ?: ""
                    }
                }
                val isOk = statusCode in 200..299
                append(
                    "initiate: response",
                    "status: $statusCode\n\n$responseBody",
                    isError = !isOk,
                )
                if (!isOk) return@launch

                // Step 3: extract link + requestId.
                val initJson = runCatching { JSONObject(responseBody) }.getOrNull()
                val link = initJson?.optString("link")
                val requestId = initJson?.optString("requestId")
                if (link.isNullOrEmpty()) {
                    append("initiate: link", "No \"link\" field in response.", isError = true)
                    return@launch
                }

                // Step 4: open the link over cellular. It 302s to the carrier SNA gateway, which
                // authenticates the subscriber by mobile-data IP — so this must run on-device,
                // never from a server.
                append("open link: start", link)
                val fetchResult = simUtils.fetchOverCellular(link)
                when (fetchResult) {
                    is SimResponse.Error ->
                        append("open link: result", fetchResult.errorMessage, isError = true)

                    is SimResponse.Api ->
                        append(
                            "open link: result",
                            "status: ${fetchResult.statusCode}\n\n${fetchResult.body ?: ""}",
                            isError = fetchResult.statusCode !in 200..299,
                        )
                }

                // The link fetch only returns an acknowledgement (200/400), not the verdict.
                // Step 5: ask the Status API for the real SUCCESS / FAILED result.
                if (!requestId.isNullOrEmpty()) {
                    checkStatus(requestId)
                } else {
                    append("status", "No requestId in the initiate response; cannot check status.", isError = true)
                }
            } catch (e: Exception) {
                append("initiate", e.message ?: e.toString(), isError = true)
            } finally {
                busy = false
            }
        }
    }

    fun clean() {
        simUtils.clean()
        append("clean", null)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("API Based SNA") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                actions = {
                    IconButton(
                        onClick = { entries.clear() },
                        enabled = entries.isNotEmpty(),
                    ) {
                        Icon(Icons.Outlined.DeleteSweep, contentDescription = "Clear log")
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Text(
                "Client-side SNA reference: check mobile data, open the SMV URL over cellular, confirm with the Status API.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
            verdict?.let { VerdictBanner(it) }
            LogList(
                entries = entries,
                listState = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            ControlPanel(
                phone = phone,
                onPhoneChange = { phone = it },
                busy = busy,
                onInitiate = ::initiateSnaAndFetch,
                onIsMobileDataOn = { run("isMobileDataOn") { simUtils.isMobileDataOn() } },
                onGetDataSimDetail = { run("getDataSimDetail") { simUtils.getDataSimDetail() } },
                onClean = ::clean,
            )
        }
    }
}

@Composable
private fun LogList(
    entries: List<LogEntry>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Outlined.Terminal,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Tap a button below to see results.",
                color = MaterialTheme.colorScheme.outline,
            )
        }
        return
    }
    LazyColumn(
        modifier = modifier,
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(entries) { entry -> LogCard(entry) }
    }
}

@Composable
private fun VerdictBanner(verdict: String) {
    val isSuccess = verdict == "SUCCESS"
    val bg = if (isSuccess) Color(0xFF2E7D32) else Color(0xFFC62828)
    val fg = Color.White
    val icon = if (isSuccess) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline
    val headline = if (isSuccess) "Verified" else "Failed"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(bg, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(32.dp),
            tint = fg,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            headline,
            color = fg,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun LogCard(entry: LogEntry) {
    val colors = MaterialTheme.colorScheme
    val isError = entry.isError
    val bg = if (isError) colors.errorContainer else colors.surfaceContainerHighest
    val fg = if (isError) colors.onErrorContainer else colors.onSurface
    val accent = if (isError) colors.error else colors.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(12.dp))
            .border(0.5.dp, colors.outlineVariant, RoundedCornerShape(12.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (isError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = accent,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                entry.label,
                modifier = Modifier.weight(1f),
                fontWeight = FontWeight.SemiBold,
                color = fg,
            )
            Text(
                entry.timeText,
                color = fg.copy(alpha = 0.6f),
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            entry.content,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = fg,
        )
    }
}

@Composable
private fun ControlPanel(
    phone: String,
    onPhoneChange: (String) -> Unit,
    busy: Boolean,
    onInitiate: () -> Unit,
    onIsMobileDataOn: () -> Unit,
    onGetDataSimDetail: () -> Unit,
    onClean: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    width = 0.5.dp,
                    color = colors.outlineVariant,
                    shape = RoundedCornerShape(0.dp),
                )
                .navigationBarsPadding()
                .imePadding()
                .padding(16.dp),
        ) {
            OutlinedTextField(
                value = phone,
                onValueChange = onPhoneChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Phone number (10 digits, 91 added automatically)") },
                placeholder = { Text("e.g. 9876543210") },
                leadingIcon = { Icon(Icons.Outlined.Phone, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Phone,
                    imeAction = ImeAction.Done,
                ),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onInitiate,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.onPrimary,
                    )
                } else {
                    Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text("Initiate SNA + open link")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Utilities",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Row {
                OutlinedButton(
                    onClick = onIsMobileDataOn,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("isMobileDataOn")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onGetDataSimDetail,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("getDataSimDetail")
                }
            }
            Spacer(Modifier.height(4.dp))
            TextButton(
                // Intentionally not gated by busy — its job is to interrupt.
                onClick = onClean,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.StopCircle, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("clean (cancel in-flight)")
            }
        }
    }
}
