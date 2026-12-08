package com.onyx.browser.automation

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/**
 * Independent automation-run bookkeeping. A run owns its own WebView and cancellation Job;
 * the caller supplies the script executor so this coordinator never shares AutomationEngine's
 * single-tab state. The app-wide cap is deliberately small to protect Android memory.
 */
enum class RunStatus { QUEUED, RUNNING, COMPLETED, FAILED, STOPPED }

data class AutomationRunSnapshot(
    val id: String,
    val scriptName: String,
    val url: String,
    val status: RunStatus,
    val currentStep: Int = 0,
    val totalSteps: Int = 0,
    val message: String = "Queued",
    val error: String = "",
    val logs: List<String> = emptyList(),
    val headless: Boolean = false,
    val startedAt: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis(),
)

class AutomationRunHandle internal constructor(val id: String, private val stopAction: (String) -> Unit) {
    fun stop() = stopAction(id)
}

object AutomationRunCoordinator {
    private const val MAX_PARALLEL_RUNS = 2
    private val semaphore = Semaphore(MAX_PARALLEL_RUNS)
    private val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class RunTask(
        val script: AutomationScript,
        val repeatCount: Int,
        val runner: suspend (WebView, AutomationScript, Int, (Int, Int, String) -> Unit) -> Unit,
    )
    private val tasks = ConcurrentHashMap<String, RunTask>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val views = ConcurrentHashMap<String, WebView>()
    private val mutableRuns = MutableStateFlow<List<AutomationRunSnapshot>>(emptyList())
    val runs: StateFlow<List<AutomationRunSnapshot>> = mutableRuns.asStateFlow()

    /** Runner must execute only this run's script against the supplied WebView. */
    fun submit(
        context: Context,
        script: AutomationScript,
        repeatCount: Int = 1,
        runner: suspend (WebView, AutomationScript, Int, (Int, Int, String) -> Unit) -> Unit,
    ): AutomationRunHandle {
        val id = UUID.randomUUID().toString()
        update(AutomationRunSnapshot(id, script.name, script.url, RunStatus.QUEUED,
            totalSteps = script.steps.size * repeatCount.coerceIn(1, 999), headless = script.headlessEnabled,
            logs = listOf("Queued at ${System.currentTimeMillis()}")))
        tasks[id] = RunTask(script, repeatCount, runner)
        runCatching {
            val keepAlive = Intent(context, AutomationKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(keepAlive) else context.startService(keepAlive)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                semaphore.withPermit {
                    updateById(id) { it.copy(status = RunStatus.RUNNING, message = "Preparing isolated WebView", startedAt = System.currentTimeMillis(), logs = (it.logs + "Started").takeLast(100)) }
                    val webView = withContext(Dispatchers.Main) { createRunWebView(context, script.headlessEnabled) }
                    views[id] = webView
                    runner(webView, script, repeatCount.coerceIn(1, 999)) { current, total, message ->
                        updateById(id) { it.copy(currentStep = current.coerceAtLeast(0), totalSteps = total.coerceAtLeast(0), message = message, updatedAt = System.currentTimeMillis(), logs = (it.logs + message).takeLast(100)) }
                    }
                    updateById(id) { it.copy(status = RunStatus.COMPLETED, message = "Completed", updatedAt = System.currentTimeMillis(), logs = (it.logs + "Completed").takeLast(100)) }
                }
            } catch (cancelled: CancellationException) {
                updateById(id) { it.copy(status = RunStatus.STOPPED, message = "Stopped", updatedAt = System.currentTimeMillis(), logs = (it.logs + "Stopped").takeLast(100)) }
                throw cancelled
            } catch (t: Throwable) {
                updateById(id) { it.copy(status = RunStatus.FAILED, message = "Failed", error = (t.message ?: t.javaClass.simpleName).take(500), updatedAt = System.currentTimeMillis(), logs = (it.logs + "ERROR: ${t.message ?: t.javaClass.simpleName}").takeLast(100)) }
            } finally {
                withContext(Dispatchers.Main) { destroyRunWebView(id) }
                jobs.remove(id)
                if (jobs.isEmpty()) runCatching { context.stopService(Intent(context, AutomationKeepAliveService::class.java)) }
            }
        }
        jobs[id] = job
        job.start()
        return AutomationRunHandle(id) { stopId -> jobs[stopId]?.cancel() }
    }

