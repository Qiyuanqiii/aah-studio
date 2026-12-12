package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceBrowserToolsTest {
    @Test fun navigationAloneDoesNotVerifyResultsAndOnlyTheResultRegionIsReturned() {
        val header = listOf(
            node("0.1", "香港中环 午餐_百度搜索", type = "android.webkit.WebView"),
            node("0.1.0", "百度首页", clickable = true),
            node("0.1.1", "相关搜索", clickable = true),
            node("0.1.2", id = "content_left"),
            node("0.2", "Target text outside the web document", clickable = true),
        )
        assertTrue(visibleSearchResults(header, "香港中环 午餐", "baidu").isEmpty())
        val results = header + listOf(
            node("0.1.2.0", "中环午餐餐厅示例", clickable = true),
            node("0.1.2.0.0", "靠近中环站的午餐选择。"),
        )
        assertEquals(
            listOf("中环午餐餐厅示例", "靠近中环站的午餐选择。"),
            visibleSearchResults(results, "香港中环午餐", "baidu"),
        )
        assertTrue(visibleSearchResults(results, "其他查询", "baidu").isEmpty())
    }

    private fun node(path: String, text: String? = null, id: String? = null, clickable: Boolean = false, type: String? = null) =
        DeviceScreenNode(path, type, text, description = null, checked = null, viewId = id, clickable = clickable, bounds = "")
}
