package app.contactdoctor

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.SyncAdapterType
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Profile
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.RawContactsEntity
import android.provider.SimPhonebookContract
import android.provider.SimPhonebookContract.SimRecords
import androidx.annotation.RequiresApi

/**
 * Looks for a contact in every place Android keeps one:
 *  - raw contacts in the contacts database (one per account: phone, Google, WhatsApp, Mi Cloud, SIM copy, ...),
 *    including rows already marked deleted that their owner never finished removing,
 *  - the user's own "Me" profile,
 *  - the SIM card itself,
 *  - optionally the call history (which keeps the cached name of a number).
 * and deletes a copy in the way that place needs.
 */
class Scanner(private val ctx: Context) {
    private val cr: ContentResolver = ctx.contentResolver

    // ---------------------------------------------------------------- scanning

    fun scan(query: String, includeCalls: Boolean): ScanResult {
        val notes = mutableListOf<String>()
        val owners = owners()
        val adapters = contactSyncAdapters()
        val masterSync = runCatching { ContentResolver.getMasterSyncAutomatically() }.getOrDefault(true)
        if (!masterSync) {
            notes += "Auto-sync is OFF for the whole phone. Deleting a synced contact (Google, Mi Cloud, ...) can't reach " +
                "its account until auto-sync is back on, and the server copy may bring it back later."
        }
        val m = Matcher(query)
        val entries = mutableListOf<Entry>()

        val raws = readRaws(RawContacts.CONTENT_URI, RawContactsEntity.CONTENT_URI, profile = false, notes) +
            readRaws(Profile.CONTENT_RAW_CONTACTS_URI, RawContactsEntity.PROFILE_CONTENT_URI, profile = true, notes)
        raws.filter { m.hit(listOfNotNull(it.name) + it.names, it.phones, it.emails) }
            .mapTo(entries) { rawEntry(it, owners, adapters, masterSync) }

        readSim(notes).filterTo(entries) { m.hit(listOf(it.name), it.numbers, emptyList()) }
        if (includeCalls) readCalls(notes).filterTo(entries) { m.hit(listOf(it.name), it.numbers, emptyList()) }

        return ScanResult(group(entries), notes)
    }

    private class Owner(val label: String, val pkg: String)

    /** Account type -> app that registered it (label from the app itself, e.g. "WhatsApp"). */
    private fun owners(): Map<String, Owner> = runCatching {
        val pm = ctx.packageManager
        AccountManager.get(ctx).authenticatorTypes.associate { d ->
            val label = runCatching { pm.getResourcesForApplication(d.packageName).getString(d.labelId) }.getOrNull()
                ?: runCatching { pm.getApplicationLabel(pm.getApplicationInfo(d.packageName, 0)).toString() }.getOrNull()
                ?: d.packageName
            d.type to Owner(label, d.packageName)
        }
    }.getOrDefault(emptyMap())

    private fun contactSyncAdapters(): Map<String, SyncAdapterType> = runCatching {
        ContentResolver.getSyncAdapterTypes()
            .filter { it.authority == ContactsContract.AUTHORITY }
            .associateBy { it.accountType }
    }.getOrDefault(emptyMap())

    private class Raw(
        val id: Long,
        val contactId: Long?,
        val name: String?,
        val acctName: String?,
        val acctType: String?,
        val dataSet: String?,
        val deleted: Boolean,
        val dirty: Boolean,
        val sourceId: String?,
        val profile: Boolean,
    ) {
        val phones = LinkedHashSet<String>()
        val emails = LinkedHashSet<String>()
        val names = LinkedHashSet<String>()
    }

