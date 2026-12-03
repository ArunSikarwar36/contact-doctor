package app.contactdoctor

/** Where a copy of a contact lives. Order = display order inside a group. */
enum class Kind(val tag: String) {
    DEVICE("Phone storage"),
    GOOGLE("Google account"),
    VENDOR_CLOUD("Phone-maker cloud"),
    MESSENGER("App account"),
    OTHER_APP("Other account"),
    SIM_ACCOUNT("SIM copy"),
    SIM_CARD("SIM card"),
    PROFILE("Your \"Me\" card"),
    CALL_LOG("Call history"),
}

/** One copy of the contact found somewhere on the phone. */
data class Entry(
    val key: String,
    val kind: Kind,
    val name: String,
    val numbers: List<String>,
    val emails: List<String>,
    /** Human description of the storage place, e.g. "Google · me@gmail.com". */
    val where: String,
    /** Name of the app/account that owns it, e.g. "WhatsApp". */
    val owner: String,
    /** Plain-language reason why it may refuse to go away. */
    val diagnosis: String,
    /** Technical facts for the "details" section and the report. */
    val facts: List<String>,
    val rawId: Long? = null,
    val contactId: Long? = null,
    val accountName: String? = null,
    val accountType: String? = null,
    val dataSet: String? = null,
    val isProfile: Boolean = false,
    val markedDeleted: Boolean = false,
    val readOnly: Boolean = false,
    /** The owning account has a contacts sync adapter (its sync can be paused / triggered). */
    val syncable: Boolean = false,
    val syncOn: Boolean? = null,
    val simSubId: Int? = null,
    val simRecord: Int? = null,
    val callIds: List<Long> = emptyList(),
) {
    val isRaw: Boolean get() = rawId != null
}

/** All copies that belong to the same person. */
data class Group(val title: String, val entries: List<Entry>)

class ScanResult(val groups: List<Group>, val notes: List<String>)
