package dev.aah.lab

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioDeskLayoutTest {
    @Test fun controlsCollapseBeforeTheWorkspaceBecomesTooNarrow() {
        assertFalse(StudioDeskLayout(699.dp, 800.dp).dock)
        assertTrue(StudioDeskLayout(700.dp, 800.dp).dock)
        assertEquals(0.dp, StudioDeskLayout(840.dp, 480.dp).sidebarWidth)
        assertTrue(StudioDeskLayout(940.dp, 480.dp).sidebarWidth > 0.dp)
        for (width in 600..1600) {
            val frame = StudioDeskLayout(width.dp, 600.dp)
            val window = frame.width - frame.horizontalMargin * 2 - frame.reservedWidth(expanded = true)
            val content = window - frame.inset * 2
            assertTrue("Narrow desk at ${width}dp", content >= 560.dp)
            if (width >= 1080) {
                assertTrue("Tablet task details at ${width}dp", window >= 744.dp)
                assertTrue("Split preview at ${width}dp", content >= 750.dp)
            }
            assertTrue(frame.reservedWidth(false) <= frame.reservedWidth(true))
        }
    }

    @Test fun aShortWindowUsesTheDrawerAndFractionalDensitiesKeepTheDockOnScreen() {
        val short = StudioDeskLayout(1280.dp, 327.dp)
        assertFalse(short.dock)
        assertEquals(0.dp, short.reservedWidth(true))
        for (scale in listOf(1f, 1.5f, 2.625f, 2.75f, 3.125f)) {
            val density = Density(scale)
            with(density) {
                val frame = StudioDeskLayout(1080.dp, 328.dp)
                assertTrue(frame.dock)
                val viewport = Constraints.fixed(frame.width.roundToPx(), frame.height.roundToPx())
                val travel = frame.travel(viewport, density)
                assertEquals(0, travel.height)
                assertEquals(viewport.maxWidth, frame.horizontalMargin.roundToPx() * 2 +
                    60.dp.roundToPx() + travel.width)
            }
        }
    }

    @Test fun dragMirrorsHorizontallyClampsAtBothEdgesAndSnapsToTheNearestSide() {
        val bounds = IntSize(800, 400)
        val anchor = StudioDockAnchor()
        val home = anchor.offset(bounds)
        assertEquals(Offset(0f, 200f), home)
        val delta = Offset(460f, 100f)
        val left = studioDockDrag(home, delta, bounds, rtl = false)
        val right = studioDockDrag(home, delta.copy(x = -delta.x), bounds, rtl = true)
        assertEquals(left, right)
        assertEquals(StudioDockAnchor(true, .75f), anchor.settle(left, bounds))
        val clamped = studioDockDrag(left, Offset(1000f, -500f), bounds, rtl = false)
        assertEquals(Offset(800f, 0f), clamped)
        assertEquals(Offset(0f, 400f), studioDockDrag(clamped, Offset(-900f, 800f), bounds, false))
        assertFalse(anchor.settle(Offset(399f, 200f), bounds).atEnd)
    }

    @Test fun redockingWithNoVerticalTravelRetainsTheHeightAcrossResizeAndRestore() {
        val anchor = StudioDockAnchor(true, .75f)
        val horizontal = anchor.settle(Offset(0f, 0f), IntSize(900, 0))
        assertEquals(StudioDockAnchor(false, .75f), horizontal)
        assertEquals(anchor, anchor.settle(Offset.Zero, IntSize.Zero))
        for (sidebar in listOf(null, false, true)) {
            val placement = StudioDeskPlacement(anchor)
            placement.dock = horizontal
            placement.expanded = sidebar
            val saved = with(StudioDeskPlacement.Saver) { SaverScope { true }.save(placement) }
            val restored = requireNotNull(StudioDeskPlacement.Saver.restore(requireNotNull(saved)))
            assertEquals(Offset(0f, 225f), restored.dock.offset(IntSize(1200, 300)))
            assertEquals(sidebar, restored.expanded)
        }
    }
}
