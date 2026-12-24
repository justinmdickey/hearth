package dev.dickey.hearth.voice

/** Who writes down what is said. */
sealed interface SpeechService {
    val name: String
    data object Hearth : SpeechService { override val name get() = "Hearth" }
    data class Provider(override val name: String) : SpeechService
    /** An address kept only on this phone. */
    data object Custom : SpeechService { override val name get() = SttModelLogic.OWN }
}

/** One line of a picker. */
data class PickOption<T>(val value: T, val label: String, val second: String? = null)

/** The Speech to text page: a service, then a model of that service. Only what can be used is ever offered. */
object SpeechPage {
    /** The name the server gives its own models. */
    const val OWN_SERVER = "This server"
    const val DEFAULT_MODEL = "Default"

    fun serviceOf(c: SttChoice): SpeechService = when (c) {
        SttChoice.Default -> SpeechService.Hearth
        SttChoice.Own -> SpeechService.Custom
        is SttChoice.Model -> if (c.provider.isBlank() || c.provider == OWN_SERVER) SpeechService.Hearth else SpeechService.Provider(c.provider)
    }
    private fun of(l: List<SttModel>, s: SpeechService) = when (s) {
        SpeechService.Hearth -> l.filter { it.provider == OWN_SERVER }
        is SpeechService.Provider -> l.filter { it.provider == s.name }
        SpeechService.Custom -> emptyList()
    }.filter { it.usable }
    fun models(l: SttModelList?, s: SpeechService): List<SttModel> = of(l?.models.orEmpty(), s)
    /** Those whose provider does not say what they are for: behind "Show all models". */
    fun unmarked(l: SttModelList?, s: SpeechService): List<SttModel> = of(l?.unknown.orEmpty(), s)

    private fun providers(m: List<SttModel>) = m.filter { it.usable && it.provider != OWN_SERVER }.map { it.provider }.distinct()
    /** [custom]: an address of the phone's own is set, or this server can't be given one. */
    fun services(l: SttModelList?, custom: Boolean): List<SpeechService> =
        listOf(SpeechService.Hearth) + providers(l?.models.orEmpty()).map { SpeechService.Provider(it) } + if (custom) listOf(SpeechService.Custom) else emptyList()
    /** Providers that have only [unmarked] models: behind "Show all services". */
    fun unmarkedServices(l: SttModelList?): List<SpeechService> = (providers(l?.unknown.orEmpty()) - providers(l?.models.orEmpty()).toSet()).map { SpeechService.Provider(it) }

    fun choice(m: SttModel) = SttChoice.Model(m.id, m.label, m.provider, m.live)

    /** The second line: "Live" when words show while one speaks, and the whole id where names are alike. */
    fun options(models: List<SttModel>, among: List<SttModel> = models): List<PickOption<SttChoice>> {
        val twice = among.groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys
        return models.map { m -> PickOption(choice(m), m.label, listOfNotNull("Live".takeIf { m.live }, m.id.takeIf { m.label in twice }).joinToString(" \u00b7 ").ifEmpty { null }) }
    }
    fun same(a: SttChoice?, b: SttChoice?) = if (a is SttChoice.Model && b is SttChoice.Model) a.id == b.id else a == b

    /** What follows from picking a service. */
    sealed interface Next { data class Take(val choice: SttChoice) : Next; data object AskModel : Next; data object Form : Next }
    fun picked(s: SpeechService, l: SttModelList?, ownAddress: Boolean): Next = when (s) {
        SpeechService.Hearth -> Next.Take(SttChoice.Default)
        SpeechService.Custom -> if (ownAddress) Next.Take(SttChoice.Own) else Next.Form
        is SpeechService.Provider -> models(l, s).singleOrNull()?.let { Next.Take(choice(it)) } ?: Next.AskModel
    }

    /** What to say about a provider that was just added, when it has no model that is known to be for speech. */
    fun addedLine(name: String, l: SttModelList): String? {
        val s = SpeechService.Provider(name)
        return when {
            models(l, s).isNotEmpty() -> null
            unmarked(l, s).isNotEmpty() -> "$name doesn\u2019t say which of its models are for speech."
            name in l.unreachable -> "Can\u2019t reach $name right now."
            else -> "$name has no speech models."
        }
    }

    fun <T> search(o: List<PickOption<T>>, q: String): List<PickOption<T>> = q.trim().let { t -> if (t.isEmpty()) o else o.filter { it.label.contains(t, true) || it.second?.contains(t, true) == true } }
}
