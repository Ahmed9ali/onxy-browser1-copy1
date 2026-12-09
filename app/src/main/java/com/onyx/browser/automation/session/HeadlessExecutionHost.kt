package com.onyx.browser.automation.session

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * One hidden WebView for one background session.
 *
 * What this is and is not: it is a real Android WebView (full page loading, JavaScript, timers, cookies, redirects, fetch / XHR /
 * WebSockets - nothing is blocked), only without a visible tab. It is NOT a server-side headless Chromium. To keep the page
 * rendering and its timers running at normal speed the WebView is parked at alpha 0 BEHIND the app's content when a screen is
 * available; without one it is only laid out off screen (pages still run, timers can be throttled by Chromium).
 *
 * Cookies and site storage: with a WebView that supports profiles (androidx.webkit MULTI_PROFILE) the session gets its own profile,
 * so its cookies are separate from the browser's and from other sessions' and are deleted at the end. Without profile support all
 * WebViews share one cookie jar and two sessions on the same site can see each other's cookies.
 */
class HeadlessExecutionHost(private val context: Context, sessionId: String) {
    var webView: WebView? = null
        private set
    var profileName: String? = null
        private set
    private var parent: ViewGroup? = null
    private val safeId = "s" + sessionId.lowercase().filter { it.isLetterOrDigit() }.take(16)

    /** Swallows real finger touches (deviceId != 0) so a parked WebView never steals them; the engine's own synthetic taps pass. */
    private class HiddenWebView(context: Context) : WebView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (event.deviceId != 0) false else super.dispatchTouchEvent(event)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(parentView: ViewGroup?, userAgent: String?): WebView {
        val app = context.applicationContext
        val wv = HiddenWebView(app)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(safeId)
                WebViewCompat.setProfile(wv, safeId)
                profileName = safeId
            } catch (e: Exception) {
                Log.w(TAG, "profile for $safeId not available: ${e.message}")
            }
        }
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (!userAgent.isNullOrBlank()) userAgentString = userAgent
        }
        wv.webViewClient = WebViewClient()
        wv.webChromeClient = object : WebChromeClient() {
            // no Activity is available for dialogs: answer them the way a person who dismisses them would
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { result?.confirm(); return true }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { result?.cancel(); return true }
            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean { result?.cancel(); return true }
            override fun onPermissionRequest(request: PermissionRequest?) { request?.deny() }
            override fun onShowFileChooser(webView: WebView?, filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?): Boolean {
                filePathCallback?.onReceiveValue(null); return true
            }
        }
        val dm = app.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (parentView != null) {
            wv.alpha = 0f
            wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            parentView.addView(wv, 0, FrameLayout.LayoutParams(w, h))
            parent = parentView
        } else {
            wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            wv.layout(0, 0, w, h)
        }
        webView = wv
        return wv
    }

    /**
     * A picture of the hidden page for the "Watch" view, drawn at most [maxWidthPx] wide. It is a software draw of the WebView, so
     * it can come out blank when the system does not render a page that nobody can see; the step list and log stay accurate.
     * Call from the main thread.
     */
    fun snapshot(maxWidthPx: Int = 540): Bitmap? {
        val wv = webView ?: return null
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0) return null
        return try {
            val scale = (maxWidthPx.toFloat() / w).coerceAtMost(1f)
            val bmp = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            wv.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /** Releases the WebView and deletes the session's cookie profile. Safe to call more than once. */
    fun dispose() {
        val wv = webView ?: return
        webView = null
        try { wv.stopLoading() } catch (_: Exception) {}
        try { parent?.removeView(wv) } catch (_: Exception) {}
        parent = null
        try { wv.loadUrl("about:blank") } catch (_: Exception) {}
        try { wv.destroy() } catch (_: Exception) {}
        val name = profileName
        profileName = null
        if (name != null) {
            try { ProfileStore.getInstance().deleteProfile(name) } catch (e: Exception) { Log.w(TAG, "profile $name not deleted: ${e.message}") }
        }
    }

    private companion object { const val TAG = "HeadlessHost" }
}
