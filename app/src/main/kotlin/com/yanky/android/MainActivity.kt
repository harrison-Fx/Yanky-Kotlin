// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.runBlocking
import org.foss.youtube.next.YoutubeDL
import java.util.concurrent.Executors

/** The one screen: a WebView showing assets/yanky_ui.html, talking to the download engine through the `Yanky` bridge. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private val pool = Executors.newSingleThreadExecutor()
    @Volatile private var initError: String? = null
    @Volatile private var ready = false

    override fun onResume() { super.onResume(); EngineHolder.runner?.appVisible = true; com.yanky.android.adapters.Launch.resumed(this) }
    override fun onPause() { EngineHolder.runner?.appVisible = false; com.yanky.android.adapters.Launch.paused(this); super.onPause() }

    /** Follows the `theme` setting (system / light / dark): window colour behind the page and light or dark system-bar icons. */
    private fun applyTheme() {
        val theme = EngineHolder.peek()?.state?.get("theme") as? String ?: "system"
        val night = when (theme) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val bg = if (night) 0xFF141519.toInt() else 0xFFF2F3F5.toInt()
        window.decorView.setBackgroundColor(bg)
        // Before Android 15 the bars are real strips with their own colour; from 15 on the page draws under them and these are ignored.
        @Suppress("DEPRECATION") run { window.statusBarColor = bg; window.navigationBarColor = bg }
        if (Build.VERSION.SDK_INT >= 30) {
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (night) 0 else light, light)
        } else if (Build.VERSION.SDK_INT >= 23) {
            @Suppress("DEPRECATION") var f = window.decorView.systemUiVisibility
            f = if (night) f and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() else f or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            @Suppress("DEPRECATION") window.decorView.systemUiVisibility = f
        }
    }

    /** Android only lets a focused app read the clipboard: read it now, and only if the person turned the setting on. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && EngineHolder.peek()?.state?.get("clipboard_links") == true) EngineHolder.clipboard?.refresh()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) { super.onConfigurationChanged(newConfig); applyTheme() }

    private fun back() { if (web.canGoBack()) web.goBack() else finish() }

    // Still needed below Android 13; newer versions use the callback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.yanky.android.adapters.FileCookieStore.purgeBrowserData(applicationContext)   // before the first WebView
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            // The page is a bundled asset and talks to Kotlin only through the bridge: no other file, content or web access.
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION") allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            safeBrowsingEnabled = true
        }
        web.webViewClient = object : android.webkit.WebViewClient() {
            // Pictures made from saved files are answered from app-private storage; nothing else is intercepted.
            override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
                val url = request.url.toString()
                if (!url.startsWith(com.yanky.android.adapters.AndroidThumbnailer.BASE)) return null
                val s = EngineHolder.thumbnailer?.open(url)
                    ?: return android.webkit.WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                return android.webkit.WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "max-age=86400"), s)
            }
            // Only the bundled page may load in this window; web links go to the browser, every other scheme (file, content, intent, ...) is dropped.
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                val u = request.url
                if (u.toString() == "file:///android_asset/yanky_ui.html") return false
                if (u.scheme == "http" || u.scheme == "https") runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, u)) }
                return true
            }
        }
        val bridge = Bridge()
        web.addJavascriptInterface(bridge, "Yanky")
        web.loadUrl("file:///android_asset/yanky_ui.html")
        setContentView(web)
        // Back walks the page's own history (Queue is home); on the first entry it leaves the app. Android 13+ reports the gesture here.
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        window.decorView.setBackgroundColor(0xFF111111.toInt())   // same dark colour as the page, so the system-bar strips are not white
        // targetSdk 35+ draws edge-to-edge on Android 15+ (content under the status/navigation bars): pad the WebView by the system bars.
        // Below API 30 the window is never edge-to-edge, so nothing to do there.
        if (Build.VERSION.SDK_INT >= 30) {
            val content = findViewById<android.view.View>(android.R.id.content)
            content.setOnApplyWindowInsetsListener { v, insets ->
                // Ignoring visibility: a system sheet (the "Play with" picker in landscape) hides the status bar, and padding by what is visible made the page jump up and back.
                val b = android.graphics.Insets.max(insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars()), insets.getInsets(android.view.WindowInsets.Type.displayCutout()))
                v.setPadding(b.left, b.top, b.right, b.bottom)
                android.view.WindowInsets.CONSUMED
            }
            content.requestApplyInsets()
        }

        // POST_NOTIFICATIONS is a runtime permission only from Android 13 (API 33); on older versions there is nothing to ask.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        pool.execute {
            try {
                // youtubedl-android-next: one suspend call initialises Python, yt-dlp, ffmpeg and aria2.
                runBlocking { YoutubeDL.initializeLib(application) }
                ready = true
                log("libraries initialised")
                EngineHolder.get(application)      // start the engine: queued jobs from a previous run resume here
                log("engine started")
                runOnUiThread { applyTheme(); web.evaluateJavascript("window.rep && window.rep()", null) }
            } catch (t: Throwable) {
                initError = t.toString()
                log("INIT FAILED: $t")
            }
        }
    }

    override fun onDestroy() { pool.shutdownNow(); super.onDestroy() }

    private fun log(line: String) { android.util.Log.i("Yanky", line.take(1000)) }

    /** The only thing the page can reach: the engine behind the bridge (see yanky.engine.Bridge). Nothing else is exposed. */
    inner class Bridge {
        /** The engine behind the bridge: `method` + JSON args in, `{"ok":..,"data"|"error":..}` out (see yanky.engine.Bridge). */
        @JavascriptInterface
        fun call(method: String, argsJson: String): String =
            try { EngineHolder.get(application).bridge.call(method, argsJson).also { if (method == "setSetting") runOnUiThread { if (argsJson.contains("\"theme\"")) applyTheme(); if (argsJson.contains("clipboard_links")) EngineHolder.clipboard?.refresh() } } }
            catch (t: Throwable) { """{"ok":false,"error":"engine unavailable: ${t.javaClass.simpleName}"}""" }
    }
}
