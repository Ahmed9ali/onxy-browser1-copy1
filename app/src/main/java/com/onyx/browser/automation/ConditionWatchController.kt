package com.onyx.browser.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Watches the page for the rules of one run (automation_condition.js). A watch is started BEFORE the step that may cause the
 * message, and looked at all the while the step runs, so a message that is gone again before the step ends is still caught.
 * One instance per run; [close] ends it.
 *
 * [eval] runs a JavaScript function body in the page and returns its result; [prepare] puts the scripts into the page.
 */
class ConditionWatchController(
    private val scope: CoroutineScope,
    private val eval: suspend (String) -> String,
    private val prepare: suspend () -> Unit,
) {
    private class Watch(val rule: ConditionRule, val id: String) {
        var armed = false
        var now = false
        var fresh = false
        var error = ""
    }

    private val watches = LinkedHashMap<String, Watch>()   // by rule id
    private val mutex = Mutex()
    private var job: Job? = null
    private var serial = 0

    /** Starts watching for [rule] unless that is already under way. With [oldCounts] what is on screen now counts as new. */
    suspend fun arm(rule: ConditionRule, oldCounts: Boolean = false) {
        if (watches.containsKey(rule.id)) return
        val w = Watch(rule, rule.id + "#" + (++serial))
        if (oldCounts) w.armed = true
        watches[rule.id] = w
        poll()
        if (job?.isActive != true) job = scope.launch {
            while (isActive) {
                delay(250)
                // one failed look (a page being torn down) must not take the app with it; the next one tries again
                try { poll() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
        }
    }

    fun disarm(ruleId: String) {
        watches.remove(ruleId)
        if (watches.isEmpty()) { job?.cancel(); job = null }
    }

    fun close() {
        watches.clear()
        job?.cancel()
        job = null
    }

    fun sight(ruleId: String) = watches[ruleId].let { RuleSight(now = it?.now == true, fresh = it?.fresh == true) }
    fun error(ruleId: String) = watches[ruleId]?.error.orEmpty()
    /** False until the page has answered at least once for this rule. */
    fun seenPage(ruleId: String) = watches[ruleId]?.armed == true
    fun watchId(ruleId: String) = watches[ruleId]?.id.orEmpty()

    class Result(val fired: ConditionRule? = null, val stop: String? = null)

    /**
     * After a step: waits until one of its rules shows (the first in the list wins) or all of their times are up.
     * [Result.stop] says why the run must end instead of guessing.
     */
    suspend fun check(rules: List<ConditionRule>, ledger: RuleLedger, clock: () -> Long = System::currentTimeMillis): Result {
        val open = rules.toMutableList()
        var unsure: ConditionRule? = null
        val start = clock()
        while (open.isNotEmpty()) {
            val waited = clock() - start
            var answered = true
            if (open.any { waited >= it.waitMs }) {
                // the last look: twice, so frames have answered too
                poll(); delay(200); answered = poll()
            }
            for (rule in open.toList()) {
                error(rule.id).takeIf { it.isNotBlank() }?.let { return Result(stop = "${rule.title}: $it") }
                val timeUp = waited >= rule.waitMs
                if (timeUp && (!answered || !seenPage(rule.id))) {
                    if (waited < rule.waitMs + PAGE_SILENT_MS) continue   // the page is busy loading: give it a little longer
                    return Result(stop = "the page did not answer, so ${rule.title} could not be checked")
                }
                when (RuleLedger.verdict(sight(rule.id), ledger.tries(rule.id) > 0, timeUp)) {
                    RuleVerdict.Fire -> return Result(fired = rule)
                    RuleVerdict.Pass -> { ledger.passed(rule.id); disarm(rule.id); open.remove(rule) }
                    RuleVerdict.Unsure -> { unsure = rule; open.remove(rule) }
                    RuleVerdict.Wait -> {}
                }
            }
            if (open.isNotEmpty()) delay(200)
        }
        return Result(stop = unsure?.let { "${it.title} was still on the page from the last try, so it cannot be told whether it is new" })
    }

    /** One look at the page. False when the page gave no answer (it is between two documents, or hung). */
    suspend fun poll(): Boolean = mutex.withLock {
        val list = watches.values.toList()
        if (list.isEmpty()) return@withLock true
        val specs = JSONArray()
        for (w in list) specs.put(
            JSONObject().put("id", w.id).put("kind", w.rule.check.name.lowercase())
                .put("phrases", JSONArray().apply { w.rule.phrases.forEach { put(it) } })
                .put("baseline", !w.armed),
        )
        var answer = eval("return window.__ruleWatch ? window.__ruleWatch.poll($specs) : 'none';")
        if (answer.trim('"') == "none") {
            prepare()
            answer = eval("return window.__ruleWatch ? window.__ruleWatch.poll($specs) : 'none';")
        }
        val json = try { JSONObject(answer) } catch (_: Exception) { return@withLock false }
        var all = true
        for (w in list) {
            val s = json.optJSONObject(w.id)
            if (s == null) { all = false; continue }
            w.armed = true
            w.now = s.optBoolean("now", false)
            if (s.optBoolean("fresh", false)) w.fresh = true
            w.error = s.optString("err")
        }
        all
    }

    private companion object {
        const val PAGE_SILENT_MS = 8_000L
    }
}
