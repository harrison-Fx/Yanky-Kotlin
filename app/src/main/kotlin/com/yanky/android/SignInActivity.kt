// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.yanky.android.adapters.FileCookieStore
import yanky.engine.SiteDef
import yanky.engine.Sites

/**
 * Sign in to a site (see yanky.engine.Sites) inside the app and save the cookies for yt-dlp. The user types; nothing is read but the cookie jar.
 * No cookie value or page content is ever logged, and FLAG_SECURE keeps the screen out of screenshots and recents.
 * The browser's own copy is wiped afterwards, so the saved file is the only one.
 */
class SignInActivity : Activity() {
    private lateinit var def: SiteDef
    private val youtube get() = def.id == "youtube"
    private var stable = 0     // polls in a row that showed the proof cookies (other sites)
    private val desktopUrl = "https://www.youtube.com/?app=desktop"
    private lateinit var web: WebView
    private lateinit var note: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var triedDesktop = false
    private var saved = false
    private val poll = object : Runnable { override fun run() { check(); if (!saved) handler.postDelayed(this, 2000) } }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = Sites.def(intent.getStringExtra("site") ?: "youtube")
        if (d == null) { finish(); return }
        def = d
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val cancel = Button(this).apply { text = "Cancel"; setOnClickListener { finish() } }
        val done = Button(this).apply { text = "Done"; setOnClickListener { onDone() } }
        note = TextView(this).apply { text = "Sign in to ${def.label}"; gravity = Gravity.CENTER; setPadding(16, 8, 16, 8) }
        bar.addView(cancel)
        bar.addView(note, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(done)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        root.addView(bar)
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // Android 13+ reports the back gesture here; older versions still call onBackPressed.
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        // Always start signed out in the browser.
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        CookieManager.getInstance().removeAllCookies {
            web.loadUrl(def.loginUrl)
            handler.postDelayed(poll, 2000)
        }
    }

    /** Cookie name -> value for the site's jar URLs (values stay in memory, only for the file). Per domain for the saved file. */
    private fun jar(): Map<String, Map<String, String>> = def.jarUrls.zip(def.domains.take(def.jarUrls.size)).associate { (url, dom) ->
        dom to (CookieManager.getInstance().getCookie(url)?.split(";")
            ?.mapNotNull { c -> if (c.contains('=')) c.substringBefore('=').trim() to c.substringAfter('=').trim() else null }
            ?.filter { it.first.isNotEmpty() }?.toMap() ?: emptyMap())
    }

    private fun names(j: Map<String, Map<String, String>>): Set<String> = j.values.flatMap { it.keys }.toSet()

    private fun hasSid(j: Map<String, Map<String, String>>) = names(j).let { n -> listOf("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID").any { it in n } }

    private fun onYouTube(): Boolean = Uri.parse(web.url ?: "").host.orEmpty().let { it == "youtube.com" || it.endsWith(".youtube.com") }

    /** Signed in but not yet LOGIN_INFO: the desktop site sets it. */
    private fun loadDesktop() {
        triedDesktop = true
        web.settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
        web.loadUrl(desktopUrl)
    }

    private fun check() {
        if (saved || isFinishing) return
        val j = jar()
        if (!youtube) {
            // Other sites: done once the proof cookies have been there on two polls in a row (a login flow can set them early).
            if (def.proved(names(j))) { if (++stable >= 2) save(j) } else stable = 0
            return
        }
        if (hasSid(j) && "LOGIN_INFO" in names(j)) save(j)
        else if (hasSid(j) && !triedDesktop && onYouTube()) loadDesktop()
    }

    private fun onDone() {
        if (!youtube && def.proved(names(jar()))) { save(jar()); return }
        check()
        if (saved) return
        if (youtube && hasSid(jar())) loadDesktop()
        note.text = "Sign-in not finished. Finish signing in to ${def.label} in this window, then tap Done."
    }

    private fun save(j: Map<String, Map<String, String>>) {
        val text = StringBuilder("# Netscape HTTP Cookie File\n")
        // The cookie jar of the first URL is written under every domain of the site (x.com and twitter.com share one login).
        val all = j.values.fold(linkedMapOf<String, String>()) { acc, m -> acc.putAll(m); acc }
        def.domains.forEach { dom -> all.forEach { (name, value) -> text.append(dom).append("\tTRUE\t/\tTRUE\t4102444800\t").append(name).append('\t').append(value).append('\n') } }
        try {
            EngineHolder.cookies(application).save(def.id, text.toString())
        } catch (t: Throwable) {
            note.text = "Could not save the sign-in. Check free storage and try again."
            return
        }
        saved = true
        EngineHolder.get(application).log.add("${def.label} sign-in saved", "info")
        android.util.Log.i("Yanky", "sign-in saved (${all.size} cookies)")
        Toast.makeText(this, "Signed in to ${def.label}", Toast.LENGTH_SHORT).show()
        finish()
    }

    /** One page back in the sign-in window; on the first page, close like Cancel. */
    private fun back() { if (web.canGoBack()) web.goBack() else finish() }

    // Still needed below Android 13; newer versions use the callback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        web.clearCache(true); web.clearHistory(); web.clearFormData()
        web.destroy()
        FileCookieStore.wipeWebView(applicationContext)   // saved or cancelled: the browser keeps nothing
        super.onDestroy()
    }
}
