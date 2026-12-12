package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioAgentPrompt(
    controller: StudioAgentInteractionController,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    val pending by controller.pending.collectAsState()
    val prompt = pending ?: return
    val colors = MaterialTheme.colorScheme
    key(prompt.id) {
        Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant)) {
            when (prompt) {
                is StudioAgentQuestion -> StudioQuestionPrompt(prompt, controller, onCancel)
                is StudioAgentPlan -> StudioPlanPrompt(prompt, controller)
            }
        }
    }
}

@Composable
private fun StudioQuestionPrompt(
    question: StudioAgentQuestion,
    controller: StudioAgentInteractionController,
    onCancel: (() -> Unit)?,
) {
    var choice by rememberSaveable { mutableStateOf<Int?>(null) }
    var freeAnswer by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    Column(Modifier.heightIn(max = 380.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("等待回答", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(question.question, style = MaterialTheme.typography.bodyLarge)
            if (question.choices.isNotEmpty()) {
                Column(Modifier.selectableGroup()) {
                    question.choices.forEachIndexed { index, option ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(choice == index, role = Role.RadioButton, onClick = {
                                focus.clearFocus()
                                keyboard?.hide()
                                choice = index
                            }),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            RadioButton(selected = choice == index, onClick = null)
                            Column(Modifier.weight(1f).padding(vertical = 5.dp)) {
                                Text(option.label, style = MaterialTheme.typography.bodyMedium)
                                option.description?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
            OutlinedTextField(value = freeAnswer, onValueChange = { text ->
                if (text.length <= STUDIO_AGENT_ANSWER_LIMIT) {
                    freeAnswer = text
                    choice = null
                }
            }, modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) choice = null }, maxLines = 4,
                label = { Text(if (question.choices.isEmpty()) "回答" else "自定义回答") })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (onCancel != null) TextButton(onClick = onCancel) { Text("取消任务") }
            Button(enabled = choice != null || studioAgentAnswerText(freeAnswer) != null, onClick = {
                if (controller.answerQuestion(question.id, choice, freeAnswer)) {
                    focus.clearFocus()
                    keyboard?.hide()
                }
            }) { Text("提交回答") }
        }
    }
}

@Composable
private fun StudioPlanPrompt(plan: StudioAgentPlan, controller: StudioAgentInteractionController) {
    Column(Modifier.heightIn(max = 340.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("审批计划", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(plan.summary, style = MaterialTheme.typography.bodyLarge)
            StudioPlanSteps(plan.steps)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = { controller.reviewPlan(plan.id, approved = false) }) { Text("拒绝计划") }
            Button(onClick = { controller.reviewPlan(plan.id, approved = true) }) { Text("批准并继续") }
        }
    }
}

@Composable
internal fun StudioAgentProgress(execution: StudioTaskExecution?, saved: StudioTaskRecord?) {
    val record = (if (execution == null) saved else execution.records.collectAsState().value) ?: return
    val progress = record.agentProgress
    val interactive = execution != null && record.status == StudioTaskStatus.RUNNING
    val plan = progress.plan?.takeUnless {
        interactive && record.changeId == it.changeId && it.review == StudioAgentPlanReview.PENDING
    }
    val question = progress.question?.takeUnless {
        interactive && record.changeId == it.changeId && it.answer == null
    }
    if (progress.goal == null && progress.todos.isEmpty() && plan == null && question == null) return
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("任务进度", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                if (progress.todos.isNotEmpty()) {
                    val completed = progress.todos.count { it.status == StudioAgentTodoStatus.COMPLETED }
                    Text("$completed / ${progress.todos.size} 已完成", style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant)
                }
            }
            progress.goal?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            progress.todos.forEach { todo ->
                val (status, tint) = when (todo.status) {
                    StudioAgentTodoStatus.PENDING -> "待办" to colors.onSurfaceVariant
                    StudioAgentTodoStatus.IN_PROGRESS -> "进行中" to colors.primary
                    StudioAgentTodoStatus.COMPLETED -> "完成" to colors.onSurfaceVariant
                    StudioAgentTodoStatus.BLOCKED -> "受阻" to colors.error
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(todo.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text(status, color = tint, style = MaterialTheme.typography.labelMedium)
                }
            }
            plan?.let { StudioSavedPlan(it) }
            if (question != null) {
                HorizontalDivider(color = colors.outlineVariant)
                Text(question.question, style = MaterialTheme.typography.bodySmall)
                Text(question.answer?.text ?: "未回答", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun StudioSavedPlan(plan: StudioAgentPlan) {
    var expanded by rememberSaveable(plan.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val status = when (plan.review) {
        StudioAgentPlanReview.APPROVED -> "计划已批准"
        StudioAgentPlanReview.REJECTED -> "计划已拒绝"
        StudioAgentPlanReview.PENDING -> "计划未获审批"
    }
    HorizontalDivider(color = colors.outlineVariant)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(role = Role.Button) { expanded = !expanded }
        .semantics { stateDescription = if (expanded) "已展开" else "已折叠" },
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(status, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text(plan.summary, style = MaterialTheme.typography.bodySmall)
        }
        StudioMark(StudioSymbol.Down, Modifier.rotate(if (expanded) 180f else 0f), colors.onSurfaceVariant)
    }
    if (expanded) StudioPlanSteps(plan.steps)
}

@Composable
private fun StudioPlanSteps(steps: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        steps.forEachIndexed { index, step ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("${index + 1}.", style = MaterialTheme.typography.bodyMedium)
                Text(step, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
