package dev.aah.lab

/** The final row is the custom field. Only the explicitly selected answer may leave the form. */
internal class StudioQuestionSelection(optionCount: Int, selected: Int?, draft: String, tooLong: Boolean) {
    val choiceIndex = selected?.takeIf { it in 0 until optionCount }
    val custom = selected == optionCount
    val invalid = custom && (tooLong || draft.isNotBlank() && studioAgentAnswerText(draft) == null)
    val freeAnswer = if (custom && !invalid) draft else ""
    val canSubmit = choiceIndex != null || freeAnswer.isNotBlank()
}
