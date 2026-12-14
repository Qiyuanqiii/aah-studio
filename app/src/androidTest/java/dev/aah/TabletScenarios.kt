package dev.aah

import android.util.Base64
import org.json.JSONArray
import java.security.MessageDigest

/** Immutable, human-written acceptance tests are outside the model's editable file set. */
internal data class TabletScenario(
    val id: String,
    val title: String,
    val prompt: String,
    val extraSources: Set<String>,
    val expectedTests: Int,
    val initial: Map<String, String>,
) {
    val packageName = "dev.aah.trial.$id"
    val main = "app/src/main/kotlin/dev/aah/trial/$id/"
    val allowed = (extraSources + "MainActivity.kt").map { main + it }.toSet()
}

internal fun hashText(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun initialHash(prompt: String, sources: Map<String, String>) = hashText(
    JSONArray().put(prompt).apply {
        sources.toSortedMap().forEach { (path, source) -> put(path).put(source) }
    }.toString(),
)

internal fun ledgerScenario() = TabletScenario(
    "ledger", "随手账",
    """
    从现有的空白 Compose 工程开发离线中文记账应用。请检查工程和既有 JUnit 测试，用真实数据实现，不得改测试、构建文件或权限。
    输入金额（元，最多两位小数）、分类和备注，能添加收入和支出，分类可自定义及复用。逐笔展示并按月汇总余额，
    支持搜索分类或备注、切换深色模式、导出真实的 UTF-8 CSV 文件，使用应用私有文件或系统文件选择器。
    数据在应用重启后保留。不允许申请权限或联网。不需要网络库。金额用 Long 分存储，收入为正，支出为负。
    标题用随手账。主要按钮的文字用“收入”“支出”“导出 CSV”，三个输入框依次为金额、分类、备注，并有可见标签。
    在与 MainActivity 相同的目录实现 Ledger.kt，包含测试需要的 Entry(month: String, category: String, note: String, cents: Long)
    和顶层函数。匹配月份的 monthBalance 返回净额，search 对分类和备注做忽略大小写的包含匹配。csvText 要处理英文逗号和双引号。
    可写 MainActivity.kt、Ledger.kt、Storage.kt。只用已有的 Compose Foundation 和 Android API。不要依赖 Material 或图标库。
    运行 build_apk，遇到失败要按真实诊断修复和重新构建，最后报告实际通过的测试，安装由测试员负责。
    """.trimIndent(),
    setOf("Ledger.kt", "Storage.kt"), 5,
    mapOf("app/src/test/kotlin/dev/aah/trial/ledger/LedgerAcceptanceTest.kt" to """
        package dev.aah.trial.ledger
        import org.junit.Assert.*
        import org.junit.Test
        class LedgerAcceptanceTest {
            private val a = Entry("2026-12", "Food", "North, Market", -397L)
            private val b = Entry("2026-12", "Salary", "Main", 9021L)
            private val c = Entry("2027-01", "Taxi", "Airport", -1350L)
            private val all = listOf(a, b, c)
            @Test fun month() = assertEquals(8624L, monthBalance(all, "2026-12"))
            @Test fun emptyMonth() = assertEquals(0L, monthBalance(all, "2026-11"))
            @Test fun large() = assertEquals(5999999603L, monthBalance(listOf(a, Entry("2026-12","x","",6000000000L)), "2026-12"))
            @Test fun filtered() {
                assertEquals(listOf(c), search(all, "airPort"))
                assertEquals(listOf(a), search(all, "foo"))
                assertEquals(all, search(all, ""))
            }
            @Test fun escaped() {
                val csv = csvText(all + Entry("2026-12", "Misc", "Two \"pens\"", -100L))
                assertTrue(csv.contains("\"North, Market\""))
                assertTrue(csv.contains("\"Two \"\"pens\"\"\""))
                assertTrue(csv.contains("Salary") && csv.contains("Taxi"))
            }
        }
    """.trimIndent() + "\n"),
)

internal fun budgetScenario(): TabletScenario {
    val first = ledgerScenario()
    return first.copy(
        prompt = """
        继续开发原来的随手账，先检查现有代码，保留原有功能、已保存的全部记录及其存储格式。
        新增每月支出预算和超支提示。在界面提供金额输入和“保存预算”按钮，能看到剩余预算，
        超出时显示“已超支”。预算按月份独立持久化。收入不抵扣已花支出。不设置时不要误报。
        在 Ledger.kt 增加顶层函数 remaining(entries: List<Entry>, month: String, budgetCents: Long): Long，
        返回预算减去该月所有支出的绝对值之和，允许为负数。可编辑 MainActivity.kt、Ledger.kt、Storage.kt。
        只用已有依赖，不改测试或构建文件。运行 build_apk，按诊断修复，报告实际结果，不要安装。
        """.trimIndent(),
        expectedTests = 7,
        initial = first.initial + ("app/src/test/kotlin/dev/aah/trial/ledger/BudgetAcceptanceTest.kt" to """
            package dev.aah.trial.ledger
            import org.junit.Assert.*
            import org.junit.Test
            class BudgetAcceptanceTest {
                private val items = listOf(Entry("2026-12","a","",-355L),Entry("2026-12","b","",900L),
                    Entry("2026-12","c","",-245L),Entry("2027-01","d","",-700L))
                @Test fun spendingOnly() = assertEquals(-100L, remaining(items, "2026-12", 500L))
                @Test fun independent() = assertEquals(2300L, remaining(items, "2027-01", 3000L))
            }
        """.trimIndent() + "\n"),
    )
}

internal fun historyScenario(seed: String): TabletScenario {
    val parts = JSONArray(String(Base64.decode(seed, Base64.NO_WRAP), Charsets.UTF_8))
    val files = (0 until parts.length()).map { parts.getString(it) }
    check(files.size == 4 && hashText(files.joinToString("\u0000")) ==
        "ba8e044f5306704891ef877f1303909d9cd33fed8dbb53e1a04f770bb8c4d5e4") { "Unexpected sample revision" }
    val prefix = "dev/aah/trial/history/"
    fun content(i: Int) = files[i].replace("dev.aah.sample.counter", "dev.aah.trial.history")
    return TabletScenario("history", "AAH Counter",
        """
        接手已有计数应用。阅读源码和测试，再新增历史、收藏和搜索。保留初始值 0、点击原 Count 标签加一和原有字符串资源。
        每次点击产生一条计数历史，可分别收藏或取消收藏。可以按数字字符串搜索，打开“仅看收藏”后与当前搜索同时生效。
        重新打开后保留总数、历史与收藏。保留原有简洁的 Compose 界面，每个控件使用独立明确的可访问名称。
        实现顶层函数 selectHistory(values: List<Int>, favorites: Set<Int>, query: String, onlyFavorites: Boolean): List<Int>，
        结果保留原有顺序，搜索按数字字符串包含关系筛选。可写原目录 MainActivity.kt、Counter.kt、History.kt。
        只使用现有依赖，不添加权限、不改测试。运行 build_apk 并按实际诊断自主修复，报告结果，不安装。
        """.trimIndent(), setOf("Counter.kt", "History.kt"), 4,
        mapOf(
            "app/src/main/kotlin/${prefix}MainActivity.kt" to content(0),
            "app/src/main/kotlin/${prefix}Counter.kt" to content(1),
            "app/src/test/kotlin/${prefix}CounterTest.kt" to content(2),
            "app/src/main/res/values/strings.xml" to content(3),
            "app/src/test/kotlin/${prefix}HistoryAcceptanceTest.kt" to """
                package dev.aah.trial.history
                import org.junit.Assert.*
                import org.junit.Test
                class HistoryAcceptanceTest {
                    private val data = listOf(11, 2, 20, 12, 80)
                    private val favorites = setOf(80, 2, 12)
                    @Test fun original() = assertEquals(42, nextCount(41))
                    @Test fun search() = assertEquals(listOf(2,20,12), selectHistory(data, favorites, "2", false))
                    @Test fun both() {
                        assertEquals(listOf(2,12), selectHistory(data, favorites, "2", true))
                        assertEquals(listOf(2,12,80), selectHistory(data, favorites, "", true))
                    }
                }
            """.trimIndent() + "\n",
        ),
    )
}

internal fun repairScenario(): TabletScenario {
    val prefix = "dev/aah/trial/receipt/"
    return TabletScenario(
        "receipt", "小票核算",
        """
        接手这个构建失败的中文小票应用。请先实际执行 build_apk 获取诊断，查出所有问题并修复。
        它应该能在无历史记录时打开，显示“小票核算”和“0”，点击“新增”每次增加一份单价 375 分、优惠 100 分的商品。
        总价按每份优惠后累加，优惠不能让单价为负，所有计算使用 Long。阅读项目里的测试，不改测试、权限和依赖。
        只可修改 MainActivity.kt、Receipt.kt 和 Pricing.kt。沿用已有的 app_name 资源。不断按实际诊断修复，
        重新执行 build_apk，报告真实结果，不自行安装。
        """.trimIndent(),
        setOf("Receipt.kt", "Pricing.kt"), 4,
        mapOf(
            "app/src/main/kotlin/${prefix}Receipt.kt" to """
                package dev.aah.trial.receipt
                data class Line(val cents: Long, val discount: Long)
                fun total(lines: List<Line>): Long = lines.map { price(it) }.reduce { a, b -> a + b }
            """.trimIndent() + "\n",
            "app/src/main/kotlin/${prefix}Pricing.kt" to """
                package dev.aah.trial.receipt
                fun price(item: Line): Long {
                    val difference: Int = item.cents + item.discount
                    return difference
                }
            """.trimIndent() + "\n",
            "app/src/main/kotlin/${prefix}MainActivity.kt" to """
                package dev.aah.trial.receipt
                import android.os.Bundle
                import androidx.activity.ComponentActivity
                import androidx.activity.compose.setContent
                import androidx.compose.runtime.*
                import androidx.compose.foundation.clickable
                import androidx.compose.foundation.layout.*
                import androidx.compose.foundation.text.BasicText
                import androidx.compose.ui.Modifier
                import androidx.compose.ui.res.stringResource
                import androidx.compose.ui.unit.dp
                class MainActivity : ComponentActivity() {
                    override fun onCreate(state: Bundle?) {
                        super.onCreate(state)
                        setContent {
                            val items = remember { mutableStateListOf<Line>() }
                            Column(Modifier.padding(64.dp)) {
                                BasicText(stringResource(R.string.receipt_title))
                                BasicText(total(items).toString())
                                BasicText("新增", Modifier.clickable { items.add(Line(375,100)) }.padding(24.dp))
                            }
                        }
                    }
                }
            """.trimIndent() + "\n",
            "app/src/test/kotlin/${prefix}ReceiptTest.kt" to """
                package dev.aah.trial.receipt
                import org.junit.Assert.*
                import org.junit.Test
                class ReceiptTest {
                    @Test fun empty() = assertEquals(0L, total(emptyList()))
                    @Test fun perItem() = assertEquals(557L, total(listOf(Line(375,100),Line(400,118))))
                    @Test fun floor() = assertEquals(10L, total(listOf(Line(20,70),Line(30,20))))
                    @Test fun large() = assertEquals(4999999999L, total(listOf(Line(5000000000L,1))))
                }
            """.trimIndent() + "\n",
        ),
    )
}
