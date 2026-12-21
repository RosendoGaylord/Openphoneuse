package com.phoneuse.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.taskmemory.LaunchEntry
import com.phoneuse.taskmemory.PhoneIndex
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PhoneIndexDialog(resumeTick: Int, close: () -> Unit) {
    val context = LocalContext.current
    val catalog by PhoneIndex.catalog.collectAsState()
    val failed by PhoneIndex.error.collectAsState()
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<LaunchEntry?>(null) }
    var nickname by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var info by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(refresh, resumeTick) {
        info = withContext(Dispatchers.IO) {
            PhoneIndex.scan(context, force = true)
            PhoneIndex.capabilities(context)
        }
    }
    val rows = remember(catalog, query, revision) {
        catalog?.packages.orEmpty().map { it to PhoneIndex.alias(context, it.pkg) }.filter { (app, alias) ->
            app.label.contains(query, true) || app.pkg.contains(query, true) || alias.contains(query, true)
        }
    }
    val c = pu
    val app = selected
    fun back() { if (app == null) close() else selected = null }
    AlertDialog(
        containerColor = c.surface,
        onDismissRequest = { back() },
        title = { Text(app?.label ?: "Phone & apps", color = c.text) },
        text = {
            Column {
                if (app == null) {
                    OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                        label = { Text("Search apps") }, modifier = Modifier.fillMaxWidth())
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 390.dp)) {
                        if (query.isBlank()) item {
                            Text(info, color = c.text, fontSize = 14.sp, modifier = Modifier.padding(vertical = 12.dp))
                        }
                        item {
                            Text(when {
                                failed -> "Scan failed. Tap Refresh."
                                catalog == null -> "Scanning…"
                                rows.isEmpty() -> "No matching apps"
                                else -> "${rows.size} apps · Tap to set a voice name"
                            }, color = c.accentText, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
                        }
                        items(rows, key = { it.first.pkg }) { (entry, alias) ->
                            Column(Modifier.fillMaxWidth().clickable {
                                nickname = alias
                                invalid = false
                                selected = entry
                            }.padding(vertical = 13.dp)) {
                                Text(entry.label, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, color = c.text, fontSize = 16.sp)
                                Text(entry.pkg, color = c.textSub, fontSize = 12.sp)
                                if (alias.isNotBlank()) Text("Open $alias", color = c.accentText, fontSize = 14.sp)
                            }
                        }
                    }
                } else {
                    Text(app.pkg, color = c.text, fontSize = 13.sp)
                    OutlinedTextField(value = nickname, onValueChange = { nickname = it; invalid = false },
                        singleLine = true, isError = invalid, label = { Text("Voice name") })
                    Text(if (invalid) "Choose a unique name of 2–32 letters or digits."
                        else "Say “Open " + nickname.ifBlank { app.label } + "”. Clear to remove the voice name.",
                        color = c.text, fontSize = 14.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (app == null) close()
                else if (PhoneIndex.assign(context, app.pkg, nickname)) {
                    revision++
                    selected = null
                } else invalid = true
            }) { Text(if (app == null) "Close" else "Save", color = c.accentText) }
        },
        dismissButton = {
            TextButton(onClick = { if (app == null) refresh++ else selected = null }) {
                Text(if (app == null) "Refresh" else "Cancel", color = c.text)
            }
        },
    )
}