    fun stop(id: String) { jobs[id]?.cancel() }
    fun retry(id: String, context: Context): AutomationRunHandle? {
        val task = tasks[id] ?: return null
        return submit(context, task.script, task.repeatCount, task.runner)
    }
    fun stopAll() { jobs.values.toList().forEach { it.cancel() } }
    fun clearFinished() {
        val active = mutableRuns.value.filter { it.status == RunStatus.RUNNING || it.status == RunStatus.QUEUED }
        val activeIds = active.map { it.id }.toSet()
        tasks.keys.removeAll { it !in activeIds }
        mutableRuns.value = active
    }

    private fun update(run: AutomationRunSnapshot) { mutableRuns.value = (mutableRuns.value.filterNot { it.id == run.id } + run).takeLast(100) }
    private fun updateById(id: String, transform: (AutomationRunSnapshot) -> AutomationRunSnapshot) {
        mutableRuns.value = mutableRuns.value.map { if (it.id == id) transform(it) else it }
    }

    private fun createRunWebView(context: Context, headless: Boolean): WebView {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.isLongClickable = false
        webView.isFocusable = false
        // Keep all network resources and page APIs enabled. Headless means visually hidden, not
        // request interception. This is a hidden WebView, not Chromium's native headless mode.
        if (headless) {
            val activity = context as? Activity
            val content = activity?.findViewById<ViewGroup>(android.R.id.content)
            if (content != null) {
                val host = FrameLayout(context).apply {
                    alpha = 0.01f
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    isClickable = false
                    isFocusable = false
                }
                host.addView(webView, FrameLayout.LayoutParams(-1, -1))
                content.addView(host, 0, ViewGroup.LayoutParams(-1, -1))
                webView.tag = host
            }
        }
        return webView
    }

    private fun destroyRunWebView(id: String) {
        val webView = views.remove(id) ?: return
        try {
            AutomationAdvancedScriptRunner.release(webView)
            (webView.parent as? ViewGroup)?.removeView(webView)
            (webView.tag as? View)?.let { host -> (host.parent as? ViewGroup)?.removeView(host) }
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Throwable) { }
    }
}

@Composable
fun AutomationDashboardScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val runs by AutomationRunCoordinator.runs.collectAsState()
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Automation Dashboard", style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = onBack) { Text("Back") }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Running: ${runs.count { it.status == RunStatus.RUNNING }}")
            Text("Queued: ${runs.count { it.status == RunStatus.QUEUED }}")
            Text("Failed: ${runs.count { it.status == RunStatus.FAILED }}")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { AutomationRunCoordinator.clearFinished() }) { Text("Clear finished") }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(runs.reversed(), key = { it.id }) { run ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(run.scriptName, style = MaterialTheme.typography.titleMedium)
                        Text(run.url, style = MaterialTheme.typography.bodySmall)
                        Text("${run.status} • ${if (run.headless) "Hidden WebView" else "Visible session"}")
                        if (run.totalSteps > 0) LinearProgressIndicator(
                            progress = { (run.currentStep.toFloat() / run.totalSteps).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth())
                        Text("${run.currentStep}/${run.totalSteps} • ${run.totalSteps.minus(run.currentStep).coerceAtLeast(0)} remaining • ${run.message}")
                        if (run.error.isNotBlank()) Text("Error: ${run.error}", color = MaterialTheme.colorScheme.error)
                        run.logs.takeLast(4).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (run.status == RunStatus.RUNNING || run.status == RunStatus.QUEUED) {
                                Button(onClick = { AutomationRunCoordinator.stop(run.id) }) { Text("Stop") }
                            }
                            if (run.status == RunStatus.FAILED || run.status == RunStatus.STOPPED) {
                                OutlinedButton(onClick = { AutomationRunCoordinator.retry(run.id, context) }) { Text("Retry") }
                            }
                        }
                    }
                }
            }
        }
    }
}


/** A self-contained executor for coordinator-owned WebViews. It does not touch AutomationEngine's
 * currentWebView/currentConfig globals, which is what makes simultaneous runs independent. */
