package io.github.ernstkl.multitabletpdfviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ernstkl.multitabletpdfviewer.core.LocalUndo
import io.github.ernstkl.multitabletpdfviewer.core.PageKey
import io.github.ernstkl.multitabletpdfviewer.core.PairCode
import io.github.ernstkl.multitabletpdfviewer.net.DirectWifi
import io.github.ernstkl.multitabletpdfviewer.secondary.SecondaryRuntime
import kotlinx.coroutines.delay

/**
 * Full-screen page. Until a controller sends something it shows how to reach this device.
 * Tapping the left or right third turns pages via the controller; the middle, ☰ or a long press
 * opens this secondary's info and settings.
 */
@Composable
fun SecondaryScreen(rt: SecondaryRuntime, onLeaveRole: () -> Unit) {
    val display by rt.display.collectAsStateWithLifecycle()
    val lastContact by rt.lastContact.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val connected = now - lastContact < 10_000
    var showInfo by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    val tools by rt.tools.collectAsStateWithLifecycle()
    val notes by rt.notes.collectAsStateWithLifecycle()
    val joinCode by rt.joinCode.collectAsStateWithLifecycle()
    // A paired controller handed over its code: the direct network may be needed without a tap here.
    AskDirectPermission(joinCode != null && !DirectWifi.hasPermission(LocalContext.current), onAnswered = {})

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pageTaps(
                onTap = { o, size ->
                    when {
                        o.x < size.width / 3f -> rt.sendInput("prev")
                        o.x > size.width * 2 / 3f -> rt.sendInput("next")
                        else -> showInfo = true
                    }
                },
                onSwipe = { next -> rt.sendInput(if (next) "next" else "prev") },
                onLongPress = { showInfo = true },
            ),
    ) {
        val shownKey = notes.notesKey?.takeIf { notes.fileId == display.fileId && notes.page == display.page && display.page > 0 }
            ?.let { PageKey(it, display.page) }
        // Strokes drawn on this screen since it shows the page: only those can be undone.
        var mine by remember(shownKey) { mutableStateOf(emptyList<Long>()) }
        PageView(
            display.fileId, display.page, rt::render, display.position,
            onSkip = { next -> rt.sendInput(if (next) "song:next" else "song:prev") }, dark = tools.dark,
        ) { fileId, page ->
            val notesKey = notes.notesKey
            if (notes.fileId == fileId && notes.page == page && notesKey != null) {
                NotesLayer(
                    PageKey(notesKey, page), notes.strokes, tools.tool, enabled = true,
                    onChange = { k, after ->
                        if (k == shownKey) mine = LocalUndo.drawn(mine, notes.strokes, after)
                        rt.editNotes(k, after)
                    },
                    onPen = rt::setPenDown, fingers = tools.fingers, dark = tools.dark,
                )
            }
        }
        if (display.fileId != null && display.page > 0) {
            val shown = notes.fileId == display.fileId && notes.page == display.page && notes.notesKey != null
            val key = PageKey(notes.notesKey.orEmpty(), display.page)
            NoteToolPicker(
                tools.tool, rt::pickTool, tools.fingers, rt::setFingers,
                canUndo = shown && LocalUndo.canUndo(mine, notes.strokes),
                onUndo = {
                    LocalUndo.undo(mine, notes.strokes)?.let { (page, left) ->
                        mine = left
                        rt.editNotes(key, page)
                    }
                },
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
            )
        }

        if (display.fileId == null) {
            Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("MTPV secondary", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(16.dp))
                DeviceInfo(rt, connected)
            }
        }

        MenuButton({ showInfo = true }, Modifier.align(Alignment.TopStart))

        Row(Modifier.align(Alignment.TopEnd)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DarkPagesButton(tools.dark, rt::setDark)
                BatteryIndicator()
            }
            Box(
                Modifier
                    .padding(6.dp)
                    .size(8.dp)
                    .background(if (connected) Color(0xFF2E7D32) else Color(0xFFC62828), CircleShape),
            )
        }
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text("This secondary") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DeviceInfo(rt, connected)
                    PairedControllers(rt)
                    DirectJoinSection(rt)
                }
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("Close") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { showInfo = false; showHelp = true }) { Text("Help") }
                    TextButton(onClick = { showInfo = false; onLeaveRole() }) { Text("Device role") }
                }
            },
        )
    }
    if (showHelp) HelpDialog { showHelp = false }

    // A controller asks to be paired: whoever can tap this screen decides.
    val requests by rt.pairing.requests.collectAsStateWithLifecycle()
    requests.firstOrNull()?.let { req ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Pair with ${req.name}?") },
            text = {
                Column {
                    Text("Allow only if ${req.name} shows the same code:")
                    Spacer(Modifier.height(12.dp))
                    Text(PairCode.format(req.code), style = MaterialTheme.typography.displayMedium)
                    Spacer(Modifier.height(12.dp))
                    Text("A different code means another device is in between.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { rt.pairing.answer(req.id, allow = true) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { rt.pairing.answer(req.id, allow = false) }) { Text("Deny") } },
        )
    }
}

@Composable
private fun PairedControllers(rt: SecondaryRuntime) {
    val paired by rt.pairing.paired.collectAsStateWithLifecycle()
    Spacer(Modifier.height(12.dp))
    Text("Paired controllers", style = MaterialTheme.typography.labelLarge)
    if (paired.isEmpty()) Text("None. Controllers find this tablet while MTPV is on screen here.")
    else Text("Other controllers do not see this tablet. To pair it with another one, remove this one first.",
        style = MaterialTheme.typography.bodySmall)
    paired.forEachIndexed { i, p ->
        if (i > 0) HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${p.name} (${p.uuid.take(4)})", Modifier.weight(1f))
            TextButton(onClick = { rt.removeController(p.uuid) }) { Text("Remove") }
        }
    }
}

@Composable
private fun DeviceInfo(rt: SecondaryRuntime, connected: Boolean) {
    val display by rt.display.collectAsStateWithLifecycle()
    Column {
        Text(if (connected) "Connected to controller" else "Waiting for a paired controller…")
        Text("Address: " + rt.addresses().joinToString { "$it:${rt.port}" }.ifEmpty { "no network" })
        Text("ID: ${rt.info().getString("uuid").take(8)}  Name: ${rt.info().getString("name")}")
        Text("Showing: " + if (display.fileId == null) "nothing" else "page ${display.page}")
        Text("Cached PDFs: ${rt.cache.ids().size}")
    }
}
