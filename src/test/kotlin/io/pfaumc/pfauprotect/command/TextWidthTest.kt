package io.pfaumc.pfauprotect.command

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class TextWidthTest {
    private val en = checkNotNull(TextWidth.language(Locale.of("en", "US")))
    private val ru = checkNotNull(TextWidth.language(Locale.of("ru", "RU")))

    @Test
    fun `a line is measured with the reader's name for a block`() {
        // "Test1 broke " is 6+6+6+4+6, a space of 4, then 6+6+6+5+6 and another space: 65 pixels.
        val line = Component.text("Test1 broke ").append(Component.translatable("block.minecraft.stone"))
        assertEquals(65 + 28, TextWidth.of(line, en)) // Stone
        assertEquals(65 + 36, TextWidth.of(line, ru)) // Камень
        assertNull(TextWidth.of(Component.text("x").decorate(TextDecoration.BOLD), en))
        assertNull(TextWidth.language(Locale.of("de", "DE")))
        assertNull(TextWidth.language(Locale.of("en", "PT")))
    }

    @Test
    fun `padded lines come out equally wide within the room, a line too wide is left alone`() {
        val widths = listOf(93, 101, 40, 7, 500, null)
        val pads = TextWidth.padding(widths, 452)
        val padded = widths.zip(pads).mapNotNull { (width, pad) -> pad?.let { checkNotNull(width) + 4 * it.first + 5 * it.second } }
        assertEquals(4, padded.size)
        assertTrue(padded.all { it == padded[0] && it <= 452 }, "$padded")
        assertNull(pads[4])
        assertNull(pads[5])
    }
}
