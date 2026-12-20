package dev.dickey.hearth.feature.chat

import android.content.Context

/**
 * Last line of defence for `ui` blocks. Compose cannot catch an error thrown while it measures or draws, so a block that dies there
 * would crash the app on every launch (the reply is on screen again each time). Before a block is drawn its hash is written down; once
 * it has been laid out the note is cleared. If the process died in between, the note is still there at the next start: that block is
 * then shown as the "could not be drawn" card and never drawn again.
 */
object UiGuard {
    private const val FILE = "hearth_ui_guard"
    private var crashed: Set<String> = emptySet()
    private var loaded = false

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Call once per process, early: turns a note left by a dead process into a block-list entry. */
    @Synchronized fun load(ctx: Context) {
        if (loaded) return; loaded = true
        val p = prefs(ctx)
        val bad = p.getStringSet("bad", emptySet()).orEmpty().toMutableSet()
        p.getString("drawing", null)?.let { bad += it }
        crashed = bad.toSet()
        p.edit().putStringSet("bad", bad.toList().takeLast(50).toSet()).remove("drawing").apply()
    }

    /** Tests only: forget everything, as a fresh process with empty storage. */
    @Synchronized fun resetForTest(ctx: Context) { prefs(ctx).edit().clear().commit(); loaded = false; crashed = emptySet() }

    @Synchronized fun forgetLoaded() { loaded = false }

    @Synchronized fun blocked(ctx: Context, key: String): Boolean { load(ctx); return key in crashed }
    @Synchronized fun drawing(ctx: Context, key: String) { load(ctx); prefs(ctx).edit().putString("drawing", key).commit() }
    @Synchronized fun drawn(ctx: Context, key: String) { prefs(ctx).let { if (it.getString("drawing", null) == key) it.edit().remove("drawing").apply() } }
    /** The same tree gives the same key in every process: type, props and children, not object identity. */
    fun key(b: UiBlock): String { val sb = StringBuilder(); fun w(n: UiNode) { sb.append(n.type).append(n.p.toString()).append('['); n.kids.forEach(::w); n.tabs.forEach { t -> sb.append(t.first); t.second.forEach(::w) }; sb.append(']') }; w(b.root); return sb.toString().hashCode().toString() + ":" + sb.length }
}
