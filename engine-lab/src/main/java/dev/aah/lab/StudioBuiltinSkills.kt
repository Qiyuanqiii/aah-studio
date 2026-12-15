package dev.aah.lab

/** The colon is outside the project skill name grammar. Only this fixed, packaged index supplies paths. */
internal object StudioBuiltinSkills {
    private const val PREFIX = "builtin:"
    private val slugs = listOf(
        "android-build", "compose-ui", "git-review", "junit-regression", "offline-svg", "project-edits", "ui-check",
    )
    val names = slugs.joinToString { PREFIX + it }

    private data class Guide(val skill: StudioSkill, val content: String)

    // Load once, on the first skill request. No skill text is injected into the model's tool specs.
    private val guides by lazy {
        slugs.associate { slug ->
            val name = PREFIX + slug
            val path = "skills/$slug/SKILL.md"
            val content = checkNotNull(javaClass.getResourceAsStream("/dev/aah/lab/$path")) {
                "缺少内置技能 $name"
            }.bufferedReader().use { it.readText() }
            val description = checkNotNull(studioSkillDescription(content, slug)) { "内置技能格式无效：$name" }
            name to Guide(StudioSkill(name, "builtin://$path", description), content)
        }
    }

    fun owns(name: String) = name.startsWith(PREFIX)
    fun list() = guides.values.map { it.skill }

    fun read(name: String, first: ProjectTextPosition): Pair<String, ProjectTextPage> {
        val guide = guides[name] ?: throw StudioExtensionToolException("找不到该内置技能，请用 list_skills 查看名称")
        val page = ProjectTextReader(guide.content.byteInputStream()).use { it.readPage(first, 6_000, 200) }
        return guide.skill.path to page
    }
}