    private fun readRaws(rawUri: Uri, entityUri: Uri, profile: Boolean, notes: MutableList<String>): List<Raw> {
        val map = LinkedHashMap<Long, Raw>()
        try {
            cr.query(
                rawUri,
                arrayOf(
                    RawContacts._ID, RawContacts.CONTACT_ID, RawContacts.DISPLAY_NAME_PRIMARY,
                    RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE, RawContacts.DATA_SET,
                    RawContacts.DELETED, RawContacts.DIRTY, RawContacts.SOURCE_ID,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    map[id] = Raw(
                        id, c.longOrNull(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5),
                        c.getInt(6) != 0, c.getInt(7) != 0, c.getString(8), profile,
                    )
                }
            }
            if (map.isEmpty()) return emptyList()
            cr.query(
                entityUri,
                arrayOf(RawContactsEntity._ID, RawContactsEntity.MIMETYPE, RawContactsEntity.DATA1),
                "${RawContactsEntity.MIMETYPE} IN (?,?,?)",
                arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, StructuredName.CONTENT_ITEM_TYPE),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val r = map[c.getLong(0)] ?: continue
                    val v = c.getString(2)?.trim().orEmpty()
                    if (v.isEmpty()) continue
                    when (c.getString(1)) {
                        Phone.CONTENT_ITEM_TYPE -> r.phones += v
                        Email.CONTENT_ITEM_TYPE -> r.emails += v
                        else -> r.names += v
                    }
                }
            }
        } catch (e: Exception) {
            notes += "Could not read ${if (profile) "your profile card" else "the contacts database"}: ${e.message}"
        }
        return map.values.toList()
    }

    private fun rawEntry(r: Raw, owners: Map<String, Owner>, adapters: Map<String, SyncAdapterType>, masterSync: Boolean): Entry {
        val type = r.acctType
        val kind = if (r.profile) Kind.PROFILE else kindFor(type)
        val owner = type?.let { owners[it] }
        val label = owner?.label ?: KNOWN_LABELS[type] ?: type ?: "This phone"
        val adapter = type?.let { adapters[it] }
        val syncable = adapter != null && !r.acctName.isNullOrBlank()
        val readOnly = adapter != null && !adapter.supportsUploading()
        val syncOn = if (!syncable) null else runCatching {
            masterSync && ContentResolver.getSyncAutomatically(Account(r.acctName, type), ContactsContract.AUTHORITY)
        }.getOrNull()
        val where = when {
            r.profile -> "Your own profile card (\"Me\")"
            type == null -> "This phone only (no account)"
            r.acctName.isNullOrBlank() || r.acctName == type -> label
            else -> "$label · ${r.acctName}"
        }
        val facts = buildList {
            add("Account type: ${type ?: "none (local)"}" + (owner?.let { " — app ${it.pkg}" } ?: ""))
            add("Account name: ${r.acctName ?: "none"}")
            add("Raw contact #${r.id}" + (r.contactId?.let { ", shown as contact #$it" } ?: ", not part of any visible contact"))
            if (r.dataSet != null) add("Data set: ${r.dataSet}")
            if (r.deleted) add("Marked deleted: YES (waiting for its owner to remove it)")
            if (r.dirty) add("Has local changes not yet synced")
            if (r.sourceId != null) add("Server id: ${r.sourceId}")
            if (adapter == null && type != null) add("No contacts sync adapter for this account type")
            if (readOnly) add("Read-only account (contacts apps hide Delete)")
            syncOn?.let { add("Contact sync for this account: ${if (it) "ON" else "OFF"}") }
        }
        return Entry(
            key = "raw-${if (r.profile) "p" else ""}${r.id}",
            kind = kind,
            name = r.name ?: r.names.firstOrNull().orEmpty(),
            numbers = r.phones.toList(),
            emails = r.emails.toList(),
            where = where,
            owner = label,
            diagnosis = diagnose(kind, label, r, readOnly, syncOn),
            facts = facts,
            rawId = r.id,
            contactId = r.contactId,
            accountName = r.acctName,
            accountType = type,
            dataSet = r.dataSet,
            isProfile = r.profile,
            markedDeleted = r.deleted,
            readOnly = readOnly,
            syncable = syncable,
            syncOn = syncOn,
        )
    }

    private fun diagnose(kind: Kind, label: String, r: Raw, readOnly: Boolean, syncOn: Boolean?): String {
        val parts = mutableListOf<String>()
        if (r.deleted) {
            parts += "Already marked as deleted, but $label never finished removing it (normally done on its next sync). " +
                "Some phones still show it. Purge wipes it from the phone right now."
        }
        parts += when (kind) {
            Kind.PROFILE -> "This is your own \"Me\" profile card, not a normal contact, so the Contacts app won't delete it. Delete here removes it."
            Kind.DEVICE -> if (r.acctType == null) {
                "Saved only on this phone, not in any account. Delete removes it for good."
            } else {
                "Saved in the phone's own contact storage ($label). Delete should remove it; if it stays, use Purge."
            }
            Kind.GOOGLE -> "Synced with the Google account ${r.acctName}. Deleting here is sent to Google on the next sync. " +
                "If it keeps coming back, delete it at contacts.google.com (check \"Other contacts\" and Trash too)."
            Kind.SIM_ACCOUNT -> "The phone's copy of a contact stored on the SIM card. The phone copies it again from the SIM " +
                "after every restart or SIM swap, so also delete the \"SIM card\" entry (shown if the SIM could be read)."
            Kind.MESSENGER -> "Created by $label for people in your contacts who use it. Contacts apps treat it as read-only, " +
                "and $label adds it back while that number is in its list. Delete or Purge it here, then Pause sync for $label " +
                "(or remove $label in Settings › Accounts) so it isn't recreated."
            Kind.VENDOR_CLOUD -> "Synced with $label. Its cloud copy can put it back after you delete it. Delete here and let it " +
                "sync; if it returns, delete it in $label's website/app too, or Pause sync and Purge."
            Kind.OTHER_APP -> "Belongs to the account \"$label\". " +
                (if (readOnly) "It is read-only, which is why contacts apps hide Delete. " else "") +
                "If it returns after deleting, that app is adding it back — Pause its sync or remove its account."
            Kind.SIM_CARD, Kind.CALL_LOG -> ""
        }
        if (syncOn == false && (kind == Kind.GOOGLE || kind == Kind.VENDOR_CLOUD) && !r.deleted) {
            parts += "Sync for this account is OFF, so a delete never reaches the server — turn sync on after deleting, " +
                "otherwise the contact can come back later."
        }
        return parts.filter { it.isNotBlank() }.joinToString("\n\n")
    }

    // SIM card ---------------------------------------------------------------

    private fun readSim(notes: MutableList<String>): List<Entry> {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                return readSimModern()
            } catch (e: Exception) {
                notes += "SIM card could not be read (${e.javaClass.simpleName}: ${e.message}). Trying the old method."
            }
        }
        return try {
            readSimLegacy()
        } catch (e: Exception) {
            notes += "SIM card contacts could not be read on this phone (${e.message}). If you think it is on the SIM, " +
                "move the SIM to another phone and delete it there, or use your phone's \"SIM contacts\" screen."
            emptyList()
        }
    }

    @RequiresApi(31)
    private fun readSimModern(): List<Entry> {
        val ef = SimPhonebookContract.ElementaryFiles.EF_ADN
        val subs = sortedSetOf<Int>()
        cr.query(
            SimPhonebookContract.ElementaryFiles.CONTENT_URI,
            arrayOf(SimPhonebookContract.ElementaryFiles.SUBSCRIPTION_ID, SimPhonebookContract.ElementaryFiles.EF_TYPE),
            null, null, null,
        )?.use { c -> while (c.moveToNext()) if (c.getInt(1) == ef) subs += c.getInt(0) }
        val out = mutableListOf<Entry>()
        for (sub in subs) {
            cr.query(
                SimRecords.getContentUri(sub, ef),
                arrayOf(SimRecords.RECORD_NUMBER, SimRecords.NAME, SimRecords.PHONE_NUMBER),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getInt(0)
                    out += simEntry("sim-$sub-$n", c.getString(1).orEmpty(), c.getString(2).orEmpty(), "SIM card (subscription $sub, record $n)", sub, n)
                }
            }
        }
        return out
    }

    private fun readSimLegacy(): List<Entry> {
        val out = mutableListOf<Entry>()
        cr.query(LEGACY_SIM, null, null, null, null)?.use { c ->
            val ni = c.getColumnIndex("name")
            val nu = c.getColumnIndex("number")
            while (c.moveToNext()) {
                val name = if (ni >= 0) c.getString(ni).orEmpty() else ""
                val num = if (nu >= 0) c.getString(nu).orEmpty() else ""
                out += simEntry("simlegacy-$name-$num", name, num, "SIM card", null, null)
            }
        }
        return out
    }

    private fun simEntry(key: String, name: String, number: String, where: String, sub: Int?, record: Int?) = Entry(
        key = key, kind = Kind.SIM_CARD, name = name, numbers = listOfNotNull(number.ifBlank { null }), emails = emptyList(),
        where = where, owner = "SIM card",
        diagnosis = "Stored on the SIM card itself. Phones keep re-importing SIM contacts, so a contact deleted from the " +
            "Contacts app comes back until this SIM record is deleted.",
        facts = listOfNotNull("SIM record: ${record ?: "unknown (old SIM method)"}", sub?.let { "Subscription id: $it" }),
        simSubId = sub, simRecord = record,
    )

    // Call history -------------------------------------------------------------

    /**
     * Call-history-only search. Calls are matched by the name stored in the call log, by number, and by the numbers of
     * saved contacts whose name matches (the call log often has no name stored).
     */
    fun scanCalls(query: String): ScanResult {
        val notes = mutableListOf<String>()
        val q = query.trim()
        val nameByNumber = HashMap<String, String>()
        if (q.isNotEmpty()) {
            try {
                cr.query(Phone.CONTENT_URI, arrayOf(Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0).orEmpty()
                        val t = tail(c.getString(1).orEmpty())
                        if (t.length >= 6 && name.contains(q, ignoreCase = true)) nameByNumber[t] = name
                    }
                }
            } catch (e: SecurityException) {
                notes += "Contacts access is off, so calls are found only by number or by the name saved in call history."
            }
        }
        val m = Matcher(q)
        val entries = readCalls(notes, nameByNumber).filter { e ->
            tail(e.numbers.firstOrNull().orEmpty()) in nameByNumber || m.hit(listOf(e.name), e.numbers, emptyList())
        }
        return ScanResult(group(entries), notes)
    }

    private fun readCalls(notes: MutableList<String>, names: Map<String, String> = emptyMap()): List<Entry> {
        class Calls(val number: String) {
            val ids = mutableListOf<Long>()
            var name: String? = null
            val lines = mutableListOf<String>()
        }
        val byNumber = LinkedHashMap<String, Calls>()
        val fmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        try {
            cr.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.DURATION,
                ),
                null, null, "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val num = c.getString(1).orEmpty()
                    val k = tail(num).ifEmpty { num }
                    val calls = byNumber.getOrPut(k) { Calls(num) }
                    calls.ids += c.getLong(0)
                    if (calls.name.isNullOrBlank()) calls.name = c.getString(2)
                    if (calls.lines.size < 15) {
                        val secs = c.getLong(5)
                        calls.lines += "${fmt.format(java.util.Date(c.getLong(3)))} · ${callType(c.getInt(4))}" +
                            if (secs > 0) " · ${secs / 60}m ${secs % 60}s" else ""
                    }
                }
            }
        } catch (e: Exception) {
            notes += "Call history could not be read: ${e.message}"
        }
        return byNumber.map { (k, v) ->
            val n = v.ids.size
            Entry(
                key = "calls-$k", kind = Kind.CALL_LOG,
                name = v.name?.takeIf { it.isNotBlank() } ?: names[k].orEmpty(),
                numbers = listOf(v.number.ifBlank { "Private / unknown number" }), emails = emptyList(),
                where = "Call history · $n call${if (n == 1) "" else "s"}", owner = "Phone app",
                diagnosis = "Delete removes ${if (n == 1) "this call" else "these $n calls"} from your call history. " +
                    "The saved contact itself is not touched.",
                facts = v.lines + if (n > v.lines.size) listOf("… and ${n - v.lines.size} older") else emptyList(),
                callIds = v.ids,
            )
        }
    }

    private fun callType(t: Int) = when (t) {
        CallLog.Calls.INCOMING_TYPE -> "Incoming"
        CallLog.Calls.OUTGOING_TYPE -> "Outgoing"
        CallLog.Calls.MISSED_TYPE -> "Missed"
        CallLog.Calls.VOICEMAIL_TYPE -> "Voicemail"
        CallLog.Calls.REJECTED_TYPE -> "Rejected"
        CallLog.Calls.BLOCKED_TYPE -> "Blocked"
        else -> "Call"
    }

    // Grouping -----------------------------------------------------------------

    private fun group(entries: List<Entry>): List<Group> {
        val groups = mutableListOf<MutableList<Entry>>()
        val byContact = HashMap<Long, MutableList<Entry>>()
        for (e in entries) {
            val id = e.contactId ?: continue
            byContact.getOrPut(id) { mutableListOf<Entry>().also { groups += it } } += e
        }
        for (e in entries.filter { it.contactId == null }) {
            val g = groups.firstOrNull { g -> g.any { related(it, e) } }
            if (g != null) g += e else groups += mutableListOf(e)
        }
        return groups.map { g ->
            val title = g.firstOrNull { it.kind != Kind.CALL_LOG && it.name.isNotBlank() }?.name
                ?: g.first().name.ifBlank { g.first().numbers.firstOrNull() ?: "(no name)" }
            Group(title, g.sortedBy { it.kind.ordinal })
        }.sortedBy { it.title.lowercase() }
    }

    private fun related(a: Entry, b: Entry): Boolean {
        val nums = a.numbers.map(::tail).filter { it.length >= 6 }.toSet()
        if (b.numbers.any { tail(it) in nums }) return true
        return a.name.isNotBlank() && a.name.trim().equals(b.name.trim(), ignoreCase = true)
    }

    // ---------------------------------------------------------------- actions

    /** The same delete a contacts app does (for synced accounts the owner finishes it on its next sync). */
    fun delete(e: Entry): String = when (e.kind) {
        Kind.SIM_CARD -> deleteSim(e)
        Kind.CALL_LOG -> {
            val n = e.callIds.chunked(500).sumOf { ids ->
                cr.delete(CallLog.Calls.CONTENT_URI, "${CallLog.Calls._ID} IN (${ids.joinToString(",")})", null)
            }
            "Call history: $n call(s) deleted"
        }
        else -> {
            val n = cr.delete(rawUri(e), null, null)
            if (n > 0) "Delete done: ${e.where}" else "The contacts database refused to delete it: ${e.where}"
        }
    }

    /** Removes the row immediately, acting as the account's own sync adapter (no "marked deleted" stage). */
    fun purge(e: Entry): String {
        val b = rawUri(e).buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true")
        if (e.accountName != null && e.accountType != null) {
            b.appendQueryParameter(RawContacts.ACCOUNT_NAME, e.accountName)
            b.appendQueryParameter(RawContacts.ACCOUNT_TYPE, e.accountType)
            e.dataSet?.let { b.appendQueryParameter(RawContacts.DATA_SET, it) }
        }
        val n = cr.delete(b.build(), null, null)
        return if (n > 0) "Purged from the phone's contacts database: ${e.where}" else "Purge removed nothing: ${e.where}"
    }

    private fun deleteSim(e: Entry): String {
        val n = if (Build.VERSION.SDK_INT >= 31 && e.simSubId != null && e.simRecord != null) {
            cr.delete(
                SimRecords.getItemUri(e.simSubId, SimPhonebookContract.ElementaryFiles.EF_ADN, e.simRecord),
                null, null,
            )
        } else {
            val name = e.name.replace("'", "''")
            val num = e.numbers.firstOrNull().orEmpty().replace("'", "''")
            cr.delete(LEGACY_SIM, "tag='$name' AND number='$num'", null)
        }
        return if (n > 0) "Deleted from the SIM card: ${e.name}" else "The SIM card refused to delete \"${e.name}\""
    }

    fun setSync(e: Entry, on: Boolean): String {
        val acct = Account(e.accountName!!, e.accountType!!)
        ContentResolver.setSyncAutomatically(acct, ContactsContract.AUTHORITY, on)
        if (on) requestSync(e.accountName!!, e.accountType!!)
        return "Contact sync for ${e.where} turned ${if (on) "ON" else "OFF"}"
    }

    fun requestSync(name: String, type: String) {
        val extras = Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
        }
        ContentResolver.requestSync(Account(name, type), ContactsContract.AUTHORITY, extras)
    }

    private fun rawUri(e: Entry): Uri =
        ContentUris.withAppendedId(if (e.isProfile) Profile.CONTENT_RAW_CONTACTS_URI else RawContacts.CONTENT_URI, e.rawId!!)

    companion object {
        private val LEGACY_SIM: Uri = Uri.parse("content://icc/adn")

        private val SIM_TYPE = Regex("(^|[._])(u?sim|icc|uim|ruim)\\d?([._]|$)")
        private val MESSENGERS = listOf(
            "com.whatsapp", "org.telegram", "com.viber", "org.thoughtcrime.securesms", "com.truecaller", "com.facebook",
            "com.skype", "com.imo", "com.linkedin", "com.google.android.apps.tachyon", "jp.naver.line", "com.kakao",
            "com.tencent", "com.snapchat", "ch.threema", "im.vector", "com.botim", "com.microsoft.teams",
        )
        private val VENDORS = listOf(
            "com.xiaomi", "com.miui", "com.osp.app.signin", "com.samsung", "com.huawei", "com.hihonor", "com.heytap",
            "com.oplus", "com.coloros", "com.oppo", "com.vivo", "com.bbk", "com.oneplus", "com.realme", "com.motorola",
            "com.transsion", "com.nothing",
        )
        private val DEVICE_HINTS = listOf("local", "phone", "device", "pcsc")
        private val KNOWN_LABELS = mapOf(
            "com.google" to "Google",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "com.viber.voip" to "Viber",
            "org.thoughtcrime.securesms" to "Signal",
            "com.truecaller" to "Truecaller",
            "com.xiaomi" to "Xiaomi Cloud",
            "com.osp.app.signin" to "Samsung account",
            "vnd.sec.contact.phone" to "Samsung phone storage",
            "vnd.sec.contact.sim" to "SIM (Samsung)",
            "com.google.android.apps.tachyon" to "Google Meet/Duo",
        )

        fun kindFor(type: String?): Kind {
            val t = type?.lowercase() ?: return Kind.DEVICE
            return when {
                t == "com.google" -> Kind.GOOGLE
                SIM_TYPE.containsMatchIn(t) -> Kind.SIM_ACCOUNT
                MESSENGERS.any { t.startsWith(it) } -> Kind.MESSENGER
                VENDORS.any { t.startsWith(it) } -> Kind.VENDOR_CLOUD
                DEVICE_HINTS.any { t.contains(it) } -> Kind.DEVICE
                else -> Kind.OTHER_APP
            }
        }
    }
}

/** Last 10 digits of a phone number — enough to ignore +91 / 0 prefixes and spacing. */
fun tail(number: String): String = number.filter(Char::isDigit).takeLast(10)

private fun Cursor.longOrNull(i: Int): Long? = if (isNull(i)) null else getLong(i)

private class Matcher(query: String) {
    private val q = query.trim()
    private val digits = q.filter(Char::isDigit).let { if (it.length > 10) it.takeLast(10) else it }
    private val numberQuery = digits.length >= 3 && q.none { it.isLetter() }

    fun hit(names: Collection<String>, numbers: Collection<String>, emails: Collection<String>): Boolean {
        if (q.isEmpty()) return true
        if (names.any { it.contains(q, ignoreCase = true) }) return true
        if (emails.any { it.contains(q, ignoreCase = true) }) return true
        return numberQuery && numbers.any { it.filter(Char::isDigit).contains(digits) }
    }
}