object AutomationAdvancedScriptRunner {
    private val documentStartHandlers = java.util.WeakHashMap<WebView, ScriptHandler>()

    suspend fun run(
        webView: WebView,
        script: AutomationScript,
        repeatCount: Int,
        progress: (Int, Int, String) -> Unit,
    ) {
        val steps = script.steps
        val total = steps.size * repeatCount
        var done = 0
        val needs = mutableMapOf<String, Int>()
        val seenTypes = mutableMapOf<String, Int>()
        val confirmOf = setOf("confirmemail", "confirmphone", "confirmpassword")
        for (recorded in steps) {
            if (recorded.kind != StepKind.Field || recorded.customValue.isNotBlank()) continue
            val (base, explicit) = VaultRepository.splitOrdinal(recorded.fieldType)
            if (base.endsWith("checkbox") || base == "choice" || base in confirmOf ||
                (script.temporaryEmailEnabled && base in setOf("email", "otp"))) continue
            val ordinal = if (explicit > 1) explicit else (seenTypes[base] ?: 0) + 1
            if (explicit <= 1) seenTypes[base] = ordinal
            val pool = if (base in setOf("dobyear", "dobmonth", "dobday")) "dob" + if (ordinal > 1) ordinal else ""
                else if (ordinal > 1) base + ordinal else base
            needs[pool] = 1
        }
        for (cycle in 1..repeatCount.coerceIn(1, 999)) {
            val slotOf = Array(steps.size) { "" }
            val seenOfType = mutableMapOf<String, Int>()
            for ((stepIndex, recorded) in steps.withIndex()) {
                if (recorded.kind != StepKind.Field || recorded.customValue.isNotBlank()) continue
                val (base, explicit) = VaultRepository.splitOrdinal(recorded.fieldType)
                val ordinal = if (explicit > 1) explicit else (seenOfType[base] ?: 0) + 1
                if (explicit <= 1) seenOfType[base] = ordinal
                slotOf[stepIndex] = if (ordinal > 1) base + ordinal else base
            }
            val profile = if (needs.isEmpty()) ActiveAutomationProfile(emptyMap(), emptyMap())
                else VaultRepository.acquireMergedProfile(script.groupNames, "series", needs)
                    ?: throw IllegalStateException("No unused data profile is available for this run")
            val fallbackProfile = if (needs.isEmpty()) null else script.defaultGroupName.takeIf { it.isNotBlank() && !script.groupNames.contains(it) }
                ?.let { VaultRepository.acquireMergedProfile(listOf(it), "default", needs) }
            val mailProvider = if (script.temporaryEmailEnabled) {
                val host = runCatching { java.net.URI(script.url).host?.lowercase()?.removePrefix("www.") }.getOrNull()
                    ?: throw IllegalStateException("Temporary email requires a valid QA target URL")
                val targetAllowlist = script.temporaryEmailTargetHosts.map { it.lowercase().removePrefix("www.") }.toSet()
                if (targetAllowlist.isEmpty() || targetAllowlist.none { host == it || host.endsWith(".$it") })
                    throw IllegalStateException("Target host '$host' is not in the temporary-email QA allowlist")
                MailTmTemporaryEmailProvider(script.temporaryEmailDomains.toSet())
            } else null
            val inbox = mailProvider?.createInbox(UUID.randomUUID().toString())
            var generatedDob: String? = null
            val filledByBase = mutableMapOf<String, MutableList<String>>()
            try {
            webView.loadUrl(script.url)
            waitForPage(webView)
            installExecutor(webView)
            var index = 0
            val loops = HashMap<String, Int>()
            while (index < steps.size) {
                val step = steps[index]
                progress(done, total, "Run $cycle/$repeatCount • ${step.displayLabel.ifBlank { step.kind.name }}")
                when (step.kind) {
                    StepKind.Wait -> delay(step.waitMs.coerceIn(0L, 300_000L))
                    StepKind.LoopStart -> loops[step.id] = 1
                    StepKind.LoopEnd -> {
                        var depth = 0
                        val start = (index - 1 downTo 0).firstOrNull { i ->
                            when (steps[i].kind) {
                                StepKind.LoopEnd -> { depth++; false }
                                StepKind.LoopStart -> if (depth == 0) true else { depth--; false }
                                else -> false
                            }
                        }
                        if (start != null) {
                            val head = steps[start]
                            val count = loops[head.id] ?: 1
                            if (count < head.loopTimes.coerceIn(1, 999)) { loops[head.id] = count + 1; index = start + 1; continue }
                            loops.remove(head.id)
                        }
                    }
                    StepKind.Loop -> {
                        val from = steps.indexOfFirst { it.id == step.loopFromId }
                        val to = steps.indexOfFirst { it.id == step.loopToId }
                        val count = loops[step.id] ?: 1
                        if (from >= 0 && to in from until index && count < step.loopTimes.coerceIn(1, 999)) {
                            loops[step.id] = count + 1
                            if (step.waitMs > 0) delay(step.waitMs.coerceIn(0L, 300_000L))
                            index = from
                            continue
                        } else loops.remove(step.id)
                    }
                    StepKind.CaptchaWait -> throw IllegalStateException("This run needs a visible human CAPTCHA check; stop the hidden run and continue in the visible browser")
                    StepKind.DeleteCookies -> {
                        val cleared = call(webView, "clearStorage", JSONObject(), frameHost(step.cssSelector).orEmpty())
                        if (!cleared.optBoolean("ok", false)) throw IllegalStateException("Could not clear origin storage")
                    }
                    else -> {
                        val kind = when (step.kind) {
                            StepKind.Field -> "fill"
                            StepKind.ClickNext, StepKind.Click -> "click"
                            StepKind.Type -> "type"
                            StepKind.Key -> "key"
                            StepKind.Scroll -> "scroll"
                            StepKind.Drag -> "drag"
                            StepKind.WaitFor -> "waitFor"
                            StepKind.Assert -> "assert"
                            StepKind.Mouse -> "mouse"
                            StepKind.Condition -> "condition"
                            StepKind.VerificationLink -> "type"
                            else -> ""
                        }
                        val params = runCatching { JSONObject(step.actionParams) }.getOrElse { JSONObject() }
                        if (step.domId.isNotBlank() && !params.has("id")) params.put("id", step.domId)
                        if (step.cssSelector.isNotBlank() && !params.has("selector")) params.put("selector", plainCss(step.cssSelector))
                        if (step.xpath.isNotBlank() && !params.has("xpath")) params.put("xpath", step.xpath)
                        var filledValue = ""
                        if (step.kind == StepKind.Field) {
                            val (fieldBase, fieldOrdinal) = VaultRepository.splitOrdinal(slotOf[index].ifBlank { step.fieldType })
                            val confirmSource = when (fieldBase) { "confirmemail" -> "email"; "confirmphone" -> "phone"; "confirmpassword" -> "password"; else -> null }
                            val mirrored = confirmSource?.let { source -> filledByBase[source]?.getOrNull(fieldOrdinal - 1) ?: filledByBase[source]?.lastOrNull() }
                            val value = (step.customValue.takeIf { it.isNotBlank() } ?: mirrored ?: run {
                                when {
                                    step.fieldType.endsWith("checkbox") -> "true"
                                    step.fieldType == "choice" -> {
                                        if (step.dataKey.isNotBlank()) profile.fieldByName(step.dataKey) ?: fallbackProfile?.fieldByName(step.dataKey) ?: step.buttonLabel
                                        else profile.fieldByName(step.name) ?: fallbackProfile?.fieldByName(step.name) ?: step.buttonLabel
                                    }
                                    script.temporaryEmailEnabled && (step.fieldType.lowercase().startsWith("email") || step.fieldType.lowercase().startsWith("confirmemail")) -> inbox?.address.orEmpty()
                                    script.temporaryEmailEnabled && step.fieldType.lowercase() == "otp" -> mailProvider?.awaitOtp(inbox ?: throw IllegalStateException("QA inbox is missing")) ?: ""
                                    step.fieldType == "choice" -> step.buttonLabel
                                    else -> profile.resolveForField(slotOf[index].ifBlank { step.fieldType }, step.name, step.tag)
                                        ?: fallbackProfile?.resolveForField(slotOf[index].ifBlank { step.fieldType }, step.name, step.tag)
                                        ?: run {
                                            val base = VaultRepository.splitOrdinal(step.fieldType).first
                                            if (base in setOf("dob", "dobyear", "dobmonth", "dobday")) {
                                                val date = generatedDob ?: run {
                                                    val random = java.util.Random()
                                                    "%02d/%02d/%04d".format(1 + random.nextInt(28), 1 + random.nextInt(12), 1978 + random.nextInt(24)).also { generatedDob = it }
                                                }
                                                val parts = date.split("/")
                                                when (base) { "dobyear" -> parts[2]; "dobmonth" -> parts[1]; "dobday" -> parts[0]; else -> date }
                                            } else ""
                                        }
                                }
                            })
                            if (value.isBlank() && !step.fieldType.endsWith("checkbox")) throw IllegalStateException("No data value available for ${step.displayLabel}")
                            filledValue = value
                            params.put("wanted", value)
                            params.put("fieldType", step.fieldType)
                            params.put("name", step.name)
                            params.put("hints", JSONArray(listOf(step.placeholder, step.ariaLabel, step.displayLabel, step.fieldType).filter { it.isNotBlank() }))
                        }
                        if (step.kind == StepKind.Type && !params.has("wanted")) params.put("wanted", step.customValue)
                        if (step.kind == StepKind.VerificationLink) {
                            val provider = mailProvider ?: throw IllegalStateException("Enable Temporary QA Email to use a verification-link step")
                            val activeInbox = inbox ?: throw IllegalStateException("QA inbox is missing")
                            params.put("wanted", provider.awaitVerificationLink(activeInbox, script.verificationLinkHosts.toSet()))
                        }
                        if (step.kind == StepKind.ClickNext || step.kind == StepKind.Click) {
                            if (step.buttonLabel.isNotBlank() && !params.has("labels")) params.put("labels", JSONArray(listOf(step.buttonLabel)))
                        }
                        var attempt = 0
                        var result = JSONObject()
                        do {
                            result = call(webView, kind, params, frameHost(step.cssSelector).orEmpty())
                            if (result.optBoolean("ok", false)) break
                            attempt++
                            if (attempt <= step.retryCount.coerceIn(0, 10)) delay((250L * attempt).coerceAtMost(2000L))
                        } while (attempt <= step.retryCount.coerceIn(0, 10))
                        if (!result.optBoolean("ok", false) && (step.kind == StepKind.ClickNext || step.kind == StepKind.Click)) {
                            val textHints = listOf(step.buttonLabel, step.ariaLabel, step.displayLabel).filter { it.isNotBlank() && !it.equals("Next button", true) }
                            for (hint in textHints) {
                                val hit = runCatching { AutomationOcrFallback.findText(webView, hint) }.getOrNull() ?: continue
                                if (AutomationOcrFallback.tap(webView, hit)) {
                                    delay(350)
                                    waitForPage(webView, 4_000L)
                                    result = JSONObject().put("ok", true).put("via", "ocr-fallback")
                                    break
                                }
                            }
                        }
                        if (!result.optBoolean("ok", false)) throw IllegalStateException("Step ${index + 1} (${step.displayLabel}) failed: ${result.optString("err")}")
                        if (step.kind == StepKind.Field && filledValue.isNotBlank()) {
                            val base = VaultRepository.splitOrdinal(step.fieldType).first
                            filledByBase.getOrPut(base) { mutableListOf() }.add(filledValue)
                        }
                        if (step.kind == StepKind.Condition && !result.optBoolean("matched", false)) {
                            val next = (index + 1 + params.optInt("skipSteps", 0).coerceAtLeast(0)).coerceAtMost(steps.size)
                            done += (next - index).coerceAtLeast(1)
                            index = next
                            progress(done.coerceAtMost(total), total, "Condition not met; skipped steps")
                            continue
                        }
                        if (step.kind == StepKind.ClickNext || step.kind == StepKind.Click) {
                            delay(400)
                            waitForPage(webView, 4_000L)
                            installExecutor(webView)
                        }
                    }
                }
                done++
                progress(done, total, "Completed step ${index + 1}/${steps.size}")
                index++
            }
            if (needs.isNotEmpty()) VaultRepository.markProfileUsed(profile)
            progress(done.coerceAtMost(total), total, "Completed run cycle $cycle/$repeatCount")
            } finally {
                if (mailProvider != null && inbox != null) runCatching { mailProvider.closeInbox(inbox) }
            }
        }
    }

