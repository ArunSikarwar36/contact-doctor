package app.contactdoctor

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

private val CONTACT_PERMS = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
private val CALL_PERMS = arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme {
                var hasContacts by remember { mutableStateOf(granted(CONTACT_PERMS)) }
                var hasCalls by remember { mutableStateOf(granted(CALL_PERMS)) }
                var asked by remember { mutableStateOf(false) }
                val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    hasContacts = granted(CONTACT_PERMS)
                    hasCalls = granted(CALL_PERMS)
                    asked = true
                    if (vm.includeCalls && !hasCalls) vm.includeCalls = false
                    if (vm.groups != null) vm.scan()
                }
                Screen(
                    vm = vm,
                    hasAccess = if (vm.mode == Mode.CALLS) hasCalls else hasContacts,
                    askedBefore = asked,
                    requestAccess = {
                        // In call-history mode, contacts access is optional: it only helps find calls by contact name.
                        launcher.launch(if (vm.mode == Mode.CALLS) CALL_PERMS + Manifest.permission.READ_CONTACTS else CONTACT_PERMS)
                    },
                    toggleCalls = { on ->
                        vm.includeCalls = on
                        if (on && !granted(CALL_PERMS)) launcher.launch(CALL_PERMS) else if (vm.groups != null) vm.scan()
                    },
                )
            }
        }
    }

    private fun granted(perms: Array<String>) =
        perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private class Confirm(val title: String, val text: String, val button: String, val action: () -> Unit)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Screen(
    vm: MainViewModel,
    hasAccess: Boolean,
    askedBefore: Boolean,
    requestAccess: () -> Unit,
    toggleCalls: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    val calls = vm.mode == Mode.CALLS

    Scaffold(topBar = { TopAppBar(title = { Text("Contact Doctor") }) }) { pad ->
        LazyColumn(
            modifier = Modifier.imePadding(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = calls, onClick = { vm.switchMode(Mode.CALLS) }, label = { Text("Call history") })
                    FilterChip(selected = !calls, onClick = { vm.switchMode(Mode.CONTACTS) }, label = { Text("Contacts") })
                }
            }
            item {
                Text(
                    if (calls) {
                        "Type the contact's name or number. Contact Doctor lists every call with it in your call history " +
                            "and deletes only those calls — the saved contact stays."
                    } else {
                        "Type the name or number of the contact that won't delete. Contact Doctor looks in every place " +
                            "Android keeps contacts — phone storage, Google and other accounts, apps like WhatsApp, the SIM " +
                            "card and your own \"Me\" card — shows where it is stuck and deletes it there."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            if (!hasAccess) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (calls) "Call history access needed" else "Contacts access needed", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (calls) {
                                    "The app needs call history access to find and delete the calls. Contacts access is " +
                                        "optional — it lets you search by a contact's name. Nothing leaves your phone."
                                } else {
                                    "The app needs to read and change contacts to find and delete the stuck one. Nothing leaves your phone."
                                },
                            )
                            Button(onClick = requestAccess) { Text("Allow access") }
                            if (askedBefore) {
                                TextButton(onClick = { openAppSettings(ctx) }) { Text("Not asking? Open app settings › Permissions") }
                            }
                        }
                    }
                }
                return@LazyColumn
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = vm.query,
                        onValueChange = { vm.query = it },
                        label = { Text("Name or phone number") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { vm.scan() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.scan() }, enabled = !vm.busy) { Text("Find it") }
                        OutlinedButton(onClick = { vm.query = ""; vm.scan() }, enabled = !vm.busy) { Text("Show all") }
                    }
                    if (!calls) {
                        FilterChip(
                            selected = vm.includeCalls,
                            onClick = { toggleCalls(!vm.includeCalls) },
                            label = { Text("Also search call history") },
                        )
                    }
                }
            }

            if (vm.busy) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(vm.busyText, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            vm.status?.let { s ->
                item {
                    Card(
                        Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Result", style = MaterialTheme.typography.titleSmall)
                            Text(s, style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { vm.status = null }) { Text("Dismiss") }
                        }
                    }
                }
            }

            items(vm.notes) { n ->
                Text("⚠ $n", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }

            val groups = vm.groups
            if (calls && groups != null && groups.isEmpty()) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("No calls found", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "• Try the number instead of the name (even just the last 5 digits).\n" +
                                    "• WhatsApp, Telegram etc. calls are kept inside those apps — delete them there.\n" +
                                    "• If you see it under \"Recents\" in a different dialer app, that app may keep its own list.",
                            )
                        }
                    }
                }
            }
            if (!calls && groups != null && groups.isEmpty()) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Not found anywhere in Android's contact storage", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "If you still see it, it is probably not a real contact:\n" +
                                    "• a name in your recent calls — switch on \"Also search call history\"\n" +
                                    "• a name shown by a caller-ID app (Truecaller etc.) or by WhatsApp/Telegram inside that app\n" +
                                    "• only in your Google account online — check contacts.google.com\n" +
                                    "• spelled differently — try part of the number instead (e.g. last 5 digits)",
                            )
                        }
                    }
                }
            }
            if (!groups.isNullOrEmpty()) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (calls) {
                                "${groups.size} contact(s), ${groups.sumOf { g -> g.entries.sumOf { it.callIds.size } }} calls"
                            } else {
                                "${groups.size} contact(s), ${groups.sumOf { it.entries.size }} stored copies"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            val cm = ctx.getSystemService(ClipboardManager::class.java)
                            cm.setPrimaryClip(ClipData.newPlainText("Contact Doctor report", vm.report()))
                            Toast.makeText(ctx, "Report copied", Toast.LENGTH_SHORT).show()
                        }) { Text("Copy report") }
                    }
                }
                items(groups, key = { g -> g.entries.first().key }) { g ->
                    GroupCard(g, vm.busy, onConfirm = { confirm = it }, vm = vm)
                }
            }
        }
    }

    confirm?.let { c ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(c.title) },
            text = { Text(c.text) },
            confirmButton = {
                TextButton(onClick = { confirm = null; c.action() }) {
                    Text(c.button, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun GroupCard(g: Group, busy: Boolean, onConfirm: (Confirm) -> Unit, vm: MainViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val callGroup = g.entries.all { it.kind == Kind.CALL_LOG }
            val callCount = g.entries.sumOf { it.callIds.size }
            Text(g.title, style = MaterialTheme.typography.titleLarge)
            Text(
                if (callGroup) {
                    "$callCount call${if (callCount == 1) "" else "s"} in call history" +
                        if (g.entries.size > 1) " with ${g.entries.size} numbers" else ""
                } else {
                    "Stored in ${g.entries.size} place${if (g.entries.size == 1) "" else "s"}" +
                        if (g.entries.size > 1) " — it only disappears when every copy is gone." else ""
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            g.entries.forEach { e -> EntryCard(e, busy, onConfirm, vm) }
            val leftovers = g.entries.count { it.markedDeleted }
            if (leftovers > 0) {
                OutlinedButton(
                    onClick = {
                        onConfirm(
                            Confirm(
                                "Purge $leftovers leftover cop${if (leftovers == 1) "y" else "ies"}?",
                                "These are already marked deleted, but the app that owns them never finished. Purge wipes " +
                                    "them from the phone's contacts database now:\n" +
                                    g.entries.filter { it.markedDeleted }.joinToString("\n") { "• ${it.where}" },
                                "Purge",
                            ) { vm.purgeLeftovers(g) },
                        )
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Purge leftovers ($leftovers)") }
            }
            if (g.entries.size > 1 && leftovers < g.entries.size) {
                Button(
                    onClick = {
                        onConfirm(
                            if (callGroup) {
                                Confirm(
                                    "Delete all $callCount calls with \"${g.title}\"?",
                                    "Removes them from call history:\n" + g.entries.joinToString("\n") { "• ${it.numbers.first()} — ${it.callIds.size} call(s)" } +
                                        "\n\nThe saved contact is not touched. Deleted calls cannot be restored.",
                                    "Delete calls",
                                ) { vm.deleteEverywhere(g) }
                            } else {
                                Confirm(
                                    "Delete \"${g.title}\" everywhere?",
                                    "Deletes all ${g.entries.size} copies:\n" + g.entries.joinToString("\n") { "• ${it.where}" } +
                                        "\n\nThis cannot be undone on the phone.",
                                    "Delete all",
                                ) { vm.deleteEverywhere(g) }
                            },
                        )
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (callGroup) "Delete all $callCount calls" else "Delete from every place") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EntryCard(e: Entry, busy: Boolean, onConfirm: (Confirm) -> Unit, vm: MainViewModel) {
    val ctx = LocalContext.current
    var details by remember(e.key) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(6.dp), color = tagColor(e.kind)) {
                    Text(
                        e.kind.tag, color = Color.White, style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(e.where, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            }
            if (e.markedDeleted) {
                Text("Marked deleted but never removed", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
            }
            if (e.readOnly) {
                Text("Read-only account", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
            }
            Text(e.name.ifBlank { "(no name)" }, style = MaterialTheme.typography.bodyLarge)
            (e.numbers + e.emails).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (e.diagnosis.isNotBlank()) Text(e.diagnosis, style = MaterialTheme.typography.bodyMedium)

            if (e.kind == Kind.CALL_LOG) {
                // The call list is what the user is deleting, so show it directly.
                e.facts.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            } else {
                TextButton(onClick = { details = !details }, contentPadding = PaddingValues(0.dp)) {
                    Text(if (details) "Hide technical details" else "Technical details")
                }
                if (details) {
                    e.facts.forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(
                    onClick = {
                        onConfirm(
                            if (e.kind == Kind.CALL_LOG) {
                                Confirm(
                                    "Delete ${e.callIds.size} call(s)?",
                                    "Removes every call with ${e.numbers.first()}${e.name.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""} " +
                                        "from call history. The saved contact is not touched. Deleted calls cannot be restored.",
                                    "Delete calls",
                                ) { vm.delete(e) }
                            } else {
                                Confirm("Delete this copy?", "Deletes \"${e.name.ifBlank { e.numbers.firstOrNull().orEmpty() }}\" from:\n${e.where}", "Delete") { vm.delete(e) }
                            },
                        )
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(if (e.kind == Kind.CALL_LOG) "Delete ${e.callIds.size} call${if (e.callIds.size == 1) "" else "s"}" else "Delete") }

                if (e.isRaw) {
                    OutlinedButton(
                        onClick = { onConfirm(Confirm("Purge this copy?", purgeWarning(e), "Purge") { vm.purge(e) }) },
                        enabled = !busy,
                    ) { Text("Purge") }
                }
                if (e.syncable) {
                    OutlinedButton(onClick = { vm.setSync(e, e.syncOn != true) }, enabled = !busy) {
                        Text(if (e.syncOn == true) "Pause sync" else "Turn sync on")
                    }
                    OutlinedButton(onClick = { vm.syncNow(e) }, enabled = !busy) { Text("Sync now") }
                }
                if (e.accountType != null) {
                    TextButton(onClick = { openIntent(ctx, Intent(Settings.ACTION_SYNC_SETTINGS)) }) { Text("Accounts") }
                }
            }
        }
    }
}

private fun purgeWarning(e: Entry): String = buildString {
    append("Purge wipes this copy straight out of the phone's contacts database, acting as ${e.owner} itself, ")
    append("without the usual \"waiting for sync\" step.")
    if (e.syncable && !e.markedDeleted) {
        append("\n\nBecause ${e.owner} keeps its own copy, it will be added back on the next sync. ")
        append("Prefer Delete first; use Purge after Pause sync, or after deleting it in ${e.owner} too.")
    }
}

private fun tagColor(k: Kind): Color = when (k) {
    Kind.DEVICE -> Color(0xFF2E7D32)
    Kind.GOOGLE -> Color(0xFF1A73E8)
    Kind.VENDOR_CLOUD -> Color(0xFFEF6C00)
    Kind.MESSENGER -> Color(0xFF00897B)
    Kind.OTHER_APP -> Color(0xFF6D4C41)
    Kind.SIM_ACCOUNT, Kind.SIM_CARD -> Color(0xFF8E24AA)
    Kind.PROFILE -> Color(0xFF3949AB)
    Kind.CALL_LOG -> Color(0xFF546E7A)
}

private fun openAppSettings(ctx: Context) =
    openIntent(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))

private fun openIntent(ctx: Context, i: Intent) {
    runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(ctx, "Could not open settings", Toast.LENGTH_SHORT).show() }
}
