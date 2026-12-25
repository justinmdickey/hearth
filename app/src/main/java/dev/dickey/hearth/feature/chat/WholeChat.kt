package dev.dickey.hearth.feature.chat

import kotlinx.serialization.json.JsonObject

/** Putting the oldest part of a chat above the part that is on screen. Pure. */
object WholeChat {
    /**
     * The whole transcript: [old] (the messages before), then [entries] (the stored ones that were here), then what only [now] knows:
     * an answer that is being written, a message on its way, how a step went.
     */
    fun join(old: Transcript, entries: List<JsonObject>, now: Transcript): Transcript {
        var all = old
        entries.forEach { all = TranscriptReducer.applyEntry(all, it) }
        val mine = now.items.associateBy { it.key }
        // An older version of a message is not in the chat, also where only the older part says that it is one.
        val gone = all.rewinds.values.flatMapTo(HashSet()) { r -> r.items.map { it.key } }
        val items = ArrayList(all.items.map { i ->
            val m = mine[i.key]
            when (i) {
                is StepItem -> m ?: i
                is AssistantItem -> if ((m as? AssistantItem)?.streaming == true) m else i
                is UserItem -> if (m is UserItem && i.images.isEmpty()) i.copy(images = m.images) else i
                else -> i
            }
        })
        val at = HashMap<String, Int>(); items.forEachIndexed { n, i -> at[i.key] = n }
        // Each of the others stands after the one it stood after.
        val after = LinkedHashMap<Int, ArrayList<ChatItem>>(); var last = old.items.size - 1
        now.items.forEach { i -> val n = at[i.key]; if (n != null) last = n else if (i.key !in gone) after.getOrPut(last) { ArrayList() } += i }
        val out = ArrayList<ChatItem>(items.size + after.values.sumOf { it.size })
        after[-1]?.let { out += it }
        items.forEachIndexed { n, i -> out += i; after[n]?.let { out += it } }
        return now.copy(items = out, rewinds = now.rewinds + all.rewinds, undone = now.undone + all.undone, nextVersion = now.nextVersion ?: all.nextVersion)
    }

    /** The "Live" lines count items: they keep theirs. */
    fun marks(marks: List<LiveMark>, was: List<ChatItem>, now: List<ChatItem>): List<LiveMark> = marks.map { m ->
        val key = was.getOrNull(m.index)?.key
        val at = if (key == null) -1 else now.indexOfFirst { it.key == key }
        if (at < 0) m.copy(index = m.index + now.size - was.size) else m.copy(index = at)
    }

    /**
     * What the search may say about the whole chat. [own]: the part the chat runs in. [parts]: how many of its earlier parts (other
     * engines) are here; null when it has none. [waited]: long enough for them to have come.
     */
    fun older(own: FindLogic.Older, chat: ChatState, parts: Int?, online: Boolean, waited: Boolean): FindLogic.Older = when {
        !chat.attached && online && !chat.failed -> FindLogic.Older.Searching
        own != FindLogic.Older.Done -> if (chat.attached) own else FindLogic.Older.Failed
        parts == 0 -> if (waited || !chat.attached) FindLogic.Older.Failed else FindLogic.Older.Searching
        parts != null && chat.historyTitles.any { it.endsWith(NOT_LOADED) } -> FindLogic.Older.Failed
        !chat.attached -> FindLogic.Older.Saved
        else -> FindLogic.Older.Done
    }

    /** At the end of the name of an earlier part that could not be read. */
    const val NOT_LOADED = "couldn\u2019t be loaded"
}
