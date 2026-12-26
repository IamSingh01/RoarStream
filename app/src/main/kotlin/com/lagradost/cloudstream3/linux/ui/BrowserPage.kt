package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AppDirs
import javafx.concurrent.Worker
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.TextField
import javafx.scene.layout.BorderPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.web.WebView
import java.io.File
import java.net.URI

/**
 * Persistent in-app website fallback for custom webpage extensions.
 *
 * The WebEngine profile keeps cookies and local storage between visits, so preferences
 * configured in this in-app browser remain available when the same site is opened again.
 * This browser profile is separate from the native HTTP catalogue reader.
 */
class BrowserPage(
    private val initialUrl: String,
    private val pageTitle: String = "Website",
) : BorderPane(), Disposable, GlitchNamed {
    override val glitchName get() = "Website: $pageTitle"

    private val webView = WebView()
    private val engine = webView.engine
    private val address = TextField(initialUrl)
    private val status = Label("Loading…")
    private val progress = ProgressIndicator()
    private var disposed = false

    init {
        styleClass += "page"
        val profileDir = File(AppDirs.data, "webview-profile")
        profileDir.mkdirs()
        // Set this before the first navigation. WebKit stores cookies and local storage here.
        engine.userDataDirectory = profileDir
        webView.isContextMenuEnabled = true

        address.promptText = "Enter website address"
        address.maxWidth = Double.MAX_VALUE
        address.setOnAction { navigate(address.text) }
        HBox.setHgrow(address, Priority.ALWAYS)

        val toolbar = HBox(8.0,
            browserButton("←") { if (engine.history.currentIndex > 0) engine.executeScript("history.back()") },
            browserButton("→") { engine.executeScript("history.forward()") },
            browserButton("↻") { engine.reload() },
            address,
            browserButton("Go") { navigate(address.text) },
            progress,
        ).apply {
            alignment = Pos.CENTER_LEFT
            padding = Insets(10.0, 14.0, 10.0, 14.0)
            styleClass += "browser-toolbar"
        }
        progress.setMaxSize(18.0, 18.0)
        progress.isVisible = false
        top = toolbar
        center = webView
        bottom = HBox(status).apply {
            padding = Insets(5.0, 14.0, 5.0, 14.0)
            styleClass += "browser-status"
        }

        engine.locationProperty().addListener { _, _, location ->
            if (!address.isFocused) address.text = location
        }
        engine.titleProperty().addListener { _, _, title ->
            if (!title.isNullOrBlank()) status.text = title
        }
        engine.loadWorker.stateProperty().addListener { _, _, state ->
            progress.isVisible = state == Worker.State.SCHEDULED || state == Worker.State.RUNNING
            when (state) {
                Worker.State.SUCCEEDED -> {
                    status.text = engine.title?.takeIf { it.isNotBlank() } ?: engine.location
                    enableNativeHtmlVideoControls()
                }
                Worker.State.FAILED -> status.text = "This page couldn't be loaded. Check the address or try again."
                Worker.State.CANCELLED -> status.text = "Navigation cancelled"
                else -> Unit
            }
        }
        navigate(initialUrl)
    }

    /**
     * Some catalogue pages hide native HTML video controls behind custom overlays.
     * Expose the browser engine's built-in controls on video elements, including players
     * inserted after initial page load. Playback remains inside the website's own page.
     */
    private fun enableNativeHtmlVideoControls() {
        val script = """
            (function() {
                if (window.__roarVideoControlsInstalled) return;
                window.__roarVideoControlsInstalled = true;
                function exposeVideos(root) {
                    try {
                        var nodes = [];
                        if (root && root.matches && root.matches('video')) nodes.push(root);
                        if (root && root.querySelectorAll) nodes = nodes.concat(Array.from(root.querySelectorAll('video')));
                        nodes.forEach(function(video) {
                            video.setAttribute('controls', 'controls');
                            video.setAttribute('playsinline', 'playsinline');
                            video.controls = true;
                        });
                    } catch (e) {}
                }
                exposeVideos(document);
                try {
                    new MutationObserver(function(records) {
                        records.forEach(function(record) {
                            record.addedNodes.forEach(exposeVideos);
                        });
                    }).observe(document.documentElement, { childList: true, subtree: true });
                } catch (e) {}
            })();
        """.trimIndent()
        runCatching { engine.executeScript(script) }
    }

    private fun browserButton(text: String, action: () -> Unit) = Button(text).apply {
        styleClass += "btn-ghost"
        setOnAction { action() }
    }

    private fun navigate(raw: String) {
        val value = raw.trim()
        if (value.isBlank()) return
        val normalized = if (value.startsWith("http://", true) || value.startsWith("https://", true)) value else "https://$value"
        val uri = runCatching { URI(normalized) }.getOrNull()
        if (uri?.scheme !in setOf("http", "https") || uri?.host.isNullOrBlank()) {
            status.text = "Enter a valid HTTP or HTTPS website address."
            return
        }
        address.text = normalized
        status.text = "Loading…"
        engine.load(normalized)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        engine.load(null)
    }
}
