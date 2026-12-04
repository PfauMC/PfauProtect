package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.UNKNOWN_PLACE
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.Steps
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import org.bukkit.command.CommandSender
import java.util.Locale
import java.util.UUID

// How many index entries one /pp xray steps over, rock and ore together: a busy server digs a few hundred thousand
// blocks of rock a week. A read that runs out says so, and a shorter time: reaches the end.
private const val XRAY_STEPS = 5_000_000

private val TIME_KEYS = Param.TIME.keys.toSet()

// A rate is of veins per this many blocks of rock.
private const val PER_ROCK = 1000

// The 26 positions around one, its own left out as it is never asked about twice.
private val AROUND = (-1..1).flatMap { dx -> (-1..1).flatMap { dy -> (-1..1).map { dz -> Triple(dx, dy, dz) } } }

/** The blocks of one ore a player broke in a window: positions told apart, and how many veins they lay in. */
internal data class Ore(val blocks: Int, val veins: Int)

/** What one player dug in a window: rock broken, and each ore group of `xray.ores` they found. */
internal data class Miner(val player: UUID, val rock: Int, val ores: Map<String, Ore>) {
    fun veins(group: String): Int = ores[group]?.veins ?: 0

    // Veins per 1000 blocks of rock: a miner who sees through stone digs little of it between veins.
    fun rate(group: String): Double = veins(group) * PER_ROCK.toDouble() / maxOf(rock, 1)
}

/**
 * Who broke the ores of [ores] and the [rock] in a window, read from `by_broken` alone, no row decoded. A position
 * broken twice (an ore put back and mined again) counts once. Only [players]' when any are named. The second value
 * says whether every entry was read.
 */
internal fun digging(
    log: BlockLog,
    ores: Map<String, List<String>>,
    rock: List<String>,
    window: LongRange,
    players: Set<UUID>,
): Pair<List<Miner>, Boolean> {
    // A block may stand in more than one group, and counts in each.
    val groupsOf = HashMap<Int, MutableList<String>>()
    for ((group, names) in ores) log.broken.statesOf(names.map(::normalizeItem)).forEach { groupsOf.getOrPut(it, ::ArrayList) += group }
    val rockStates = log.broken.statesOf(rock.map(::normalizeItem)).toSet() - groupsOf.keys
    val rocks = HashMap<UUID, Int>()
    val found = HashMap<UUID, HashMap<String, HashSet<Triple<Int, Int, Int>>>>()
    // Where each player last broke rock: a stone generator mined in one spot over and over is one block of rock, or
    // its thousands would dilute the rate. ponytail: only runs in one spot are told apart; a set of every position
    // each player dug would hold millions of them.
    val lastRock = HashMap<UUID, Triple<Int, Int, Int>>()
    val whole = log.broken.each(groupsOf.keys + rockStates, window, Steps(XRAY_STEPS)) { state, player, x, y, z ->
        if (player == null || players.isNotEmpty() && player !in players) return@each
        if (state in rockStates && lastRock.put(player, Triple(x, y, z)) != Triple(x, y, z)) rocks.merge(player, 1, Int::plus)
        groupsOf[state]?.forEach { group -> found.getOrPut(player, ::HashMap).getOrPut(group, ::HashSet) += Triple(x, y, z) }
    }
    val miners = (rocks.keys + found.keys).map { player ->
        Miner(player, rocks[player] ?: 0, found[player].orEmpty().mapValues { (_, at) -> Ore(at.size, veins(at)) })
    }
    return miners to whole
}

/** How many groups [at] falls into where positions touching, by a face, an edge or a corner, are one. */
internal fun veins(at: Set<Triple<Int, Int, Int>>): Int {
    val left = HashSet(at)
    var count = 0
    while (left.isNotEmpty()) {
        count++
        takeVein(left.first(), left)
    }
    return count
}

// Takes out of [left] the vein [start] lies in.
private fun takeVein(start: Triple<Int, Int, Int>, left: MutableSet<Triple<Int, Int, Int>>) {
    left.remove(start)
    val queue = ArrayDeque(listOf(start))
    while (queue.isNotEmpty()) {
        val (x, y, z) = queue.removeFirst()
        for ((dx, dy, dz) in AROUND) {
            val next = Triple(x + dx, y + dy, z + dz)
            if (left.remove(next)) queue += next
        }
    }
}

/**
 * The players who found a vein of [group], the likeliest to see through stone first: by veins per rock, and those
 * who dug less than [minRock] after everyone else, as a vein or two in little rock is a rate that says nothing yet.
 */
internal fun ranked(miners: List<Miner>, group: String, minRock: Int): List<Miner> = miners.filter { it.veins(group) > 0 }
    .sortedWith(compareBy<Miner> { it.rock < minRock }.thenByDescending { it.rate(group) }.thenByDescending { it.veins(group) })

