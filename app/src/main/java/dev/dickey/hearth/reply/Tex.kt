package dev.dickey.hearth.reply

/** A formula the app can draw. Null from [TexParser.parse] means "not a formula we understand": the caller shows the source as code. */
sealed interface TexNode {
    /** Letters and symbols. [upright] is for numbers, operators and function names (italic is for variables). */
    data class Atom(val text: String, val upright: Boolean) : TexNode
    data class Frac(val num: List<TexNode>, val den: List<TexNode>) : TexNode
    data class Root(val body: List<TexNode>, val index: List<TexNode>? = null) : TexNode
    data class Script(val base: List<TexNode>, val sup: List<TexNode>?, val sub: List<TexNode>?) : TexNode
    data class Space(val em: Float) : TexNode
}

/** Plain-text reading of a formula, for read aloud and as the accessibility label. */
object TexText {
    fun of(n: List<TexNode>): String = n.joinToString("") {
        when (it) {
            is TexNode.Atom -> it.text
            is TexNode.Frac -> "(${of(it.num)})/(${of(it.den)})"
            is TexNode.Root -> "√(${of(it.body)})"
            is TexNode.Script -> of(it.base) + (it.sup?.let { s -> "^(${of(s)})" } ?: "") + (it.sub?.let { s -> "_(${of(s)})" } ?: "")
            is TexNode.Space -> " "
        }
    }
}

/** A one-line reading for text that flows with the paragraph: x², a₁, (a)/(b), √(…). */
object TexInline {
    private const val SUP = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿⁱ"
    private const val SUP_FROM = "0123456789+-=()ni"
    private const val SUB = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₓᵢⱼ"
    private const val SUB_FROM = "0123456789+-=()aexij"
    private fun map(t: String, from: String, to: String): String? = if (t.isNotEmpty() && t.all { (if (it == '−') '-' else it) in from }) t.map { to[from.indexOf(if (it == '−') '-' else it)] }.joinToString("") else null
    fun of(n: List<TexNode>): String = n.joinToString("") {
        when (it) {
            is TexNode.Atom -> it.text
            is TexNode.Frac -> "(${of(it.num)})/(${of(it.den)})"
            is TexNode.Root -> "√(${of(it.body)})"
            is TexNode.Space -> " "
            is TexNode.Script -> {
                val sup = it.sup?.let { s -> val t = of(s); map(t, SUP_FROM, SUP) ?: "^($t)" }.orEmpty()
                val sub = it.sub?.let { s -> val t = of(s); map(t, SUB_FROM, SUB) ?: "_($t)" }.orEmpty()
                of(it.base) + sup + sub
            }
        }
    }
}