    private suspend fun installExecutor(webView: WebView) {
        val source = withContext(Dispatchers.IO) {
            webView.context.assets.open("automation/automation_executor.js").bufferedReader().use { it.readText() }
        }
        withContext(Dispatchers.Main) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) && !documentStartHandlers.containsKey(webView)) {
                documentStartHandlers[webView] = WebViewCompat.addDocumentStartJavaScript(webView, source, setOf("*"))
            }
        }
        val present = eval(webView, "return !!window.__ddgExec")
        if (present != "true") withContext(Dispatchers.Main) { webView.evaluateJavascript(source, null) }
        delay(100)
    }

    fun release(webView: WebView) {
        runCatching { documentStartHandlers.remove(webView)?.remove() }
    }

    private suspend fun waitForPage(webView: WebView, timeoutMs: Long = 30_000L) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val state = eval(webView, "return document.readyState")
            if (state == "complete" || state == "interactive") return
            delay(200)
        }
        throw IllegalStateException("Page did not become ready before timeout")
    }

    private fun frameHost(selector: String): String? {
        val prefix = "@@frame:"
        if (!selector.startsWith(prefix)) return null
        val end = selector.indexOf("@@", prefix.length)
        return if (end > prefix.length) selector.substring(prefix.length, end) else null
    }

    private fun plainCss(selector: String): String {
        val host = frameHost(selector) ?: return selector
        val end = selector.indexOf("@@", "@@frame:".length)
        return selector.substring(end + 2)
    }

    private suspend fun call(webView: WebView, kind: String, params: JSONObject, frameHost: String = ""): JSONObject {
        val raw = eval(webView, "return await window.__ddgExec.run(${JSONObject.quote(kind)}, $params, ${JSONObject.quote(frameHost)})")
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("ok", false).put("err", "Invalid executor response") }
    }

    private suspend fun eval(webView: WebView, body: String): String = withContext(Dispatchers.Main) {
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            try {
                webView.evaluateJavascript("(async function(){try{$body}catch(e){return 'ERR:'+e.message}})()") { raw ->
                    if (!cont.isActive) return@evaluateJavascript
                    val value = try { JSONArray("[$raw]").optString(0) } catch (_: Throwable) { raw.orEmpty().trim('"') }
                    cont.resumeWith(Result.success(value))
                }
            } catch (t: Throwable) { if (cont.isActive) cont.resumeWith(Result.success("ERR:${t.message}")) }
        }
    }
}

