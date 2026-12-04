package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.storage.Box
import io.pfaumc.pfauprotect.storage.Registries
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.brokenOnly
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.text.Component

// How deep the pages of a read of breaks by `by_broken` go, where every entry is of a block asked for. Each row read
// also reads the later rows of its place, for a rollback that gave it back.
private const val BROKEN_DEPTH = 16_384

// What a break leaves standing: a word for one of these is about every break there is, which `by_broken` does not file.
private val LEFT_BY_BREAK = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:water")

internal const val WORLD_WIDE = "A world-wide lookup needs user:<name>, or action:-block with include:<blocks>."

/**
 * Where a world-wide read goes: inside [box] only, or through the breaks of the [broken] states by `by_broken`, which
 * needs no player; never both.
 */
internal class Reach(val box: Box? = null, val broken: List<Int>? = null) {
    val cap: Int get() = if (broken != null) BROKEN_DEPTH else GLOBAL_WALK

    // One row past the page, which is how the answer knows there is a next one. A count in a box counts as far as the
    // box walk it stands in for did; a count of breaks, as deep as their pages go.
    fun firstDepth(query: LookupQuery): Int = when {
        query.count && broken != null -> cap
        query.count && box != null -> query.fetch
        else -> query.wanted + 1
    }.coerceAtMost(cap)
}

/**
 * The states a world-wide read of breaks goes by (`by_broken`): only breaks asked for, of blocks named one by one.
 * Null where that index would leave out a row the filter keeps: another cause, `&` between blocks, or a block a
 * break leaves behind. A block nobody broke has no states yet, and its answer is nothing.
 */
internal fun brokenStates(registries: Registries, query: LookupQuery): List<Int>? {
    if (query.causes?.let(::brokenOnly) != true || query.kinds.isNotEmpty() || query.included.isEmpty()) return null
    val names = query.included.map { group -> allOf(group).singleOrNull()?.let(::normalizeItem) ?: return null }.toSet()
    if (names.any { it in LEFT_BY_BREAK }) return null
    return registries.idsWhere(RegistryNamespace.BLOCK_STATE) { it.substringBefore('[') in names }
}

// "everything by Alice", or with nobody named, the blocks whose breaks are read.
internal fun headingOf(query: LookupQuery): Component {
    val users = query.users.joinToString(", ")
    if (users.isNotEmpty()) return Ui.text(tr("everything by $users", "всё от $users"))
    val blocks = query.included.joinToString(", ")
    return Ui.text(tr("broken: $blocks", "сломано: $blocks"))
}
