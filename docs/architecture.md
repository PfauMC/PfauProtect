# Architecture


Packages under `io.pfaumc.pfauprotect`; tests sit in the package of the code they test. `PfauProtectPlugin.onEnable`
(root package) wires everything into a `Running` object.

| Package | What |
| --- | --- |
| `model` | holders, transfers, `Cause`, `Kind`, `Confidence` |
| `storage` | both RocksDB stores, codecs, registries, item forms |
| `capture.item` | item movements: windows and the recompute pass, intents, entities, commands |
| `capture.block` | block changes, mechanisms, `TickCoalescer` |
| `capture.entity` | the entity plane's capture: entities removed (full NBT), created, changed, hurt (pets and named mobs), led away or untied from a fence by a player, players killed |
| `attribution` | the culprit ladder, entity origins, redstone energy (phase 5.7) |
| `check` | plane sync and reconciliation |
| `command` | `/pp lookup` and inspect |
| `rollback` | `/pp rollback`: the per-position rule, the reading of both planes, the per-chunk application |
| `api` | `PfauProtectApi` and its rows, `Api` (its calls), `Access` (whose permissions a call is checked against) |
| `mcp` | the MCP add-on: `McpServer` (HTTP, auth, audit log), `McpTools` (tools over `Api`), `Tokens` |

**Item plane (`Storage.kt`, `RocksItemLog`).** Single RocksDB at `ledger/`, with column families entries,
item_forms, registry, meta, nested_owners, tx, placed_forms, block_payloads, compensated (which postings a
rollback gave back), confiscations (what offline players owe a rollback), by_chunk and by_actor. Capture transactions are
serialized by one writer thread (`pfauprotect-ledger-writer`); `purgeBefore` and registry persistence write directly
(`db.write`, `writeSynced`) under the shared database lock. The ledger writer and every world's block writer
share `WriterProgress`: a batch the base refuses (a full disk) is kept and retried, from 1 s up to every 30 s,
with what it had minted forgotten so the retry writes it again. Meanwhile new work queues up to
`LEDGER_BACKLOG_LIMIT` transfers or `BLOCK_BACKLOG_LIMIT` changes; past that it is dropped and counted
(`pfauprotect_dropped`), except rollback rows and notes, which are always kept. The failure is logged as `writer cannot write` once and then every 5 minutes, which is
what the Grafana alert matches, and `pfauprotect_writer_failing` is 1 for the base. A full disk stops a base, and
RocksDB resumes it by itself within seconds of the disk having room. `drain` fails at once while a writer is failing,
so rollbacks refuse to run on a journal that is behind. Logically, every change is a `Transfer` of `qty > 0`
from one `Holder` to another (`Model.kt`); `entries` stores it as two `LedgerEntry` postings, a negative one on the
source and a positive one on the target, and skips holders that are not addressable. Holders are:
player inv/equip/cursor/ender, menu slot (not addressable), container, entity slot, item entity, nested
(shulker/bundle contents), `VOID`, world block. A row also carries a `Kind` (TRANSFER/MUTATE/CLONE) and a
`Confidence` (FACT/INFERRED/NEARBY: a player who was only near when a mechanism fired).

A player's drop, pickup or throw has no positional holder, so a `Transfer` may carry a `spot` (a `WorldBlock`).
Both postings store it in the entry value (record version 1: world number and `Zcode` position between the actor and
the damage; rows without a spot stay version 0). The player's own posting also gets a `by_chunk` entry of the usual
layout under `HolderType.SPOT_TAG` (0xF0), whose value is that posting's `entries` key, so `boxPage` finds it by radius;
the item entity's half is not indexed, which keeps one movement from showing twice. Schema 8; rows written before it
have no spot and stay unindexed.

`by_actor` (schema 9) leads from a player to rows that name them only as the actor, with none of their slots at either
end, which `u:` without a radius would otherwise never reach: today only `CONTAINER_THROW` (`ACTOR_INDEXED`). Key:
player number, time, the source posting's `entries` key; `actorPage` reads it newest first. Older rows have no such
cause, so a widened base needs no rebuild.

