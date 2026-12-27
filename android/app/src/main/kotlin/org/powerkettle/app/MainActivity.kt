package org.powerkettle.app

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    /** What to do once the permissions are answered. */
    private var afterPermissions: (() -> Unit)? = null
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val then = afterPermissions
        afterPermissions = null
        then?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        Recorder.init(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /** Asks for what is missing, then runs [then] if the box can be used (the notification may be refused). */
    private fun withPermissions(simulated: Boolean, then: () -> Unit) {
        val bluetooth = if (simulated) emptyList() else listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val notify = if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val missing = (bluetooth + notify).filterNot(::granted)
        val check = {
            if (bluetooth.all(::granted)) then()
            else toast("Allow \"Nearby devices\" for PowerKettle in Android's settings to reach the box")
        }
        if (missing.isEmpty()) return check()
        afterPermissions = check
        askPermissions.launch(missing.toTypedArray())
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun connect(simulated: Boolean) = withPermissions(simulated) { RecorderService.connect(this, simulated) }

    private fun continueSession(s: SessionSummary) =
        withPermissions(s.simulated && SimulatedBox.AVAILABLE) { RecorderService.continueSession(this, s.id) }

    private fun share(id: String) = Recorder.export(id) { zip, problem ->
        runOnUiThread {
            if (zip == null) return@runOnUiThread toast("Cannot export the session: $problem")
            val uri = FileProvider.getUriForFile(this, "$packageName.files", zip)
            val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(zip.name, uri)
            startActivity(Intent.createChooser(send, "Share session"))
        }
    }

    @Composable
    private fun Screen() {
        val state by Recorder.state.collectAsStateWithLifecycle()
        var sessions by remember { mutableStateOf(emptyList<SessionSummary>()) }
        LaunchedEffect(state.sessionsVersion) { Recorder.list { list -> runOnUiThread { sessions = list } } }

        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Header(state) }
            item { Controls(state) }
            state.session?.let { p -> item { Recording(state, p) } }
            state.session?.takeIf { !it.stopping }?.let { p -> item { Markers(p) } }
            if (state.simulated && state.busy) item { SimulatedBox.Controls() }
            item { Text("Sessions", style = MaterialTheme.typography.titleMedium) }
            if (sessions.isEmpty()) item { Text("None yet") }
            items(sessions, key = { it.id }) { Session(it, canContinue = state.session == null) }
        }
    }

    @Composable
    private fun Header(state: RecorderState) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("PowerKettle", style = MaterialTheme.typography.headlineMedium)
            Text(linkText(state, Recorder.nowMs()), Modifier.testTag("link"))
            val battery = state.batteryMv?.let { "Battery %.2f V".format(Locale.ROOT, it / 1000.0) }
            val box = if (state.simulated && state.busy) "Simulated box: not a real measurement" else null
            listOfNotNull(battery, box).takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · ")) }
            state.storageProblem?.let {
                Warning("The phone cannot write the recording ($it). Free some storage: the box keeps the last 9 minutes and recording goes on by itself.")
            }
            state.message?.let { Warning(it) }
        }
    }

    @Composable
    private fun Controls(state: RecorderState) {
        var confirmStop by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val p = state.session
            when {
                p != null -> Button(
                    onClick = {
                        if (state.linkLostMs != null || p.behind > BEHIND_SHOWN) confirmStop = true
                        else Recorder.command { it.stop() }
                    },
                    enabled = !p.stopping,
                ) { Text(if (p.stopping) "Stopping" else "Stop") }
                state.link == Link.OFF -> {
                    Button(onClick = { connect(simulated = false) }) { Text("Connect") }
                    if (SimulatedBox.AVAILABLE) OutlinedButton(onClick = { connect(simulated = true) }) { Text("Simulated box") }
                }
                else -> {
                    Button(onClick = { Recorder.command { it.start() } }, enabled = state.link == Link.CONNECTED) { Text("Start") }
                    OutlinedButton(onClick = { Recorder.command { it.disconnect() } }) { Text("Disconnect") }
                }
            }
        }
        val p = state.session
        if (confirmStop && p != null) {
            AlertDialog(
                onDismissRequest = { confirmStop = false },
                title = { Text("Stop now?") },
                text = { Text("About ${amount(p.behind)} are still on the box. If you stop now they are lost.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmStop = false
                        Recorder.command { it.stop() }
                    }) { Text("Stop now") }
                },
                dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep receiving") } },
            )
        }
    }

    @Composable
    private fun Recording(state: RecorderState, p: Progress) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(clock((Recorder.nowMs() - p.startedMs) / 1000), style = MaterialTheme.typography.displaySmall)
                Text("${p.samples} samples", Modifier.testTag("samples"))
                Text("${p.gaps} gaps, ${p.missing} samples missing", Modifier.testTag("gaps"))
                Text("${p.runs} run${if (p.runs == 1) "" else "s"}, lost by the box: ${state.boxDropped}")
                lossLines(p).forEach { Warning(it) }
                if (state.badPackets > 0) Warning("${state.badPackets} unreadable packets were dropped")
            }
        }
    }

    /** One tap labels what comes next; the line above the buttons confirms it. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Markers(p: Progress) {
        var text by rememberSaveable { mutableStateOf("") }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val last = p.lastMarker?.let { "Last: ${it.text} at ${clock((it.atMs - p.startedMs) / 1000)}" }
                Text(last ?: "Tap a marker before each set", Modifier.testTag("last-marker"))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (m in MARKERS) OutlinedButton(onClick = { Recorder.command { it.marker(m) } }) { Text(m) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(text, { text = it }, Modifier.weight(1f), label = { Text("Other marker") }, singleLine = true)
                    Button(
                        onClick = {
                            val typed = text
                            text = ""
                            Recorder.command { it.marker(typed) }
                        },
                        enabled = text.isNotBlank(),
                    ) { Text("Add") }
                }
            }
        }
    }

    @Composable
    private fun Session(s: SessionSummary, canContinue: Boolean) {
        val colors = if (s.finished) CardDefaults.cardColors() else CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer)
        Card(Modifier.fillMaxWidth(), colors = colors) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val date = if (s.startedMs > 0) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(s.startedMs.toLong())) else s.id
                Text(if (s.simulated) "$date (simulated)" else date, style = MaterialTheme.typography.titleSmall)
                Text(summaryLine(s))
                val losses = lossLines(s)
                if (losses.isEmpty()) Text("Complete, no gaps") else losses.forEach { Warning(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!s.finished) {
                        Button(onClick = { continueSession(s) }, enabled = canContinue) { Text("Continue") }
                        OutlinedButton(onClick = { Recorder.command { it.finishAfterKill(s.id) } }) { Text("Finish") }
                    }
                    TextButton(onClick = { share(s.id) }) { Text("Share") }
                }
            }
        }
    }

    @Composable
    private fun Warning(text: String) = Text(text, color = MaterialTheme.colorScheme.error)
}
