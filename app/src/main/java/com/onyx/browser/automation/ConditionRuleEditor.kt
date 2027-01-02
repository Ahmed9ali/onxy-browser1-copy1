package com.onyx.browser.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

/** The "If ... then" part of a script's page: its rules, and what they did the last time. */
@Composable
fun ConditionSection(
    scriptId: String,
    steps: List<RecordedStep>,
    rules: List<ConditionRule>,
    onChange: (List<ConditionRule>) -> Unit,
) {
    var editing by remember { mutableStateOf<ConditionRule?>(null) }
    var adding by remember { mutableStateOf(false) }
    val stepIds = steps.map { it.id }
    val choices = steps.filter { canCarryRule(it) }

    Spacer(Modifier.height(16.dp))
    Text("If conditions", color = AutomationTheme.colors.text.primary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(4.dp))
    Text(
        "Checked after a step. If it shows on the page, the actions run; if not, the script carries on.",
        color = AutomationTheme.colors.text.secondary, fontSize = 12.sp,
    )
    Spacer(Modifier.height(8.dp))
    rules.forEach { rule ->
        val problem = ConditionRule.problem(rule, stepIds)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = AutomationTheme.colors.backgrounds.surface,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable { editing = rule },
        ) {
            Column(Modifier.padding(12.dp)) {
                val after = stepIds.indexOf(rule.afterStepId)
                Text(
                    (if (after >= 0) "After step ${after + 1}" else "Step deleted") + ": if ${rule.title} shows",
                    color = AutomationTheme.colors.text.primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    rule.actions.joinToString(", then ") { actionText(it, stepIds) } + " · up to ${rule.maxTries} tries",
                    color = AutomationTheme.colors.text.secondary, fontSize = 12.sp,
                )
                if (problem != null) Text("Needs fixing: $problem", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }
    }
    if (choices.isEmpty()) {
        Text("Record or add a step first, then a condition can follow it.", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
    } else if (rules.size < ConditionRule.MAX_RULES) {
        DdgSecondaryButton(text = "Add if condition", onClick = { adding = true })
    }

    val log = remember(scriptId) { AutomationScriptRepository.runLog(scriptId) }
    if (rules.isNotEmpty() && log.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text("Last run", color = AutomationTheme.colors.text.primary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        log.takeLast(15).forEach { Text(it, color = AutomationTheme.colors.text.secondary, fontSize = 12.sp) }
    }

    val current = editing
    if (choices.isNotEmpty() && (adding || current != null)) {
        ConditionRuleDialog(
            initial = current,
            steps = steps,
            onSave = { saved ->
                onChange(if (rules.any { it.id == saved.id }) rules.map { if (it.id == saved.id) saved else it } else rules + saved)
                adding = false; editing = null
            },
            onDelete = current?.let { r -> { onChange(rules.filter { it.id != r.id }); editing = null } },
            onDismiss = { adding = false; editing = null },
        )
    }
}

/** Loop marks and CAPTCHA waits are not things a page answers to. */
private fun canCarryRule(step: RecordedStep) = !step.isLoop && !step.isCaptchaWait

private fun actionText(a: RuleAction, stepIds: List<String>): String = when (a.kind) {
    RuleActionKind.Wait -> "wait ${a.waitMs / 1000}s"
    RuleActionKind.Click -> "click \"${a.text}\""
    RuleActionKind.Refresh -> "refresh the page"
    RuleActionKind.Rerun -> if (a.stepId.isBlank()) "run again from the start" else "run again from step ${stepIds.indexOf(a.stepId) + 1}"
    RuleActionKind.Stop -> "stop"
}

@Composable
private fun ConditionRuleDialog(
    initial: ConditionRule?,
    steps: List<RecordedStep>,
    onSave: (ConditionRule) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val stepIds = steps.map { it.id }
    val choices = steps.filter { canCarryRule(it) }
    var after by remember {
        mutableStateOf(initial?.afterStepId?.takeIf { it in stepIds } ?: (choices.lastOrNull { it.isClickNext } ?: choices.last()).id)
    }
    var check by remember { mutableStateOf(initial?.check ?: RuleCheck.Text) }
    var phrases by remember { mutableStateOf(initial?.phrases?.joinToString("\n").orEmpty()) }
    var seconds by remember { mutableStateOf(((initial?.waitMs ?: 5_000L) / 1000L).toString()) }
    var tries by remember { mutableStateOf((initial?.maxTries ?: 3).toString()) }
    var minutes by remember { mutableStateOf((initial?.maxMinutes ?: 5).toString()) }
    var actions by remember { mutableStateOf(initial?.actions ?: emptyList()) }

    val draft = ConditionRule(
        id = initial?.id ?: remember { java.util.UUID.randomUUID().toString() },
        afterStepId = after,
        check = check,
        phrases = phrases.split("\n").map { it.trim() }.filter { it.isNotBlank() }.take(ConditionRule.MAX_PHRASES),
        waitMs = (seconds.toLongOrNull() ?: 5L).coerceIn(0L, 120L) * 1000L,
        actions = actions,
        maxTries = (tries.toIntOrNull() ?: 3).coerceIn(1, 50),
        maxMinutes = (minutes.toIntOrNull() ?: 5).coerceIn(1, 120),
    )
    val problem = ConditionRule.problem(draft, stepIds)

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = AutomationTheme.colors.backgrounds.surface) {
            Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
                Text("If condition", fontWeight = FontWeight.Bold, fontSize = 18.sp)

                Label("Check after step")
                StepPicker(choices, stepIds, after) { after = it }

                Label("What to look for")
                Choice("Words shown on the page", check == RuleCheck.Text) { check = RuleCheck.Text }
                Choice("A button, link or box with this name", check == RuleCheck.Element) { check = RuleCheck.Element }
                Choice("A CSS selector (advanced)", check == RuleCheck.Css) { check = RuleCheck.Css }
                OutlinedTextField(
                    value = phrases,
                    onValueChange = { phrases = it },
                    label = { Text("One per line; any of them counts", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                Spacer(Modifier.height(8.dp))
                NumberBox("Wait for it up to (seconds)", seconds) { seconds = it }

                Label("If it shows, do this")
                actions.forEachIndexed { i, a ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}. ${actionText(a, stepIds)}", modifier = Modifier.weight(1f), fontSize = 14.sp, color = AutomationTheme.colors.text.primary)
                        TextButton(onClick = { actions = actions.filterIndexed { k, _ -> k != i } }) { Text("Remove") }
                    }
                    fun set(changed: RuleAction) { actions = actions.mapIndexed { k, old -> if (k == i) changed else old } }
                    when (a.kind) {
                        RuleActionKind.Click -> OutlinedTextField(
                            value = a.text,
                            onValueChange = { set(a.copy(text = it.take(120))) },
                            label = { Text("Name written on the button", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        RuleActionKind.Wait -> NumberBox("Seconds", if (a.waitMs == 0L) "" else (a.waitMs / 1000L).toString()) {
                            set(a.copy(waitMs = (it.toLongOrNull() ?: 0L).coerceIn(0L, 300L) * 1000L))
                        }
                        RuleActionKind.Rerun -> {
                            Choice("From the start (loads the page again)", a.stepId.isBlank()) { set(a.copy(stepId = "")) }
                            Choice("From a step, on the page as it is", a.stepId.isNotBlank()) { if (a.stepId.isBlank()) set(a.copy(stepId = after)) }
                            if (a.stepId.isNotBlank()) {
                                val upTo = stepIds.indexOf(after)
                                StepPicker(choices.filter { stepIds.indexOf(it.id) <= upTo }, stepIds, a.stepId) { set(a.copy(stepId = it)) }
                            }
                        }
                        else -> {}
                    }
                }
                val closed = actions.lastOrNull()?.kind.let { it == RuleActionKind.Rerun || it == RuleActionKind.Stop }
                if (!closed && actions.size < ConditionRule.MAX_ACTIONS) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        AddAction("Click") { actions = actions + RuleAction(RuleActionKind.Click) }
                        AddAction("Wait") { actions = actions + RuleAction(RuleActionKind.Wait, waitMs = 2_000L) }
                        AddAction("Refresh") { actions = actions + RuleAction(RuleActionKind.Refresh) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        AddAction("Run again") { actions = actions + RuleAction(RuleActionKind.Rerun) }
                        AddAction("Stop") { actions = actions + RuleAction(RuleActionKind.Stop) }
                    }
                }

                Label("Limits")
                NumberBox("Stop after this many tries in a row", tries) { tries = it }
                NumberBox("... or after this many minutes of trying", minutes) { minutes = it }

                Spacer(Modifier.height(12.dp))
                if (problem != null) {
                    Text("To save: $problem", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                }
                DdgPrimaryButton(text = "Save condition", onClick = { if (problem == null) onSave(draft) })
                if (onDelete != null) {
                    Spacer(Modifier.height(8.dp))
                    DdgSecondaryButton(text = "Delete condition", onClick = onDelete)
                }
                Spacer(Modifier.height(8.dp))
                DdgSecondaryButton(text = "Cancel", onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Spacer(Modifier.height(16.dp))
    Text(text, color = AutomationTheme.colors.text.secondary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(text, fontSize = 13.sp, color = AutomationTheme.colors.text.primary)
    }
}

@Composable
private fun StepPicker(choices: List<RecordedStep>, stepIds: List<String>, selected: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun name(id: String): String {
        val i = stepIds.indexOf(id)
        return choices.firstOrNull { it.id == id }?.let { "${i + 1}. ${it.displayLabel}" } ?: "Choose a step"
    }
    Box {
        Text(
            name(selected) + "  \u25BE",
            fontSize = 14.sp,
            color = AutomationTheme.colors.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .background(AutomationTheme.colors.backgrounds.background, RoundedCornerShape(8.dp))
                .clickable { open = true }
                .padding(12.dp),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { step ->
                DropdownMenuItem(text = { Text(name(step.id)) }, onClick = { onPick(step.id); open = false })
            }
        }
    }
}

@Composable
private fun NumberBox(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter { c -> c.isDigit() }.take(3)) },
        label = { Text(label, fontSize = 12.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AddAction(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text("+ $text") }
}