**Block plane (`BlockStore.kt`, `BlockLogs`).** One RocksDB per world (`blocks/<uuid>`), opened and closed on
world load and unload, with column families rows, meta, by_actor (every row that names an actor, keyed by the
actor), entities, by_chunk and by_broken (`BrokenBlocks.kt`: every block a player broke, keyed by the state it was,
the player's number as the value; schema 6, built from the rows on the first open of an older base). Block-state ids and block-entity payloads are interned in the shared ledger, and referenced
data is written first so a block row never points at nothing.

**Write path.**
- Block and entity capture (`BlockCaptureListener`, `EntityCapture`) write through `BlockLogs` directly. Mechanism
  and item listeners feed `TickCoalescer`, which merges changes within a tick, and `Uncovered`, which counts
  what could not be explained, by reason.
- Player slots are written only by the recompute pass. Events leave an `Intent` (`Intents.kt`), and the pass
  diffs the inventory and assigns causes.
- Listener registration order matters: `NestedCaptureListener` must be registered before `BlockMechanismListener`.

**Attribution (`Attribution.kt`, plus `SpawnOrigins`/`EntityOrigins`).** Attribution climbs a ladder: direct
source, then in-memory trackers, then the ledger. Anything that was not observed directly is `INFERRED`, except a
player who was only nearby, which is `NEARBY`. A tree that grew on its own is whoever planted the sapling or last fed it bone meal (tracker,
then one journal read per tree). Liquid running out of a waterlogged block is looked up by its liquid
(`liquidOf`): the bucket that filled it noted water there. Rows are
never rewritten after the fact.

**Self-checks, scheduled from `PfauProtectPlugin`.**
- Sweep: per-transaction invariant.
- `PlaneSync`: item plane vs block plane, settled after `SETTLE_MILLIS`.
- `Reconciliation`: live inventories vs ledger.

`/pp verify` and `/pp reconcile` run them on demand.

**Commands.** `/pfauprotect` (alias `/pp`) is registered through Brigadier (`LifecycleEvents.COMMANDS`), with
subcommands `lookup|l`, `near|n`, `xray`, `inspect|i`, `reconcile|r`, `verify|v [recent]`, `rollback|rb`, `apply`,
`cancel`, `chat`, `status`, `import` (console only, see below), `debug [on|off]` (`Debug.kt`: what the reads walked and kept, into the server log), `purge <age> [confirm]`, `tp <x y z> [world]` (what a line's ⌖ runs), `view
[chat|dialog]` and `help` (also the bare `/pp`). Permissions are declared in `build.gradle.kts` `bukkit {}`.
A page of `lookup`, `near` or `chat` goes through `showPage` (`Lookup.kt`): a Paper dialog with the arrows as
buttons for a player who reads in one (`lookup.dialog` in `config.yml`, overridden per player by `/pp view` and
kept in their PDC), chat lines otherwise. The client centres every line of a dialog's text, so `TextWidth` pads each
line with spaces and bold spaces to one width in pixels, names measured in the reader's language (English or Russian;
any other stays centred), from `text-widths.txt`, which `scripts/text-widths.py` reads off the client.
The console, the inspector and the short answers stay in chat. The
inspector keeps each player's last block click (`Inspector.shown`, with its `asOf`) and its page buttons run
`/pp i page N <click>` (`LookupQuery.click`, a number per click), which asks it again under `pfauprotect.inspect` alone: no place
in the command, so inspecting stays a question about a block the player clicked; an arrow of an older click is refused. A page's arrows go to every player,
whatever `/pp tp` allows them; only ⌖ follows `query.teleports`.
The inspector aims with its own ray (a spectator inside terrain starts it past that block) and asks `part:block` or `part:contents` of a container (`Part`, hidden like `asof:`; the page buttons keep it).
A hit while inspecting is a question about anything but a living mob or player (`spared`): frames, paintings,
cushions (`EntityBreakByEntityEvent`), stands, end crystals, minecarts and boats (`VehicleDamageEvent`).
A chat page has `[?]` in its heading, whose hover says how to read a line. A place code is copied on click; ⌖ beside
it teleports (`Ui.coordinates`, `Ui.place`).

**Place tokens.** With `hide-coordinates: true` in `config.yml`, a player without `pfauprotect.coordinates` never
sees x/y/z: lookup lines, hovers, rollback headings, confiscation and verify lines and the commands they carry say a
token like `K7QM-2XFA-9RT3-BW4P` instead (`Places.kt`; the console is never hidden). `LookupQuery.hide` is read once per
command with `Places.hidden(sender)`. The token is world, x, y, z run through a keyed permutation (8-round Feistel on
HMAC-SHA256, key in `plugins/PfauProtect/coord-key`, made on first start), not a hash: the server decodes it with
no index of positions (the block log has none), and nobody without the key can read a place off a token or make one up.
Deleting `coord-key` and restarting rotates the key and every token handed out stops decoding. Tokens are accepted by
`/pp tp <token>` (same spectator gate as `tp <x y z>`), `at:<token>` and `event:<id>@<token>@<time>`; the token's
world replaces the one the command runs in. Typed `x,y,z` keeps working for everyone. The setting masks only places the
plugin prints: coordinates players typed into chat or commands that `/pp chat` shows are not redacted (list such
commands, e.g. `tp`, in `chat.hidden-commands` if needed).

**Settings, texts, chat, API.** `Settings.kt` reads `config.yml` (language, disabled worlds and causes, limits,
the mob death thresholds). Messages are written in English and go out through `CommandSender.say()`
(`Texts.kt`), which translates whole lines by regex when the language is `ru`; a new message needs a line
there, and `TextsCoverageTest` fails until it has one. A line made of parts (a lookup row, a rollback's counts,
help, chat) is drawn as Adventure components through `Ui.kt` and put together in the language already with `tr(en,
ru)`; the game's own names go out as translatable components, in the client's language. `Verbs.kt` holds the
words of every `Cause`, and the cause's code waits on the hover. `PPT_LANG=ru scripts/test-server.sh start` starts the
test server in Russian for a live check. `ChatLog` is a base of its own (`chat/`): chat (global or local by `chat.global-prefix`, which a chat plugin takes off the message before anyone after it reads it, so `ChatCapture.onChatPrefix` notes it at LOWEST, the one capture handler not at MONITOR; `action:global`, `action:local`), commands, joins and quits, every hit of a player on another (`action:pvp` shows only those; no rollback reads them), and every edit and signing of a book (`action:book`: the pages that changed, as they were and became, under the book's mark `#xxxxxxxx`, which `ChatCapture` puts on the book at its first edit and `filter:` finds), no IP addresses.
`api/PfauProtectApi` is registered in the ServicesManager; `PfauProtectPreLogEvent` can veto a block-plane or
entity-plane row before it is written (item-plane transfers are not vetoed) and is raised only while someone listens.
The API reads what the commands read: `Lookups.find` returns a lookup's lines (`Found`) before `answer` draws them, and
`pageOf` folds and cuts them into the API's rows from each `Line.source`; `findAllWorlds` is `user: r:global` over
every open world; `readChat` is `/pp chat`'s read; `deaths` adds the players' deaths to it. A preview through the API
gets its counts or refusal from the callback `Rollbacks.preview` takes. A call made for a player checks their
permission through `Access`: Bukkit when they are online, else what a gateway vouched for, a registered
`PfauProtectPermissions`, LuckPerms; nobody to ask refuses as `offline`. The MCP add-on (`mcp.enabled`, off by
default) is the JDK's `HttpServer` with Gson, one JSON answer per POST and no sessions, its tools described in
`mcp-tools.json` and `mcp-howto.md`.

**Rollback (`rollback/`).** `/pp rollback` takes the lookup's words and previews; `/pp apply` reads everything
again and runs it, a chunk per region task, eight at a time; `/pp cancel` stops the chunks not begun yet.
The previewing player is shown the blocks as they would stand (client-side only, `Ghosts.kt`: the nearest first, sent again when the client gets their chunk or clicks one) until apply, cancel or expiry.
`event:<token>` from a lookup line rolls back that one event: it reads a window around the event (default radius 8
blocks, ±1 second) and keeps the event's own rows. It writes compensating rows (`Cause.ROLLBACK`) in both planes and never
edits old ones. Dynamite a blast or a fire took is not put back (`primed`, `Plan.kt`): it went off, and set again beside
what lit it, it would go off a second time; the crater around it is. A rollback's own rows are only rolled back when `action:rollback` names them, which is also how a
rollback is undone. What it put back is then taken back from whoever carried it off (`Confiscation.kt`): from an
online player through an `Intent`, from an offline one at their next join, from a pile still lying where it lies.
`radius:global` with `user:` finds a player's positions through `by_actor` and their own item rows. A lookup with
`user:` and a radius walks the box; when that walk runs out of steps (a busy base, a grief weeks old) before the page is
full, it reads the same as `radius:global`, cut to the box (an index entry outside it is skipped by its key). Entities go
back to what their oldest row in the window says they were (brought back from NBT with the same UUID, taken away,
changed back, returned to where they stood), and a player killed by the one rolled back gets back what fell out of
them. Every player death is an entity row; one with no player behind it (fall, lava, mob) has cause `player_died`
and no actor, and only `action:-inventory` gives its loss back. A death and a popped totem are also indexed in `by_actor` under the
victim, so `p:` finds them, while `u:` still names only what the victim did.

**CoreProtect import (`importer/`).** `/pp import coreprotect "<until>" copy|live <file>` (the console only;
`/pp import status`, `/pp import stop`) brings a CoreProtect SQLite database's history over on a thread of its own
(`pfauprotect-import`), everything older than `until`, which is where this journal begins, so no row is here twice.
`copy` opens a copy immutable; `live` opens the file a running CoreProtect writes, read-only in short statements
(CoreProtect's SQLite runs in WAL mode, so the reader never holds its writer up). What comes over, under causes of its
own: blocks a player placed or broke (`BLK_CP_PLACE`, `BLK_CP_BREAK`; a break and a place of one second and position,
CoreProtect's replace, are one row), what CoreProtect's `#` agents did, with no actor (`BLK_CP_EXPLOSION`,
`BLK_CP_FIRE`, `BLK_CP_PISTON`, `BLK_CP_OTHER`), a sign's text (`BLK_CP_SIGN`, the sign's NBT made from its lines; a
broken sign's row carries its last text), kills (`CP_ENTITY_KILLED`, no NBT, so a rollback walks past them), a
player's deposits and withdrawals (`CP_CONTAINER_ADD`, `CP_CONTAINER_REMOVE`: the container against `Void` with the
player as the actor, indexed in the ledger's `by_actor`, so no player's balance moves), and chat, commands, joins and
quits (`ChatKind.CP_*`). Left out: what the world does by itself (`#water`, `#lava`, `#vine`, `#decay` and the like),
clicks, ender chests, drops and pickups, entity containers, and what hoppers, droppers and dispensers moved.
`action:coreprotect` (`cp`) names every imported cause; `e:coreprotect` leaves them out. One user's rows of one second
in one world are one event. Event and transaction numbers are negative (`CoreProtectImport.idOf`: time, table, rowid),
below every number a writer hands out, so wherever a rollback or a confiscation orders rows by that number the imported
rows come first, as they are older; that is also why nothing after the start of this journal may be imported. They are
written straight into the bases (`BlockLog.importEvents`, `RocksItemLog.importTransfers`, `ChatLog.importLines`),
with no clamping, no watchers and no API veto. Numbered from the source, a run stopped and started again rewrites the
same keys with the same bytes; the last rowid of each table is kept in the ledger's meta (`import:coreprotect:<origin>:<table>`),
and a run goes on from there. `<origin>` is the source's stamp (its `co_version` second, which neither a backup nor `/co purge` changes),
also kept alone under `import:coreprotect`: a journal takes one source database and refuses another. A page SQLite cannot read is stepped over and counted (`<table> unreadable`), every row of it tried on its own;
when thousands of rows in a row fail and nothing further on reads (a copy's damaged end), the table stops there with
its mark unmoved, counted as `<table> stopped on damage` and logged, and the rest of the run goes on. The import
waits while the live writers hold a tenth of their backlog limit and stops below 20 GiB of free disk.

## `/pp lookup` and `/pp purge` semantics

- `/pp lookup` reads by position, or with `player:<name>` by a player's own holders (inventory, equipment,
  cursor, ender chest, crafting grid). `user:` is something else: a filter on the actor of positional rows;
  with `radius:global` it reads every position the player touched, through `by_actor`. `radius:global` with only
  breaks asked for (`action:-block`) and blocks named one by one in `include:` needs no `user:`: it reads `by_broken`
  by those blocks' states (`brokenStates`, `Reach`), `user:` then only narrowing it, and pages go as deep as
  `BROKEN_DEPTH` rather than `GLOBAL_WALK`. `/pp xray` (`Xray.kt`) reads the same index keys alone for the ore groups
  and rock of `xray` in `config.yml`, per player: rock broken, ore positions, and veins (positions touching by a face,
  edge or corner), ranked by veins per 1000 rock. `time:` takes a span
  (`2h-1h`) whose ends are durations or moments (`14:00`, `03.11`, `03.11_14:00`, in the system zone; a date
  alone is its whole day). Moments are kept as epoch millis (`fromMillis`/`untilMillis`) so the page buttons
  keep the same window while `asOf` moves. `page:` pages through the answer, `at:x,y,z` pins the place (the page buttons add it). Runs of
  the same thing within a minute fold into one `×N` line; `#all` shows each. `action:steal`, `amount:`,
  `rolledback:`, `#count`/`#sum` narrow it. Pages are cut by folded runs, so a page is only as good as the lines
  above it: `user: r:global` (`byUsers`) ends its lines at the newest row where one of its reads stopped and reads
  deeper until the page is full, and derives drops and rollback marks for every row it read, not the page's alone.
  A row is `rolled back` when a later rollback row at its place put back its state as a rollback puts it (`quiet`),
  also after the window's end when the window has one. The item rows of a change whose block row is on screen
  (the block's own item form written off or put in within `TWIN_MILLIS`, and what the same transaction dropped
  with no place of its own when it touched only that place) are no lines of their own: the block line's hover lists
  them (`withTwins`, `Line.twins`; a folded run adds up those of all its lines). `#count` and the API's rows still
  count them as rows of their own. A container's spilt contents stay lines.
- In the list parameters (`user:`, `player:`, `action:`, `include:`, `exclude:`) `,` is either and `&` is all of
  them in one row, binding tighter: `u:A&B,C`. `filter:` in `/pp chat` takes only `&`; a comma is text there. The groups stay strings in
  `LookupQuery` and `RowFilter` splits them (`allOf`). A block row names its two states and one actor; an entity
  row names its actor, and the entity itself only within a group that holds the actor (`u:A&B` is what A did to
  B, `u:B` alone stays what B did); a chat line names the speaker or both ends of a hit. `action:` groups are
  checked per row against each action's causes and kinds; `causes`/`kinds` stay the union for everything else.
  An `exclude:` word is a player if one goes by it, an item, block or entity either way, and an action only when
  it names none of those (`THING_NAMES`): `e:tnt` must not drop every explosion from a rollback, `e:explosion`
  does. `steal` is refused there, being worked out per withdrawal. In `/pp chat` it takes players and `pvp`.
- `inventory` and `item` (each with `+`/`-`) are crossing actions: a direction across a player's hands, decided per
  row from both ends (`crosses`, `Action.crossing`) rather than by cause, so they work in `p:`, `r:`, the inspector and `u:`
  (which also keeps a player's rows that left their own slots with no position: drops, pickups, eating). `item`
  leaves containers out. Block placement and purge openings are never crossings. A rollback takes them only alone,
  with `user:` and no radius but `global` (`refusalOf`), and reads those players' hands rather than a place
  (`handMoves`): what left them goes back to them, taken from wherever it is now (a pile followed as a death's is, a
  container it was put into or whoever took it out of there since, another player, an arrow followed out of its
  slot; a pile a hopper or a mob took is beyond reach), and what went into nothing (eaten,
  burnt, thrown, despawned) out of nothing, as CoreProtect gives it; what came in is taken away. Left alone: their
  own ender chest, the benches (the result is still in the hands), admin commands (`/clear`, `/give`), creative mode,
  a join's load, a rollback's own rows, what still sits in a block
  or an entity, whatever went out and came back from one place either way round, and their own pile picked up
  again. What one named player handed another goes back through the giver's half only. A pile's birth is the mark,
  so a death given back this way is not given back again by a rollback of the killer, nor the other way round; the
  chunks the piles fell in are held while they are taken. A death nobody stands behind comes back only this way.
- A withdrawal (`container`, `-container`, `steal`) is a `CONTAINER_REMOVE` or a `CONTAINER_THROW`: Q or Ctrl+Q over
  a slot of a block's or another entity's container throws straight out of it. The click pins that slot to the drop's
  intent (`droppingFrom`, cleared by the next pass), since an intent otherwise explains only the player's own slots.
  Their own ender chest and crafting grid stay `DROP_FROM_MENU`.
- A click filed as itself (`QUICK_MOVE`, `HOTBAR_SWAP`, `COLLECT_ALL` and the other `BOXED` causes) between a
  player's hands and a container is a deposit or a withdrawal by which end is the container (`boxedInto`), for the
  filters (`container`, `+container`, `-container`, `steal`) as for how its line is drawn: a shift-click into a chest is
  filed as `QUICK_MOVE`, a hotbar key over a chest's slot as `HOTBAR_SWAP`.
- A container's contents without a radius (the inspector, `part:contents`) are read from both halves of a double
  chest: each slot is filed under the half it belongs to. The other half (`LookupTarget.twin`) is what stands there
  when asked; the API asks the chest's region for any radius-less read but `part:block`, and a chunk not in memory
  is read one half alone.
- A holder read (`Storage.holderPage`) takes the lookup's `RowFilter` as it reads, as a radius does, so its count
  is of rows asked for: filtered afterwards, a busy player's newest rows used the read up and an older match behind
  them was answered as nothing. `HOLDER_STEPS` bounds the walk and a cut read says so.
- `/pp purge` works per plane: the item ledger (`Storage.purgeBefore`) deletes every posting older than the cutoff and, in the same write, records what each holder held then as `Cause.PURGE_OPENING` openings, so balances hold; the block log (`BlockStore.purgeBefore`) deletes old rows except the newest of each position no later row covers, their index entries, and entity rows older than the cutoff. The chat log (`ChatLog.purgeBefore`) deletes every line older than it; `chat.keep-days`
runs the same once a day.
