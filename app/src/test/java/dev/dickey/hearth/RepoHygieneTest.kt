package dev.dickey.hearth

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.1 SUBSET of RepoHygieneTest: only guards that make sense before CI/release workflows exist. Copy to
 * app/src/test/java/<pkg path>/RepoHygieneTest.kt. When you add .forgejo/workflows, replace it with the full template
 * (RepoHygieneTest.kt, same folder) which also checks workflow secrets and the minified CI build.
 * Tests run with the module dir `app/` as cwd, so a path is tried as given and then with `../`.
 */
class RepoHygieneTest {
    private fun dir(p: String) = File(p).takeIf { it.isDirectory } ?: File("../$p")
    private val src get() = dir("app/src/main").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml") }.toList()

    @Test fun `no private addresses in sources`() {
        // private ranges + tailnet CGNAT; the emulator loopback 10.0.2.2 is allowed
        val ip = Regex("""\b(192\.168|10\.(?!0\.2\.2\b)\d+|172\.(1[6-9]|2\d|3[01]))\.\d+\.\d+|\b100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+""")
        val bad = src.filter { ip.containsMatchIn(it.readText()) }
        assertTrue("addresses in $bad", bad.isEmpty())
    }

    @Test fun `no key material or tokens in sources`() {
        // add the app's own token prefix here, e.g. Regex("myapp_[A-Za-z0-9]{10,}")
        val bad = src.filter { it.readText().contains("BEGIN PRIVATE KEY") || it.readText().contains("BEGIN RSA PRIVATE KEY") }
        assertTrue("key material in $bad", bad.isEmpty())
    }

    /** The words of the app are American. Left out: what the server sends ("cancelled"), a page's route, a key that is refused. */
    @Test fun `visible text is spelled the American way`() {
        val british = Regex("""(?i)\b\w*(colour|favour|behaviour|centre|cancell(ed|ing)|(organ|recogn|summar|personal|custom|optim|normal|synchron|author|apolog|priorit|categor|real|final|minim|maxim|initial)is(e|ed|es|ing|ation)\b|analyse|licence|dialogue|catalogue|labell|travell|neighbour|labour|honour|judgement|artefact|fulfil\b|grey|tyre)\w*""")
        val known = setOf("cancelled", "colour", "licences", "grey")   // "grey": a color name a reply may send, read beside "gray"
        val said = Regex(""""([^"\\]*+(?:\\.[^"\\]*+)*+)"""")
        val bad = src.flatMap { f -> f.readLines().filter { l -> l.trim().let { !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") } }
            .flatMap { l -> (if (f.extension == "kt") said.findAll(l.substringBefore(" // ")).map { it.groupValues[1] }.toList() else listOf(l)).filter { it !in known }.mapNotNull { british.find(it)?.value } }.map { "${f.name}: $it" } }
        assertTrue("$bad", bad.isEmpty())
    }

    @Test fun `manifest turns off backup and device-transfer extraction`() {
        val m = File(dir("app/src/main"), "AndroidManifest.xml").readText()
        assertTrue(m.contains("""android:allowBackup="false""""))
        assertTrue(m.contains("data_extraction_rules"))
    }

    private fun wf(n: String) = File(dir("app/src/main"), "../../../.github/workflows/$n").readText()

    @Test fun `workflows pin actions to a commit`() {
        for (n in listOf("ci.yml", "release.yml")) {
            val uses = Regex("""uses:\s*(\S+)""").findAll(wf(n)).map { it.groupValues[1] }.toList()
            assertTrue("no actions in $n", uses.isNotEmpty())
            uses.forEach { assertTrue("$n: $it is not pinned to a 40-char commit", Regex("""@[0-9a-f]{40}$""").containsMatchIn(it)) }
        }
    }

    @Test fun `release workflow names its secrets and never echoes them`() {
        val y = wf("release.yml")
        listOf("HEARTH_KEYSTORE_B64", "HEARTH_STORE_PASS", "HEARTH_KEY_ALIAS", "HEARTH_KEY_PASS").forEach { assertTrue(it, y.contains("secrets.$it")) }
        assertTrue(!Regex("""set -[a-z]*x""").containsMatchIn(y))
        assertTrue(y.contains("tags: [\"v*\"]"))
        assertTrue(!wf("ci.yml").contains("secrets."))
    }

    @Test fun `gitignore guards private files`() {
        val g = File(dir("app/src/main"), "../../../.gitignore").readText()
        listOf("docs/backend/BRAIN-API.md", "local.properties", "*.jks", "*.keystore", "keystore.properties").forEach { assertTrue(it, g.contains(it)) }
    }
}
