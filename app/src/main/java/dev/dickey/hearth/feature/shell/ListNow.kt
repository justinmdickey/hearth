package dev.dickey.hearth.feature.shell

import androidx.compose.runtime.Composable
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.StateBlock

/** Where a list stands. An empty list says "none" only when it is [Ready]. */
enum class ListNow {
    Loading, Ready, Failed;

    companion object {
        /** [problem] = the last try failed. A first connection still on its way is loading; one that is lost or refused is a failure. */
        fun of(loaded: Boolean, problem: String?, link: LinkState = LinkState.Connected): ListNow = when {
            loaded -> Ready
            problem != null || link is LinkState.Reconnecting || link == LinkState.Refused || link is LinkState.Incompatible -> Failed
            else -> Loading
        }
    }
}

/** A page whose list has no rows: still loading, [none], or [failed] with "Try again". */
@Composable
fun NoRows(now: ListNow, none: String, failed: String, onRetry: () -> Unit) = when (now) {
    ListNow.Loading -> LoadLine(true)
    ListNow.Ready -> StateBlock(none)
    ListNow.Failed -> StateBlock(failed, action = "Try again", onAction = onRetry)
}
