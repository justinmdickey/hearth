package dev.dickey.hearth.update

/** The one place that says where releases come from. Set [REPO] to `owner/repo` of your fork or of the project. */
object UpdateConfig {
    /** GitHub `owner/repo` whose latest release the updater reads. */
    const val REPO = "justinmdickey/hearth"
    const val API_BASE = "https://api.github.com"
    /** Release assets the workflow uploads: `hearth-<version>.apk`, `<apk>.sha256`, `latest.json`. */
    const val APK_PREFIX = "hearth-"
    const val LATEST_JSON = "latest.json"
}
