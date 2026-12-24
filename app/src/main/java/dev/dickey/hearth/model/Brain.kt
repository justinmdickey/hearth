package dev.dickey.hearth.model

interface BrainItem { val id: String }

/** One thing it remembers. [text] is the memory itself, [group] its type (preference, fact, person, project, reference). */
data class Fact(override val id: String, val text: String, val group: String = "fact", val name: String = "", val description: String = "") : BrainItem

data class Skill(override val id: String, val name: String, val description: String = "", val body: String = "", val enabled: Boolean = true) : BrainItem

enum class Tell(val label: String, val wire: String) {
    Always("Always", "always"), OnlyProblems("Only if something is wrong", "problems");
    companion object { fun fromWire(s: String?) = entries.firstOrNull { it.wire == s } ?: Always }
}

data class Automation(
    override val id: String,
    val name: String,
    /** Human text from the server ("Weekdays at 8:00 AM"); read-only. */
    val whenText: String = "",
    /** 5-field cron. This is what is edited. */
    val schedule: String = "",
    val prompt: String = "",
    val tell: Tell = Tell.Always,
    val enabled: Boolean = false,
    val failed: Boolean = false,
    /** The automation's own chat; null until its first run. */
    val chatId: String? = null,
    /** Happens once, at a time: [schedule] is empty and [whenText] says when, or that it is done. */
    val once: Boolean = false,
    /** It has happened. */
    val done: Boolean = false,
    /** Only a reminder: [prompt] is what it says, and nothing runs. */
    val remind: Boolean = false,
) : BrainItem

/** A plain markdown note: the server's Knowledge. */
data class Note(override val id: String, val name: String, val description: String = "", val body: String = "") : BrainItem

/** One commit of the brain repo. [byAgent] is true when the agent made it. */
data class Change(val commit: String, val date: String, val author: String, val message: String) {
    val byAgent get() = author == "Agent"
}

/** What the agent may reach. [key] is the server's name for the switch. Only [real] ones can be turned on and off. */
enum class Access(val key: String, val label: String, val real: Boolean, val note: String? = null) {
    Web("web", "Web", true),
    Shell("shell", "Shell and files", true),
    HomeAssistant("home_assistant", "Home Assistant", true, "Separate from the connection"),
    HomelabRead("homelab_read", "Homelab, read only", false),
    HomelabAdmin("homelab_admin", "Homelab, admin", false),
}

/** Home Assistant, as the server sees it. The token is never here: the server never returns it. */
data class HaStatus(val connected: Boolean, val url: String, val user: String?, val error: String?)

/** One thing the agent wants to do and is waiting on you for. */
enum class ApprovalStatus { Pending, Allowed, Denied, Expired }

data class ApprovalCard(
    val id: String,
    /** Plain words after "Hearth wants to". */
    val summary: String,
    /** The exact command or call. */
    val detail: String = "",
    val status: ApprovalStatus = ApprovalStatus.Pending,
    /** Key of the last transcript item when it was raised: the card is drawn right after it. null = at the end. */
    val after: String? = null,
    /** True when [detail] is not the whole thing that runs (the server cut it, or an older server may have). Then there is no Allow. */
    val truncated: Boolean = false,
    /** Characters in the whole thing, when the server says. */
    val detailLength: Int? = null,
    /** The tool that asks ("bash"), when the server says. */
    val tool: String? = null,
    /** Set when a connector of the Claude account asks: which one and which of its tools. */
    val connector: ConnectorAsk? = null,
    /** An answer that takes more than one step is on its way: no button works until it is through. */
    val busy: Boolean = false,
)
