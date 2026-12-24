package dev.dickey.hearth.feature.shell

import dev.dickey.hearth.net.LinkState

/** Where a list stands. An empty list says "none" only when it is [Ready]. */
enum class ListNow {
    Loading, Ready, Failed;

    companion object {
        /** [problem] = the last try failed. A first connection still on its way is loading; one that is lost or refused is a failure. */
        fun of(loaded: Boolean, problem: String?, link: LinkState): ListNow = when {
            loaded -> Ready
            problem != null || link is LinkState.Reconnecting || link == LinkState.Refused || link is LinkState.Incompatible -> Failed
            else -> Loading
        }
    }
}