/** Keeps user-started long automation runs alive while Android applies normal foreground-service limits. */
class AutomationKeepAliveService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Automation runs", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else Notification.Builder(this)
        startForeground(NOTIFICATION_ID, notification
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Onyx automation running")
            .setContentText("Your requested test runs are active")
            .setOngoing(true)
            .build())
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    companion object { private const val CHANNEL_ID = "onyx_automation_runs"; private const val NOTIFICATION_ID = 7402 }
}

/** Provider boundary keeps temporary inbox implementation replaceable and testable. */
interface TemporaryEmailProvider {
    suspend fun createInbox(runId: String): TemporaryInbox
    suspend fun awaitOtp(inbox: TemporaryInbox, timeoutMs: Long = 120_000L): String
    suspend fun awaitVerificationLink(inbox: TemporaryInbox, allowedHosts: Set<String>, timeoutMs: Long = 120_000L): String
    suspend fun closeInbox(inbox: TemporaryInbox)
}

data class TemporaryInbox(val address: String, internal val password: String, internal val token: String, val provider: String, internal val accountId: String = "")

/** Mail.tm integration intended for explicitly allowlisted QA/test domains only. */
class MailTmTemporaryEmailProvider(
    allowedDomains: Set<String>,
    private val minimumCreateIntervalMs: Long = 60_000L,
) : TemporaryEmailProvider {
    private val domains = allowedDomains.map { it.trim().lowercase().removePrefix("@") }.filter { it.isNotBlank() }.toSet()
    private val base = "https://api.mail.tm"
    private companion object { val globalLastCreate = AtomicLong(0L) }

    init { require(domains.isNotEmpty()) { "At least one approved test inbox domain is required" } }

    override suspend fun createInbox(runId: String): TemporaryInbox = withContext(Dispatchers.IO) {
        while (true) {
            val previous = globalLastCreate.get()
            val wait = (previous + minimumCreateIntervalMs - System.currentTimeMillis()).coerceAtLeast(0L)
            if (wait > 0) delay(wait)
            if (globalLastCreate.compareAndSet(previous, System.currentTimeMillis())) break
        }
        val available = request("GET", "$base/domains?page=1", null, null).optJSONArray("hydra:member") ?: JSONArray()
        val domain = (0 until available.length()).mapNotNull { available.optJSONObject(it)?.optString("domain") }
            .firstOrNull { it.lowercase() in domains }
            ?: throw IllegalStateException("Mail.tm has no available domain in the configured QA allowlist")
        val local = "qa" + runId.replace("-", "").take(18).lowercase()
        val password = UUID.randomUUID().toString() + "A9!"
        val address = "$local@$domain"
        val created = request("POST", "$base/accounts", JSONObject().put("address", address).put("password", password), null)
        val auth = request("POST", "$base/token", JSONObject().put("address", address).put("password", password), null)
        TemporaryInbox(address, password, auth.optString("token").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Mail.tm did not return an access token"), "mail.tm", created.optString("id"))
    }

    override suspend fun awaitOtp(inbox: TemporaryInbox, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(5_000L, 300_000L)
        while (System.currentTimeMillis() < deadline) {
            val list = request("GET", "$base/messages?page=1", null, inbox.token).optJSONArray("hydra:member") ?: JSONArray()
            for (i in 0 until list.length()) {
                val id = list.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() } ?: continue
                val msg = request("GET", "$base/messages/$id", null, inbox.token)
                val body = listOf(msg.optString("subject"), msg.optString("intro"), msg.optString("text"), msg.optString("html")).joinToString(" ")
                val match = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)").matcher(body)
                if (match.find()) return@withContext match.group(1)
            }
            delay(3_000L)
        }
        throw IllegalStateException("Timed out waiting for a QA verification code")
    }

    override suspend fun awaitVerificationLink(inbox: TemporaryInbox, allowedHosts: Set<String>, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val hosts = allowedHosts.map { it.trim().lowercase().removePrefix("www.") }.filter { it.isNotBlank() }.toSet()
        require(hosts.isNotEmpty()) { "An explicit verification-link host allowlist is required" }
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(5_000L, 300_000L)
        val urlPattern = Pattern.compile("""https?://[^\s"'<>]+""", Pattern.CASE_INSENSITIVE)
        while (System.currentTimeMillis() < deadline) {
            val list = request("GET", "$base/messages?page=1", null, inbox.token).optJSONArray("hydra:member") ?: JSONArray()
            for (i in 0 until list.length()) {
                val id = list.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() } ?: continue
                val msg = request("GET", "$base/messages/$id", null, inbox.token)
                val body = listOf(msg.optString("intro"), msg.optString("text"), msg.optString("html")).joinToString(" ")
                val matcher = urlPattern.matcher(body)
                while (matcher.find()) {
                    val candidate = matcher.group().trimEnd('.', ',', ')', ']', ';')
                    val host = runCatching { java.net.URI(candidate).host?.lowercase()?.removePrefix("www.") }.getOrNull()
                    if (host != null && hosts.any { host == it || host.endsWith(".$it") }) return@withContext candidate
                }
            }
            delay(3_000L)
        }
        throw IllegalStateException("Timed out waiting for an allowlisted verification link")
    }

    override suspend fun closeInbox(inbox: TemporaryInbox) {
        if (inbox.accountId.isBlank()) return
        withContext(Dispatchers.IO) {
            val connection = (URL("$base/accounts/${inbox.accountId}").openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Authorization", "Bearer ${inbox.token}")
            }
            try { connection.responseCode } finally { connection.disconnect() }
        }
    }

    private fun request(method: String, endpoint: String, body: JSONObject?, token: String?): JSONObject {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/ld+json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            if (body != null) OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.let { InputStreamReader(it, Charsets.UTF_8).use { reader -> reader.readText() } }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("Mail.tm HTTP $code: ${raw.take(200)}")
            return if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } finally { conn.disconnect() }
    }
}
