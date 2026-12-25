package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.reply.TexInline
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The words Find in chat looks through: what a message shows, one piece for each paragraph, cell or caption, in reading order. A
 * part of a layout this file does not know gives its title and label, so a new one is never quite silent. Pure; the desktop's is `find::words`.
 */
object FindWords {
    /** What a line of the chat says; empty for one that is not searched (work steps, dividers, cards that ask). */
    fun of(row: Row, live: (String) -> String = { it }): List<String> = when (row) {
        is Row.Message -> when (val m = row.item) {
            is UserItem -> if (m.automation != null) emptyList() else listOf(said(m.text)).filter { it.isNotBlank() }
            is AssistantItem -> answer(live(m.text))
            else -> emptyList()
        }
        is Row.Queued -> listOf(row.text).filter { it.isNotBlank() }
        else -> emptyList()
    }

    /** The person's own words as the bubble shows them. */
    fun said(text: String): String = Blocks18.splitFormAnswer(text)?.first ?: Ui18.splitChoiceAnswer(text)?.first ?: text

    fun answer(text: String): List<String> = blocks(Markdown.parse(text))

    /** The block of the answer that the piece number [piece] of [answer] is in. */
    fun blockOf(text: String, piece: Int): Int { var n = 0; return Markdown.parse(text).indexOfFirst { n += blocks(listOf(it)).size; n > piece } }

    /** What stands in a fold of an answer, and in one of a layout. */
    fun inDetails(body: String): List<String> = blocks(Markdown.parse(body, inDetails = true))
    fun inLayout(nodes: List<UiNode>, vars: Map<String, Double>): List<String> = nodes.flatMap { node(it, vars) }.map { it.trim() }

    private fun blocks(all: List<MdBlock>) = all.flatMap { b -> runCatching { block(b) }.getOrDefault(emptyList()).map { it.trim() }.filter { it.isNotEmpty() } }

    private fun plain(spans: List<Span>) = spans.joinToString("") { s -> s.math?.let { TexInline.of(it) } ?: s.text }

    private fun block(b: MdBlock): List<String> = when (b) {
        is MdBlock.Para -> listOf(plain(b.spans))
        is MdBlock.Heading -> listOf(plain(b.spans))
        is MdBlock.Item -> listOf(plain(b.spans))
        is MdBlock.Quote -> listOf(plain(b.spans))
        is MdBlock.Code -> listOf(b.text)
        MdBlock.Rule -> emptyList()
        is MdBlock.Table -> (listOf(b.header) + b.rows).flatMap { r -> r.map(::plain) }
        is MdBlock.Checklist -> b.items.map { plain(it.spans) }
        is MdBlock.Callout -> listOf(b.kind.label, plain(b.spans))
        is MdBlock.MathBlock -> listOf(TexInline.of(b.nodes))
        // Its words are drawn into a picture; the marks around them in the source are not what the person reads.
        is MdBlock.Mermaid -> emptyList()
        is MdBlock.Picture -> listOf(b.alt)
        is MdBlock.FileLink -> listOf(b.name)
        is MdBlock.Chart -> chart(b)
        is MdBlock.Card -> b.rows.flatMap { listOf(it.first, it.second) }
        is MdBlock.Calc -> b.inputs.map { it.name } + b.lines.flatMap { l -> l.parts.filterIsInstance<CalcPart.Text>().map { it.s } }
        is MdBlock.Artifact -> listOf(b.title)
        is ChoicesBlock -> listOfNotNull(b.question) + b.options
        is FormBlock -> listOf(b.title) + b.fields.flatMap { listOf(it.label) + it.options }
        is MapBlock -> listOfNotNull(b.place, b.address, b.from, b.to, b.distance, b.duration, b.note)
        is WeatherBlock -> listOfNotNull(b.place, b.now?.cond?.let(::spaced)) + b.days.map { spaced(it.cond) }
        is AudioBlock -> listOf(b.title)
        is DeviceBlock -> listOf(b.name ?: b.entity)
        is DetailsBlock -> listOf(b.summary) + blocks(Markdown.parse(b.body, inDetails = true))
        is DiffBlock -> listOfNotNull(b.title) + b.lines.map { it.text }
        is TimelineBlock -> listOfNotNull(b.title) + b.events.flatMap { listOfNotNull(it.whenText, it.title, it.detail) }
        is BoardBlock -> listOfNotNull(b.title) + BoardStatus.entries.flatMap { s -> b.rows.filter { it.status == s } }.flatMap { listOfNotNull(it.title, it.detail) } + listOfNotNull(b.footer)
        is CompareBlock -> listOfNotNull(b.title, b.left, b.right) + b.rows.flatMap { listOf(it.first, it.second, it.third) }
        is StepsBlock -> listOfNotNull(b.title) + b.steps.flatMap { listOfNotNull(it.first, it.second) }
        is GaugeBlock -> listOfNotNull(b.title, b.label, b.note)
        is SourcesBlock -> b.items.flatMap { listOfNotNull(it.title, it.note) }
        is UiBlock -> node(b.root, UiPieces.vars(b.root.p))
        is UiFailed -> emptyList()
    }

