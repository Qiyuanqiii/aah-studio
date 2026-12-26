package dev.aah.gradleworker

internal data class GradleSelection(
    val tasks: List<String>,
    val testFilter: String? = null,
    val listTasks: Boolean = false,
) {
    val testTasks = tasks.filter { it.substringAfterLast(':').startsWith("test") }

    init {
        if (listTasks) {
            require(tasks.isEmpty() && testFilter == null) { "列出任务时不能指定任务或测试类" }
        } else {
            require(tasks.size in 1..8 && tasks.all(taskName::matches)) { "Gradle 任务名称无效" }
            require(testFilter == null || (testTasks.size == 1 && testFilter.length <= 255 && filterName.matches(testFilter))) { "测试过滤器无效" }
        }
    }

    fun arguments(): List<String> {
        if (listTasks) return listOf("tasks", "--all")
        return buildList {
            for (task in tasks) {
                add(task)
                if (testFilter != null && task == testTasks.single()) addAll(listOf("--tests", testFilter))
            }
        }
    }

    private companion object {
        val taskName = Regex("(?::[A-Za-z][A-Za-z0-9_-]{0,63}){1,6}")
        val filterName = Regex("[\\p{L}\\p{Nl}\\p{Mn}\\p{Mc}\\p{Nd}_.*$]+")
    }
}
