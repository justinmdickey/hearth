package dev.dickey.hearth.feature.chat

import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Android ends the whole app when a web page's process ends and nobody says otherwise. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PageCrashTest {
    @Test fun `a page that dies says so and the app goes on`() {
        val web = WebView(ApplicationProvider.getApplicationContext())
        var gone = 0
        ArtifactPage.lockDown(web, onGone = { gone++ }) { }
        val detail = object : android.webkit.RenderProcessGoneDetail() { override fun didCrash() = true; override fun rendererPriorityAtExit() = 0 }
        assertTrue(shadowOf(web).webViewClient.onRenderProcessGone(web, detail))
        assertEquals(1, gone)
    }

    @Test fun `every web view of the app has an answer for it`() {
        val missing = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.filter { f ->
            val s = f.readText()
            Regex("[ :]WebViewClient\\(\\)").findAll(s).count() > Regex("override fun onRenderProcessGone").findAll(s).count()
        }.map { it.name }.toList()
        assertEquals(emptyList<String>(), missing)
    }
}