    private fun spaced(cond: String) = cond.replace('-', ' ')
    private fun chart(b: MdBlock.Chart) = b.labels + b.series.map { it.name } + listOfNotNull(b.ref?.label)

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun objects(a: JsonArray?) = a.orEmpty().filterIsInstance<JsonObject>()
    private fun strings(a: JsonArray?) = a.orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }

    private fun node(n: UiNode, vars: Map<String, Double>): List<String> {
        fun fill(s: String) = UiPieces.fill(s, vars)
        val title = listOfNotNull(n.s("title")?.let(::fill))
        fun kids(all: List<UiNode>) = all.flatMap { node(it, vars) }
        return when (n.type) {
            "text" -> blocks(Markdown.parse(fill(n.s("text").orEmpty())))
            "tabs" -> n.tabs.flatMap { (t, all) -> listOf(t) + kids(all) }
            // A countdown shows the time that is left; the moment itself is in `value` and is not on the screen.
            "stat" -> listOfNotNull(n.s("label"), if (n.s("until") == null) UiPieces.figure(n.s("value").orEmpty(), vars) else null, n.s("unit"), n.s("delta"))
            "notice" -> title + fill(n.s("text").orEmpty())
            "tags" -> strings(n.arr("items"))
            "pairs" -> (objects(n.arr("items")) + listOfNotNull(n.p["total"] as? JsonObject)).flatMap { listOfNotNull(str(it, "label"), str(it, "value")?.let { v -> UiPieces.figure(v, vars) }) }
            // What "Tap to show" keeps back is not given away by a search.
            "list" -> n.arr("items").orEmpty().flatMap { i -> (if (i is JsonObject) listOfNotNull(str(i, "text"), if (n.b("reveal")) null else str(i, "detail")) else listOfNotNull((i as? JsonPrimitive)?.content)).map { w -> plain(Markdown.inline(fill(w))) } }
            "sources" -> objects(n.arr("items")).flatMap { listOfNotNull(str(it, "title"), str(it, "note")) }
            "image" -> listOfNotNull(n.s("alt"))
            "chart" -> title + (Ui18.chartOf(n, vars)?.let(::chart) ?: emptyList())
            "table" -> Ui18.tableOf(n, vars)?.let(::block) ?: emptyList()
            "timeline" -> Ui18.timelineOf(n)?.let(::block) ?: title
            "board" -> Ui18.boardOf(n)?.let(::block) ?: title
            "map" -> Ui18.mapOf(n)?.let(::block) ?: title
            "weather" -> Ui18.weatherOf(n)?.let(::block) ?: title
            "audio" -> Ui18.audioOf(n)?.let(::block) ?: title
            "device" -> Ui18.deviceOf(n)?.let(::block) ?: title
            "form" -> Ui18.formOf(n)?.let(::block) ?: title
            "choices" -> listOfNotNull(n.s("prompt")) + strings(n.arr("options"))
            "pick" -> listOfNotNull(n.s("label")) + strings(n.arr("options"))
            "lanes" -> title + strings(n.arr("labels")) + objects(n.arr("rows")).flatMap { r -> listOfNotNull(str(r, "label")) + objects(r["items"] as? JsonArray).mapNotNull { i -> str(i, "label")?.let(::fill) } }
            "draw" -> listOfNotNull(n.s("caption")) + objects(n.arr("shapes")).mapNotNull { s -> (str(s, "text") ?: str(s, "label"))?.let(::fill) }
            // What it says is to be pressed, not to be read.
            "button", "field" -> emptyList()
            else -> title + listOfNotNull(n.s("label")) + kids(n.kids)
        }
    }
}
