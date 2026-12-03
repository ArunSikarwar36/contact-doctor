package app.contactdoctor

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Mode { CALLS, CONTACTS }

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val scanner = Scanner(app)

    var mode by mutableStateOf(Mode.CALLS)
        private set

    fun switchMode(m: Mode) {
        if (busy || m == mode) return
        mode = m
        groups = null
        notes = emptyList()
        status = null
    }

    var query by mutableStateOf("")
    var includeCalls by mutableStateOf(false)
    var groups by mutableStateOf<List<Group>?>(null)
        private set
    var notes by mutableStateOf<List<String>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    var busyText by mutableStateOf("")
        private set
    var status by mutableStateOf<String?>(null)

    private var lastQuery = ""

    fun scan() {
        if (busy) return
        lastQuery = query
        status = null
        viewModelScope.launch {
            busy = true; busyText = "Searching every place contacts are stored…"
            rescan()
            busy = false
        }
    }

    private suspend fun rescan() {
        val r = withContext(Dispatchers.IO) {
            if (mode == Mode.CALLS) scanner.scanCalls(lastQuery) else scanner.scan(lastQuery, includeCalls)
        }
        groups = r.groups
        notes = r.notes
    }

    fun delete(e: Entry) = act(listOf(e), "Deleting…", waitForSync = e.syncable) {
        listOf(scanner.delete(e)) + syncNowMsgs(listOf(e))
    }

    fun purge(e: Entry) = act(listOf(e), "Purging…") { listOf(scanner.purge(e)) }

    fun setSync(e: Entry, on: Boolean) = act(emptyList(), "Changing sync…") { listOf(scanner.setSync(e, on)) }

    fun syncNow(e: Entry) = act(listOf(e), "Syncing ${e.owner}…", waitForSync = true) { syncNowMsgs(listOf(e)) }

    /** Deletes every copy in the group the normal way, deletes SIM/call entries, then lets the accounts sync. */
    fun deleteEverywhere(g: Group) = act(g.entries, "Deleting from every place…", waitForSync = g.entries.any { it.syncable }) {
        g.entries.map { e -> runCatching { scanner.delete(e) }.getOrElse { "Failed (${e.where}): ${it.message}" } } +
            syncNowMsgs(g.entries)
    }

    /** Wipes copies that are marked deleted but whose owner never finished removing them. */
    fun purgeLeftovers(g: Group) {
        val left = g.entries.filter { it.markedDeleted }
        act(left, "Purging leftovers…") {
            left.map { e -> runCatching { scanner.purge(e) }.getOrElse { "Failed (${e.where}): ${it.message}" } }
        }
    }

    private fun syncNowMsgs(entries: List<Entry>): List<String> =
        entries.filter { it.syncable }.map { it.accountName!! to it.accountType!! }.distinct().map { (n, t) ->
            runCatching { scanner.requestSync(n, t); "Asked $n to sync" }.getOrElse { "Could not start sync for $n: ${it.message}" }
        }

    private fun act(targets: List<Entry>, text: String, waitForSync: Boolean = false, work: () -> List<String>) {
        if (busy) return
        viewModelScope.launch {
            busy = true; busyText = text
            val msgs = try {
                withContext(Dispatchers.IO) { work() }
            } catch (e: Exception) {
                listOf("Failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (waitForSync) {
                busyText = "Waiting for the account to sync, then checking again…"
                delay(8000)
            }
            rescan()
            val now = groups.orEmpty().flatMap { it.entries }.associateBy { it.key }
            val verify = targets.map { t ->
                val a = now[t.key]
                when {
                    a == null -> "✔ Gone: ${t.where}"
                    a.markedDeleted -> "… Marked deleted, waiting for ${t.owner} to finish (use Purge if it stays): ${t.where}"
                    else -> "✘ Still there: ${t.where} — see the explanation on its card"
                }
            }
            status = (msgs + verify).joinToString("\n")
            busy = false
        }
    }

    fun report(): String = buildString {
        appendLine("Contact Doctor report — search: \"$lastQuery\"")
        notes.forEach { appendLine("NOTE: $it") }
        groups.orEmpty().forEach { g ->
            appendLine()
            appendLine("== ${g.title} — ${g.entries.size} place(s)")
            g.entries.forEach { e ->
                appendLine("- [${e.kind.tag}] ${e.where}")
                appendLine("  name: ${e.name}; numbers: ${e.numbers.joinToString()}; emails: ${e.emails.joinToString()}")
                e.facts.forEach { appendLine("  $it") }
            }
        }
    }
}
