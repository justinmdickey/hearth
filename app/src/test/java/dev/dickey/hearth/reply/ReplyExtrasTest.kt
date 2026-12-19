package dev.dickey.hearth.reply

import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.notify.NotifyLogic
import dev.dickey.hearth.ui.theme.hearthColors
import dev.dickey.hearth.ui.theme.AccentChoice
import org.junit.Assert.*
import org.junit.Test

class ReplyExtrasTest {
    // ---- artifact sandbox ----
    @Test fun `an artifact may load only data and about blank`() {
        assertTrue(ArtifactPage.allowed("data:text/html;base64,AAAA")); assertTrue(ArtifactPage.allowed("about:blank"))
        for (u in listOf("https://evil.example/x.js", "http://192.168.1.5/", "file:///etc/hosts", "content://x/y", "ftp://a", "javascript:alert(1)", "intent://x#Intent;end", "blob:https://a/b", "")) assertFalse(u, ArtifactPage.allowed(u))
    }
    @Test fun `the page gets a strict policy before its own content, and Hearth's colours`() {
        val c = hearthColors(true, AccentChoice.Gold)
        val a = ArtifactPage.build("<!doctype html><html><head><title>x</title></head><body><script>1</script></body></html>", c)
        assertTrue(a.indexOf("Content-Security-Policy") in 0 until a.indexOf("<title>"))
        assertTrue("connect-src 'none'" in ArtifactPage.POLICY && "default-src 'none'" in ArtifactPage.POLICY && "form-action 'none'" in ArtifactPage.POLICY)
        assertTrue("--accent" in a && "--bg:#000000" in a.replace(" ", ""))
        val bare = ArtifactPage.build("<p>hello</p>", c)
        assertTrue(bare.startsWith("<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\"") && "<p>hello</p>" in bare)
        val noHead = ArtifactPage.build("<html><body>x</body></html>", c)
        assertTrue(noHead.indexOf("Content-Security-Policy") < noHead.indexOf("<body>"))
    }

    // ---- read aloud and notifications ----
    private val reply = "Night saver wins, by about \$165 a year.\n\n| Plan | Year |\n|---|---|\n| Flex | 1240 |\n\n```chart bar\n| Plan | Year |\n|---|---|\n| Flex | 1240 |\n| Night | 1075 |\n```\n\n```python\nprint('never read')\n```\n\n\$\$x^2\$\$"
    @Test fun `only the sentences are spoken, never code tables charts or math`() {
        val say = ReplySpeech.speak(reply)
        assertEquals("Night saver wins, by about \$165 a year.", say)
        assertEquals("Table and chart and code and formula".replace(" and ", ", ").replace("chart, code, formula", "chart, code and formula"), ReplySpeech.label(reply))
    }
    @Test fun `a short checklist is read, a long one is counted`() {
        assertEquals("Four things. Check in online. Charge the power bank.", ReplySpeech.speak("Four things.\n\n- [ ] Check in online\n- [x] Charge the power bank"))
        assertEquals("Six things, on your screen.", ReplySpeech.speak("- [ ] a\n- [ ] b\n- [ ] c\n- [ ] d\n- [ ] e\n- [ ] f"))
    }
    @Test fun `a picture is its description, a file and a page are named`() {
        assertEquals("Birthday invite.", ReplySpeech.speak("![Birthday invite](files/invite.png)"))
        assertEquals("I saved guests.csv.", ReplySpeech.speak("[guests.csv](files/guests.csv)"))
        assertEquals("I made Cabin cost splitter.", ReplySpeech.speak("```artifact Cabin cost splitter\n<p>x</p>\n```"))
    }
    @Test fun `no sentences says it is on the screen`() { assertEquals("It's on your screen.", ReplySpeech.speak("| a | b |\n|---|---|\n| 1 | 2 |")) }
    @Test fun `a notification is the first sentence with all markup removed`() {
        assertEquals("Night saver wins, by about \$165 a year.", NotifyLogic.summary("**Night saver** wins, by about \$165 a year. More words follow."))
        assertEquals("Water on Thursday.", NotifyLogic.summary("# Plan\n\nWater **on Thursday**. Then `rest`."))
        assertFalse(NotifyLogic.summary("See [the guide](https://x.example/a) now.").contains("http"))
    }
    @Test fun `a reply with no sentence names what it holds`() {
        assertEquals("Cabin cost splitter", NotifyLogic.summary("```artifact Cabin cost splitter\n<p>x</p>\n```"))
        assertEquals("guests.csv", NotifyLogic.summary("[guests.csv](files/guests.csv)"))
        assertEquals("Table", NotifyLogic.summary("| a | b |\n|---|---|\n| 1 | 2 |"))
        assertEquals("invite.png", ReplySpeech.firstPicture("Here.\n\n![Birthday invite](files/invite.png)"))
        assertEquals("", NotifyLogic.summary(null))
    }

    // ---- the dictated words in the field ----
    @Test fun `dictation lands at the cursor with the right spaces and a grey tail`() {
        val d = DictView("Remind me to", "read the meter", "on Fri", " please")
        assertEquals("Remind me to read the meter on Fri please", d.text)
        assertEquals("Remind me to read the meter".length, d.settledEnd); assertEquals("Remind me to read the meter on Fri".length, d.spokenEnd)
        assertTrue(d.hasWords); assertFalse(DictView("", "", "hel", "").hasWords)           // Send turns gold at the first settled word
        assertEquals("one two", DictView("one ", "two", "", "").text); assertEquals("only", DictView("", "only", "", "").text); assertEquals("x", DictView("x", "", "", "").text)
    }

    // ---- Live line in the chat ----
    @Test fun `a Live session is one line above its turns`() {
        val t = Transcript(items = listOf(UserItem("u:1", "before"), AssistantItem("a:2:0", "ok"), UserItem("u:3", "spoken"), AssistantItem("a:4:0", "answer")))
        val rows = ChatLogic.rows(t, null, liveMarks = listOf(LiveMark(2, 3)))
        val i = rows.indexOfFirst { it is Row.Live }
        assertEquals(3, (rows[i] as Row.Live).minutes)
        assertEquals("u:3", ((rows[i + 1] as Row.Message).item).key)
        assertEquals(1, rows.count { it is Row.Live })
    }
}