object TexParser {
    private val symbols = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π", "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "cdot" to "·", "times" to "×", "div" to "÷", "pm" to "±", "mp" to "∓", "leq" to "≤", "le" to "≤", "geq" to "≥", "ge" to "≥", "neq" to "≠", "ne" to "≠", "approx" to "≈", "equiv" to "≡",
        "infty" to "∞", "sum" to "∑", "prod" to "∏", "int" to "∫", "partial" to "∂", "nabla" to "∇", "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "Rightarrow" to "⇒", "Leftrightarrow" to "⇔",
        "in" to "∈", "notin" to "∉", "subset" to "⊂", "cup" to "∪", "cap" to "∩", "forall" to "∀", "exists" to "∃", "ldots" to "…", "cdots" to "⋯", "degree" to "°", "circ" to "∘", "propto" to "∝", "sim" to "∼",
        "lt" to "<", "gt" to ">", "ll" to "≪", "gg" to "≫", "angle" to "∠", "perp" to "⊥", "emptyset" to "∅", "neg" to "¬", "land" to "∧", "lor" to "∨",
    )
    private val upright = setOf("sin", "cos", "tan", "cot", "sec", "csc", "log", "ln", "exp", "min", "max", "lim", "det", "gcd", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "mod", "sup", "inf")
    private val ignored = setOf("left", "right", "big", "Big", "bigg", "displaystyle", "textstyle", "limits", "nolimits")
    private class Bad : Exception()

    fun parse(src: String): List<TexNode>? {
        if (src.isBlank() || src.length > 2_000) return null
        return try { val p = P(src.trim()); val n = p.seq(null); if (p.i != p.s.length) null else n } catch (_: Bad) { null }
    }

    private class P(val s: String) {
        var i = 0
        /** Nodes up to [end] (a closing brace) or the end of the text. */
        fun seq(end: Char?): List<TexNode> {
            val out = ArrayList<TexNode>()
            while (i < s.length) {
                val c = s[i]
                if (end != null && c == end) return out
                if (c == '}') throw Bad()
                val atom = unit() ?: continue
                out += script(atom)
            }
            if (end != null) throw Bad()
            return out
        }

        private fun script(base: TexNode): TexNode {
            var sup: List<TexNode>? = null; var sub: List<TexNode>? = null
            while (i < s.length && (s[i] == '^' || s[i] == '_')) {
                val up = s[i] == '^'; i++
                val arg = arg()
                if (up) { if (sup != null) throw Bad(); sup = arg } else { if (sub != null) throw Bad(); sub = arg }
            }
            return if (sup == null && sub == null) base else TexNode.Script(listOf(base), sup, sub)
        }

        /** One braced group or one character / command. */
        private fun arg(): List<TexNode> {
            if (i >= s.length) throw Bad()
            if (s[i] == '{') { i++; val n = seq('}'); i++; return n }
            return listOf(unit() ?: throw Bad())
        }

        private fun unit(): TexNode? {
            val c = s[i]
            when {
                c.isWhitespace() -> { i++; return null }
                c == '{' -> { i++; val n = seq('}'); i++; return TexNode.Script(n, null, null).let { if (n.size == 1) n[0] else it } }
                c == '\\' -> return command()
                c == '^' || c == '_' -> throw Bad()
                c.isDigit() || c == '.' -> { val st = i; while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++; return TexNode.Atom(s.substring(st, i), true) }
                c.isLetter() -> { i++; return TexNode.Atom(c.toString(), false) }
                c == '-' -> { i++; return TexNode.Atom("−", true) }
                c == '*' -> { i++; return TexNode.Atom("∗", true) }
                c in "+=<>()[]|!,;:/'" -> { i++; return TexNode.Atom(c.toString(), true) }
                else -> throw Bad()
            }
        }

        private fun command(): TexNode? {
            i++ // backslash
            if (i >= s.length) throw Bad()
            if (!s[i].isLetter()) {
                val ch = s[i++]
                return when (ch) { ',', ';', ':', ' ' -> TexNode.Space(0.25f); '!' -> null; '{', '}', '%', '$', '&', '#', '_' -> TexNode.Atom(ch.toString(), true); '\\' -> TexNode.Space(0.5f); else -> throw Bad() }
            }
            val st = i
            while (i < s.length && s[i].isLetter()) i++
            val name = s.substring(st, i)
            return when {
                name == "frac" || name == "dfrac" || name == "tfrac" -> { val a = arg(); val b = arg(); TexNode.Frac(a, b) }
                name == "sqrt" -> {
                    val idx = if (i < s.length && s[i] == '[') { i++; val e = s.indexOf(']', i); if (e < 0) throw Bad(); val t = P(s.substring(i, e)).seq(null); i = e + 1; t } else null
                    TexNode.Root(arg(), idx)
                }
                name == "text" || name == "mathrm" || name == "operatorname" || name == "mathbf" || name == "mathit" || name == "mathcal" || name == "mathbb" -> {
                    if (i >= s.length || s[i] != '{') throw Bad()
                    val e = s.indexOf('}', i); if (e < 0) throw Bad()
                    val t = s.substring(i + 1, e); i = e + 1
                    TexNode.Atom(t, name != "mathit")
                }
                name in ignored -> null
                name in upright -> TexNode.Atom(name, true)
                name in symbols -> TexNode.Atom(symbols.getValue(name), name !in setOf("partial", "nabla", "alpha", "beta", "gamma", "delta", "epsilon", "theta", "lambda", "mu", "pi", "rho", "sigma", "tau", "phi", "omega"))
                else -> throw Bad()
            }
        }
    }
}
