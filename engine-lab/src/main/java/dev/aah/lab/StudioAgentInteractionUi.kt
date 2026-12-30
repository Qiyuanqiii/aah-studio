package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioAgentPrompt(
    controller: StudioAgentInteractionController,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
    onTestsOnly: (() -> Unit)? = null,
    installStarted: Boolean = false,
) {
    val pending by controller.pending.collectAsState()
    val prompt = pending ?: return
    key(prompt.id) {
        Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 6.dp) {
            when (prompt) {
                is StudioAgentQuestion -> StudioQuestionPrompt(prompt, controller, onCancel, onTestsOnly, installStarted)
                is StudioAgentPlan -> StudioPlanPrompt(prompt, controller, onTestsOnly, installStarted)
            }
        }
    }
}

@Composable
internal fun StudioPromptBody(
    maximumHeight: Dp = 420.dp,
    content: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = maximumHeight)) {
        // With a landscape keyboard, pinning the actions can consume the entire viewport.
        val compact = maxHeight < 190.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxWidth().then(if (compact) Modifier.verticalScroll(scroll) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(if (compact) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                content()
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp)) { actions() }
        }
    }
}

@Composable
private fun StudioQuestionPrompt(
    question: StudioAgentQuestion,
    controller: StudioAgentInteractionController,
    onCancel: (() -> Unit)?,
    onTestsOnly: (() -> Unit)?,
    installStarted: Boolean,
) {
    val customIndex = question.choices.size
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    var freeAnswer by rememberSaveable { mutableStateOf("") }
    var tooLong by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val answer = StudioQuestionSelection(question.choices.size, selected, freeAnswer, tooLong)
    StudioPromptBody(content = {
        Text(question.question, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Column(
            if (question.choices.isEmpty()) Modifier else Modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            question.choices.forEachIndexed { index, option ->
                StudioChoiceRow(option.label, option.description, selected = answer.choiceIndex == index) {
                    if (editing) {
                        focus.clearFocus()
                        keyboard?.hide()
                    }
                    selected = index
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (question.choices.isNotEmpty()) {
                    RadioButton(selected = answer.custom, onClick = {
                        selected = customIndex
                        inputFocus.requestFocus()
                    }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics { contentDescription = "使用自定义回答" })
                }
                OutlinedTextField(
                    value = freeAnswer,
                    onValueChange = { text ->
                        // Traversing the form with Tab must not submit a previous draft instead of the chosen option.
                        selected = customIndex
                        tooLong = !text.fitsAgentTextLimit(STUDIO_AGENT_ANSWER_LIMIT)
                        if (!tooLong) freeAnswer = text
                    },
                    modifier = Modifier.weight(1f).focusRequester(inputFocus).onFocusChanged { editing = it.isFocused },
                    shape = MaterialTheme.shapes.medium, maxLines = 4,
                    label = { Text(if (question.choices.isEmpty()) "回答" else "自定义回答") },
                    isError = answer.invalid,
                    supportingText = if (!answer.invalid) null else {
                        {
                            Text(if (tooLong) "回答最多 ${STUDIO_AGENT_ANSWER_LIMIT} 个字符，请缩短后再输入。" else "请检查回答中的特殊字符。",
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                    },
                )
            }
        }
        if (onTestsOnly != null) StudioTestsOnlyExplanation(installStarted)
    }, actions = {
        if (onTestsOnly != null) StudioTestsOnlyAction(onTestsOnly)
        if (onCancel != null) TextButton(onClick = {
            focus.clearFocus()
            keyboard?.hide()
            onCancel()
        }) { Text("取消任务") }
        StudioButton(enabled = answer.canSubmit, onClick = {
            if (controller.answerQuestion(question.id, answer.choiceIndex, answer.freeAnswer)) {
                focus.clearFocus()
                keyboard?.hide()
            }
        }) { Text("提交回答") }
    })
}

@Composable
private fun StudioPlanPrompt(
    plan: StudioAgentPlan,
    controller: StudioAgentInteractionController,
    onTestsOnly: (() -> Unit)?,
    installStarted: Boolean,
) {
    StudioPromptBody(content = {
        Text("审批计划", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(plan.summary, style = MaterialTheme.typography.bodyLarge)
        StudioPlanSteps(plan.steps)
        if (onTestsOnly != null) StudioTestsOnlyExplanation(installStarted)
    }, actions = {
        if (onTestsOnly != null) StudioTestsOnlyAction(onTestsOnly)
        TextButton(onClick = { controller.reviewPlan(plan.id, approved = false) }) { Text("拒绝计划") }
        StudioButton(onClick = { controller.reviewPlan(plan.id, approved = true) }) { Text("批准并继续") }
    })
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
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (progress.goal != null || progress.todos.isNotEmpty()) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("任务进度", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                if (progress.todos.isNotEmpty()) {
                    val completed = progress.todos.count { it.status == StudioAgentTodoStatus.COMPLETED }
                    Text("已完成 $completed / ${progress.todos.size}", style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant)
                }
            }
            progress.goal?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            progress.todos.forEach { todo ->
                val (status, tint) = when (todo.status) {
                    StudioAgentTodoStatus.PENDING -> "待办" to colors.onSurfaceVariant
                    StudioAgentTodoStatus.IN_PROGRESS -> record.status.inProgressTodoLabel() to
                        if (record.status == StudioTaskStatus.RUNNING) colors.primary else colors.onSurfaceVariant
                    StudioAgentTodoStatus.COMPLETED -> "完成" to colors.onSurfaceVariant
                    StudioAgentTodoStatus.BLOCKED -> "受阻" to colors.error
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(todo.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(status, color = tint, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        plan?.let { StudioSavedPlan(it) }
        if (question != null) {
            Text(question.question, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            Text(question.answer?.text ?: "未回答", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun StudioSavedPlan(plan: StudioAgentPlan) {
    var showPlan by rememberSaveable(plan.id) { mutableStateOf(false) }
    val status = when (plan.review) {
        StudioAgentPlanReview.APPROVED -> "计划已批准"
        StudioAgentPlanReview.REJECTED -> "计划已拒绝"
        StudioAgentPlanReview.PENDING -> "计划未审批"
    }
    ToolRow(plan.summary, StudioSymbol.Layers, { showPlan = true }, supporting = status)
    if (showPlan && LocalStudioActive.current) {
        ToolDialogFrame(status, StudioSymbol.Layers, { showPlan = false }) {
            SelectionContainer(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 640.dp).fillMaxWidth()) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(plan.summary, style = MaterialTheme.typography.titleMedium)
                    StudioPlanSteps(plan.steps)
                }
            }
        }
    }
}

@Composable
private fun StudioPlanSteps(steps: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        steps.forEachIndexed { index, step ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${index + 1}.", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text(step, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
