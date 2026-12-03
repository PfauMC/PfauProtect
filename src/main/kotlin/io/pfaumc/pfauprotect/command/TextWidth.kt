package io.pfaumc.pfauprotect.command

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.TextDecoration
import java.util.Locale

/**
 * Widths in the vanilla default font, in pixels, from a table read off the client (`scripts/text-widths.py`).
 * A dialog centres every line of its text, so a page is lined up on the left by padding each line to one width
 * with spaces and bold spaces. A name the client translates is measured in the reader's language, English or
 * Russian; in any other a line is not measured and stays centred.
 * ponytail: a font changed by a resource pack or Force Unicode Font puts the padded lines a few pixels apart.
 */
internal object TextWidth {
    private const val SPACE = 4

    // Bold draws a bitmap glyph a pixel wider.
    private const val BOLD_SPACE = 5

    // What the client draws for a character no font has: a box five pixels wide and its pixel of advance.
    private const val MISSING_HALVES = 12

    private class Table(val glyphs: Map<Int, Int>, val names: Map<String, IntArray>)

    private val table: Table by lazy {
        val glyphs = HashMap<Int, Int>()
        val names = HashMap<String, IntArray>()
        val text = TextWidth::class.java.getResourceAsStream("/text-widths.txt")?.bufferedReader()?.use { it.readText() }.orEmpty()
        for (line in text.lineSequence()) {
            val parts = line.split(' ')
            when (parts[0]) {
                "c" -> {
                    val first = parts[1].toInt(16)
                    parts[2].forEachIndexed { i, width -> glyphs[first + i] = width - '0' }
                }
                "n" -> names[parts[1]] = intArrayOf(parts[2].toInt(), parts[3].toInt())
            }
        }
        Table(glyphs, names)
    }

    /**
     * [rows] padded to one width within [room] pixels for a reader in [locale], so that centred they start in one
     * column; as they are in a language the table has no names for.
     */
    fun aligned(rows: List<Component>, locale: Locale, room: Int): List<Component> {
        // No table in the jar: nothing to measure with, so the lines stay centred rather than padded wrong.
        if (table.glyphs.isEmpty()) return rows
        val language = language(locale) ?: return rows
        return rows.zip(padding(rows.map { of(it, language) }, room)) { row, pad -> pad?.let { padded(row, it) } ?: row }
    }

    /** Which column of the name widths [locale] reads, or null for a language the table has no names in. */
    // The exact language: another English (Pirate Speak, Upside Down, British) draws names of other widths.
    fun language(locale: Locale): Int? = when (locale.toString().lowercase()) {
        "en_us" -> 0
        "ru_ru" -> 1
        else -> null
    }

    /** [text] in half pixels: a glyph drawn from the unicode font can take half a pixel. */
    private fun halves(text: String): Int = text.codePoints().toArray().sumOf { table.glyphs[it] ?: MISSING_HALVES }

    /**
     * How many pixels wide [line] is drawn for a reader of [language], or null where it cannot be told: a bold or
     * custom font part, a line break, a kind of component other than text and names.
     */
    fun of(line: Component, language: Int): Int? = halvesOf(line, language)?.let { (it + 1) / 2 }

    private fun halvesOf(part: Component, language: Int): Int? {
        if (part.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE || part.font() != null) return null
        val own =
            when (part) {
                is TextComponent -> part.content().takeIf { '\n' !in it }?.let(::halves)
                // A name with arguments draws them into its text, which the table measured without them.
                is TranslatableComponent ->
                    part.takeIf { it.arguments().isEmpty() }?.let { table.names[it.key()]?.get(language) ?: it.fallback()?.let(::halves) }
                else -> null
            } ?: return null
        return own + part.children().sumOf { halvesOf(it, language) ?: return null }
    }

    /**
     * Spaces and bold spaces to put after lines [widths] wide so that all come out equally wide and no wider than
     * [room]; null for a line too wide to be padded within it, which then stays as it is. The widest line that fits
     * gets the least padding that lets every other one be made up of 4s and 5s.
     */
    fun padding(widths: List<Int?>, room: Int): List<Pair<Int, Int>?> {
        var limit = room
        while (true) {
            val fitting = widths.filterNotNull().filter { it <= limit }
            val widest = fitting.maxOrNull() ?: return widths.map { null }
            val target = generateSequence(widest) { it + 1 }.first { t -> fitting.all { split(t - it) != null } }
            if (target <= room) return widths.map { width -> width?.takeIf { it <= limit }?.let { split(target - it) } }
            limit = widest - 1
        }
    }

    /** [gap] as spaces and bold spaces, the fewest bold, or null when 4s and 5s cannot make it. */
    fun split(gap: Int): Pair<Int, Int>? = (0..gap / BOLD_SPACE).firstNotNullOfOrNull { bold ->
        (gap - bold * BOLD_SPACE).takeIf { it % SPACE == 0 }?.let { it / SPACE to bold }
    }

    /** [line] followed by [pad]: beside it, so the spaces take none of its style and none of its hover or click. */
    fun padded(line: Component, pad: Pair<Int, Int>): Component = Component
        .empty()
        .append(line)
        .append(Component.text(" ".repeat(pad.first)))
        .append(Component.text(" ".repeat(pad.second)).decorate(TextDecoration.BOLD))
}
