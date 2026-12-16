package com.anilili.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class FloatingNavWidthsTest {
    @Test fun separateMenuLeavesEveryNavigationTouchTargetAtLeast48Dp() {
        for (screen in listOf(280, 320, 360, 411, 600)) {
            // 24dp outer bar margins,12dp inside padding,52dp menu and8dp separation.
            val inner = (screen - 96).dp
            val sizes = floatingNavWidths(inner, 4)
            assertEquals(48.dp, sizes.idle)
            assertTrue(sizes.selected >= sizes.idle)
            if (!sizes.scroll) assertTrue(sizes.selected + sizes.idle * 3 <= inner)
            else assertTrue(sizes.idle * 4 > inner)
            assertTrue(sizes.selected - 28.dp > 0.dp)
        }
        assertFalse(floatingNavWidths(224.dp, 4).scroll)
        assertTrue(floatingNavWidths(184.dp, 4).scroll)
    }

    @Test fun emptyAndSingleNavigationRemainValidWithoutNegativeLabelConstraints() {
        assertEquals(48.dp, floatingNavWidths(0.dp, 0).selected)
        assertEquals(200.dp, floatingNavWidths(200.dp, 1).selected)
        assertEquals(48.dp, floatingNavWidths(10.dp, 4).selected)
    }
}
