package io.github.tvk.fossslack

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoginBrowserTest {
    @get:Rule val ui = createComposeRule()

    @Test fun fullHeightLoginPageCanScrollToItsForm() {
        lateinit var browser: WebView
        ui.setContent {
            Column(Modifier.fillMaxSize()) {
                Spacer(Modifier.height(48.dp)) // sign-in toolbar
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        loginBrowser(context).apply {
                            browser = this
                            assertEquals(MATCH_PARENT, layoutParams?.width)
                            assertEquals(MATCH_PARENT, layoutParams?.height)
                            settings.blockNetworkLoads = true
                            loadDataWithBaseURL(null, PAGE, "text/html", "UTF-8", null)
                        }
                    },
                    onRelease = { it.destroy() },
                )
            }
        }
        // A measured Android view alone does not guarantee a nonzero CSS viewport.
        // WebView lays out the document asynchronously, outside Compose's test clock.
        val result = AtomicReference<String>()
        ui.waitUntil(15_000) {
            ui.runOnUiThread {
                if (browser.isLaidOut) {
                    browser.evaluateJavascript(CHECK_FORM) { if (it != "null") result.set(it) }
                }
            }
            result.get() != null
        }
        val metrics = JSONObject(result.get())
        val report = metrics.toString()
        assertTrue(report, metrics.getDouble("html") > 0)
        assertTrue(report, metrics.getDouble("body") > 0)
        assertTrue(report, metrics.getDouble("client") > 0)
        assertTrue(report, metrics.getDouble("scroll") > 0)
        assertTrue(report, metrics.getDouble("width") > 0 && metrics.getDouble("height") > 0)
        assertTrue(report, metrics.getBoolean("hit"))
        assertTrue(report, metrics.getDouble("top") >= 0)
        // clientHeight is integral, while the field's DOMRect and scroll offset are fractional.
        assertTrue(report, metrics.getDouble("bottom") <= metrics.getDouble("client") + 1.0)
    }

    private companion object {
        const val PAGE = """
            <!doctype html>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              html, body { height: 100%; margin: 0; overflow: hidden; }
              main { height: 100%; overflow: auto; }
              header { height: 125%; }
              input { width: 70%; height: 36px; }
            </style>
            <main><header>Workspace</header><form><input type="email"></form></main>
        """
        const val CHECK_FORM = """
            (() => {
              const scroller = document.querySelector('main');
              const field = document.querySelector('input');
              if (!field || !scroller || document.readyState !== 'complete') return null;
              scroller.scrollTop = scroller.scrollHeight;
              const r = field.getBoundingClientRect();
              return {
                html: document.documentElement.clientHeight,
                body: document.body.clientHeight,
                client: scroller.clientHeight,
                scroll: scroller.scrollTop,
                top: r.top, bottom: r.bottom, width: r.width, height: r.height,
                hit: document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2) === field
              };
            })()
        """
    }
}
