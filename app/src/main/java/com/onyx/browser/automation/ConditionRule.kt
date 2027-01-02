package com.onyx.browser.automation

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/*
 * "If ... then" rules of a script: after one step, wait for something to show on the page; if it does, run a list of actions.
 * Kept apart from the steps, so a script without rules runs exactly as before and an older app simply does not see them.
 */

enum class RuleCheck { Text, Element, Css }

enum class RuleActionKind { Wait, Click, Refresh, Rerun, Stop }

data class RuleAction(
    val kind: RuleActionKind,
    /** Click: the name on the button. */
    val text: String = "",
    /** Rerun: the step to start again from; blank = the whole script, from loading its address. */
    val stepId: String = "",
    val waitMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind.name); put("text", text); put("stepId", stepId); put("waitMs", waitMs)
    }

    companion object {
        // an action this version does not know must not be skipped over in silence: it stops the run
        fun fromJson(json: JSONObject) = RuleAction(
            kind = runCatching { RuleActionKind.valueOf(json.optString("kind")) }.getOrDefault(RuleActionKind.Stop),
            text = json.optString("text").take(120),
            stepId = json.optString("stepId"),
            waitMs = json.optLong("waitMs", 0L),
        )
    }
}

data class ConditionRule(
    val id: String = UUID.randomUUID().toString(),
    val afterStepId: String,
    val check: RuleCheck = RuleCheck.Text,
    /** Any one of these is enough. */
    val phrases: List<String>,
    val waitMs: Long = 5_000L,
    val actions: List<RuleAction>,
    /** How many times in a row it may act before the run stops. */
    val maxTries: Int = 3,
    /** ... and how long that may take in total. */
    val maxMinutes: Int = 5,
) {
    /** "This email is already used" / "a" or "b" — for lists, status lines and the run log. */
    val title: String
        get() {
            val first = phrases.firstOrNull().orEmpty().let { if (it.length > 40) it.take(39) + "\u2026" else it }
            return "\"" + first + "\"" + if (phrases.size > 1) " (+${phrases.size - 1})" else ""
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("afterStepId", afterStepId)
        put("check", check.name)
        put("phrases", JSONArray().apply { phrases.forEach { put(it) } })
        put("waitMs", waitMs)
        put("actions", JSONArray().apply { actions.forEach { put(it.toJson()) } })
        put("maxTries", maxTries)
        put("maxMinutes", maxMinutes)
    }

    companion object {
        const val MAX_RULES = 20
        const val MAX_PHRASES = 10
        const val MAX_ACTIONS = 10

        fun fromJson(json: JSONObject): ConditionRule {
            val p = json.optJSONArray("phrases") ?: JSONArray()
            val a = json.optJSONArray("actions") ?: JSONArray()
            return ConditionRule(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                afterStepId = json.optString("afterStepId"),
                check = runCatching { RuleCheck.valueOf(json.optString("check")) }.getOrDefault(RuleCheck.Text),
                phrases = (0 until minOf(p.length(), MAX_PHRASES)).map { p.optString(it).take(200) }.filter { it.isNotBlank() },
                waitMs = json.optLong("waitMs", 5_000L).coerceIn(0L, 120_000L),
                actions = (0 until minOf(a.length(), MAX_ACTIONS)).map { RuleAction.fromJson(a.getJSONObject(it)) },
                maxTries = json.optInt("maxTries", 3).coerceIn(1, 50),
                maxMinutes = json.optInt("maxMinutes", 5).coerceIn(1, 120),
            )
        }

        /** What is wrong with a rule, in words for the person; null when it can run. [stepIds] in script order. */
        fun problem(rule: ConditionRule, stepIds: List<String>): String? {
            val after = stepIds.indexOf(rule.afterStepId)
            if (after < 0) return "the step it comes after was deleted"
            if (rule.phrases.isEmpty()) return "nothing to look for"
            if (rule.actions.isEmpty()) return "no action"
            rule.actions.forEachIndexed { i, a ->
                if (a.kind == RuleActionKind.Click && a.text.isBlank()) return "a click has no button name"
                if (a.kind == RuleActionKind.Rerun && a.stepId.isNotBlank()) {
                    val target = stepIds.indexOf(a.stepId)
                    if (target < 0) return "the step to run again from was deleted"
                    if (target > after) return "it can only run again from step ${after + 1} or earlier"
                }
                if ((a.kind == RuleActionKind.Rerun || a.kind == RuleActionKind.Stop) && i != rule.actions.lastIndex)
                    return "\"run again\" and \"stop\" must be the last action"
            }
            return null
        }
    }
}

/** What a watch knows about its rule right now. */
data class RuleSight(
    /** on screen at this moment */
    val now: Boolean,
    /** it appeared since the watch was started (stays true when it is gone again) */
    val fresh: Boolean,
)

enum class RuleVerdict { Wait, Fire, Pass, Unsure }

/** How often each rule acted, so a run can never go round for ever. Copied into the resume point on Pause. */
class RuleLedger(
    private val tries: HashMap<String, Int> = HashMap(),
    private val since: HashMap<String, Long> = HashMap(),
    private var total: Int = 0,
) {
    fun copy() = RuleLedger(HashMap(tries), HashMap(since), total)
    fun tries(ruleId: String) = tries[ruleId] ?: 0

    /** The condition did not show: the row of tries is over. */
    fun passed(ruleId: String) {
        tries.remove(ruleId)
        since.remove(ruleId)
    }

    /** Counts one firing. Returns why the run has to stop instead, or null to go on with the actions. */
    fun fire(rule: ConditionRule, now: Long): String? {
        val n = tries(rule.id)
        if (n >= rule.maxTries) return "${rule.title} still showed after ${rule.maxTries} tries"
        val start = since.getOrPut(rule.id) { now }
        if (now - start > rule.maxMinutes * 60_000L) return "${rule.title} kept showing for more than ${rule.maxMinutes} minutes"
        if (total >= MAX_FIRINGS) return "the rules acted $MAX_FIRINGS times in one run of the script"
        tries[rule.id] = n + 1
        total++
        return null
    }

    companion object {
        const val MAX_FIRINGS = 200

        /**
         * The first time, anything on screen counts. After the rule has acted once, the page may still show the message of the
         * last try: only a new appearance counts, and an old one still standing at the end is not guessed about.
         */
        fun verdict(sight: RuleSight, retry: Boolean, timeUp: Boolean): RuleVerdict = when {
            sight.fresh || (!retry && sight.now) -> RuleVerdict.Fire
            !timeUp -> RuleVerdict.Wait
            sight.now -> RuleVerdict.Unsure
            else -> RuleVerdict.Pass
        }
    }
}
