package dev.nanochat.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class CompactNanoWidgetTest {
    @Test fun singleButtonForOneByOneWidths() {
        for (width in listOf(40f, 57f, 67f, 88f, 109.9f)) {
            assertEquals("width=$width", CompactWidgetLayout.SINGLE, compactWidgetLayoutForWidth(width))
        }
        assertEquals(CompactWidgetLayout.SINGLE, compactWidgetLayoutForWidth(CompactNanoWidget.SIZE_1X1.width.value))
    }

    @Test fun twoButtonsForOneByTwoWidths() {
        for (width in listOf(110f, 124f, 148f, 186f, 189.9f)) {
            assertEquals("width=$width", CompactWidgetLayout.PAIR, compactWidgetLayoutForWidth(width))
        }
        assertEquals(CompactWidgetLayout.PAIR, compactWidgetLayoutForWidth(CompactNanoWidget.SIZE_2X1.width.value))
    }

    @Test fun searchBarForOneByThreeAndWider() {
        for (width in listOf(190f, 203f, 225f, 276f, 349f, 400f)) {
            assertEquals("width=$width", CompactWidgetLayout.BAR, compactWidgetLayoutForWidth(width))
        }
        assertEquals(CompactWidgetLayout.BAR, compactWidgetLayoutForWidth(CompactNanoWidget.SIZE_3X1.width.value))
    }
}
