package dev.dickey.hearth.reply

enum class Tok { Plain, Keyword, Str, Comment, Number, Name }

data class TokSpan(val start: Int, val end: Int, val kind: Tok)

/**
 * A small hand-written highlighter: one pass, no regex backtracking, tokens are keywords, strings, comments, numbers and the name
 * after def/fun/function/class. Unknown languages are returned as plain text. Written here rather than pulled in because the
 * maintained Android options are WebView-based (highlight.js) or large (Prism4j, which is unmaintained).
 */
object Highlighter {
    private class Lang(val keywords: Set<String>, val line: List<String>, val block: Pair<String, String>? = null, val quotes: String = "\"'", val declares: Set<String> = emptySet(), val ci: Boolean = false)

    private fun kw(s: String) = s.split(' ').toSet()
    private val cLike = "if else for while do switch case break continue return new delete try catch finally throw throws class struct enum interface extends implements import package public private protected static final const let var val fun fn func function def void int long float double bool boolean char string true false null nil None this self super async await yield in is as when object override open data typealias lambda from with pass not and or del global lambda match mod use pub impl trait where mut ref type namespace using"
    private val c = Lang(kw(cLike), listOf("//"), "/*" to "*/", "\"'`", kw("fun fn func function def class struct enum interface trait object"))
    private val py = Lang(kw("def class return if elif else for while in not and or is import from as with try except finally raise pass break continue lambda yield global nonlocal assert del async await True False None self"), listOf("#"), null, "\"'", kw("def class"))
    private val sh = Lang(kw("if then else elif fi for while do done case esac in function return exit export local set unset echo cd source alias select until"), listOf("#"), null, "\"'", kw("function"))
    private val sql = Lang(kw("select from where insert into values update set delete create table drop alter add join left right inner outer on group by order having limit offset and or not null is as distinct union all primary key foreign references index view case when then else end like in exists between count sum avg min max"), listOf("--"), "/*" to "*/", "'\"", emptySet(), ci = true)
    private val json = Lang(kw("true false null"), emptyList(), null, "\"")
    private val markup = Lang(emptySet(), emptyList(), "<!--" to "-->", "\"'")
    private val yaml = Lang(kw("true false null yes no"), listOf("#"), null, "\"'")
    private val langs = mapOf(
        "kotlin" to c, "kt" to c, "java" to c, "js" to c, "javascript" to c, "ts" to c, "typescript" to c, "tsx" to c, "jsx" to c, "c" to c, "cpp" to c, "c++" to c,
        "cs" to c, "csharp" to c, "go" to c, "rust" to c, "rs" to c, "swift" to c, "php" to c, "scala" to c, "dart" to c, "css" to c, "scss" to c,
        "python" to py, "py" to py, "ruby" to py, "rb" to py, "bash" to sh, "sh" to sh, "shell" to sh, "zsh" to sh, "fish" to sh, "console" to sh,
        "sql" to sql, "json" to json, "html" to markup, "xml" to markup, "svg" to markup, "yaml" to yaml, "yml" to yaml, "toml" to yaml,
    )

    fun supports(lang: String) = lang.trim().lowercase() in langs

    fun spans(text: String, lang: String): List<TokSpan> {
        val l = langs[lang.trim().lowercase()] ?: return emptyList()
        val out = ArrayList<TokSpan>()
        var i = 0
        var declare = false
        fun add(a: Int, b: Int, k: Tok) { if (b > a) out += TokSpan(a, b, k) }
        while (i < text.length) {
            val ch = text[i]
            val lc = l.line.firstOrNull { text.startsWith(it, i) }
            when {
                lc != null -> { val e = text.indexOf('\n', i).let { if (it < 0) text.length else it }; add(i, e, Tok.Comment); i = e }
                l.block != null && text.startsWith(l.block.first, i) -> {
                    val e = text.indexOf(l.block.second, i + l.block.first.length).let { if (it < 0) text.length else it + l.block.second.length }
                    add(i, e, Tok.Comment); i = e
                }
                ch in l.quotes -> {
                    var e = i + 1
                    while (e < text.length && text[e] != ch && text[e] != '\n') { if (text[e] == '\\' && e + 1 < text.length) e++; e++ }
                    e = if (e < text.length && text[e] == ch) e + 1 else e
                    add(i, e, Tok.Str); i = e
                }
                ch.isDigit() || (ch == '.' && i + 1 < text.length && text[i + 1].isDigit() && (i == 0 || !text[i - 1].isLetterOrDigit())) -> {
                    var e = i + 1
                    while (e < text.length && (text[e].isLetterOrDigit() || text[e] == '.' || text[e] == '_')) e++
                    if (i > 0 && (text[i - 1].isLetter() || text[i - 1] == '_')) { i = e } else { add(i, e, Tok.Number); i = e }
                }
                ch.isLetter() || ch == '_' || ch == '$' -> {
                    var e = i + 1
                    while (e < text.length && (text[e].isLetterOrDigit() || text[e] == '_' || (text[e] == '-' && l === sh))) e++
                    val w = text.substring(i, e)
                    val key = if (l.ci) w.lowercase() else w
                    when {
                        declare -> { add(i, e, Tok.Name); declare = false }
                        key in l.keywords -> { add(i, e, Tok.Keyword); declare = key in l.declares }
                        else -> {}
                    }
                    i = e
                }
                else -> { if (!ch.isWhitespace() && declare && ch != '(') declare = false; i++ }
            }
        }
        return out
    }
}