/** The group of `xray.ores` [query] asks to rank by: named by its own name or one of its blocks, else the first. */
internal fun groupAsked(query: LookupQuery, ores: Map<String, List<String>>): Result<String> {
    val word = query.included.flatMap(::allOf).firstOrNull() ?: return ores.keys.firstOrNull()?.let { Result.success(it) }
        ?: Result.failure(NoSuchElementException("nothing"))
    val name = normalizeItem(word)
    val group = ores.entries.firstOrNull { (group, blocks) -> normalizeItem(group) == name || blocks.any { normalizeItem(it) == name } }
    return group?.let { Result.success(it.key) } ?: Result.failure(NoSuchElementException(word))
}

/**
 * `/pp xray`: the players of the [target]'s world who found an ore in the window, ranked by veins per 1000 blocks of
 * rock. A name runs the lookup of what they mined of it, which is where a suspicion is checked.
 */
internal fun showXray(sender: CommandSender, log: BlockLog, target: LookupTarget, query: LookupQuery, users: Set<UUID>) {
    val ores = Settings.xrayOres
    val group = groupAsked(query, ores).getOrElse { return sender.say("No ore group of xray.ores holds ${it.message}.") }
    val (miners, whole) = digging(log, ores, Settings.xrayRock, query.fromTs()..query.toTs(), users)
    val ranks = ranked(miners, group, Settings.xrayMinRock)
    val refused = when {
        // Cut short, it read some states and not others: rock left unread makes the rates of whoever dug it look suspect.
        !whole -> "The read stopped before the end of the window; a shorter time: reads all of it."
        ranks.isEmpty() -> "Nobody mined $group here in that time."
        else -> null
    }
    if (refused != null) return sender.say(refused)
    val world = target.world
    // The world, by a token of where it was asked: a page or a name clicked after the reader changed worlds reads this one.
    // Without one, nothing to click: the command would read whatever world the reader stands in by then.
    val pin = Places.forCommand(world, target.x, target.y, target.z, pin = true)?.takeIf { it != UNKNOWN_PLACE }?.let { "at:$it" }
    val time = query.words.split(' ').filter { it.substringBefore(':', "").lowercase() in TIME_KEYS }
    val blocks = ores.getValue(group).joinToString(",")
    val lines = ranks.drop(query.limit * (query.page - 1)).take(query.limit).map { miner ->
        val known = nameOrNull(miner.player)
        val name = known ?: miner.player.toString()
        val ore = miner.ores.getValue(group)
        val thin = miner.rock < Settings.xrayMinRock
        val rate = String.format(Locale.ROOT, "%.2f", miner.rate(group))
        val hover = ores.keys.mapNotNull { other ->
            miner.ores[other]?.let { tr("$other: ${it.veins} veins, ${it.blocks} blocks", "$other: жил ${it.veins}, блоков ${it.blocks}") }
        } + tr("rock: ${miner.rock}", "порода: ${miner.rock}") + tr("click: what they mined of it", "клик: что из этого добыл")
        val asked = listOf("/pp l r:global u:$name a:-block i:$blocks", pin) + time + listOfNotNull(query.asOf?.let { "asof:$it" })
        val line = Component.text()
            .append(Ui.text(" $name", Ui.WHO))
            .append(Ui.text(tr("  ${ore.veins} veins (${ore.blocks})", "  жил ${ore.veins} (${ore.blocks})")))
            .append(Ui.text(tr(" · rock ${miner.rock} · $rate‰", " · порода ${miner.rock} · $rate‰"), Ui.MUTED))
        if (thin) line.append(Ui.text(tr(" · little rock", " · мало породы"), Ui.FAINT))
        // A player the server has no name for cannot be named in user:, so their line has nothing to click.
        val drawn = Ui.hover(line.build(), hover.joinToString("\n"))
        if (known == null || pin == null) drawn else drawn.clickEvent(ClickEvent.runCommand(asked.joinToString(" ")))
    }
    val title = Ui.text(tr("veins of $group per 1000 rock · ${Ui.worldName(world)}", "жилы $group на 1000 породы · ${Ui.worldName(world)}"))
    showPage(
        sender,
        query,
        title,
        lines,
        emptyList(),
        back = pin?.let { pageOf(query, query.page - 1, it) }.takeIf { query.page > 1 },
        forward = pin?.let { pageOf(query, query.page + 1, it) }.takeIf { ranks.size > query.limit * query.page },
    )
}

private fun pageOf(query: LookupQuery, page: Int, pin: String) = query.pageCommand("xray", page, pin)

private fun nameOrNull(player: UUID): String? = runCatching { offlineName(player) }.getOrNull()
