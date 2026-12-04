package io.pfaumc.pfauprotect

import org.bukkit.command.CommandSender

/** Says a line in the language config.yml names. */
fun CommandSender.say(text: String) = sendMessage(Texts.translate(text))

/** The same, with the item ids it names drawn as the game's names of the items, in the reader's language. */
fun CommandSender.sayNamed(text: String) = sendMessage(Ui.named(Texts.translate(text)))

/**
 * Translates outgoing lines to Russian when config.yml asks. A line no rule matches goes out in English,
 * which is a missing rule, not an error. Lines built from parts use tr() instead.
 */
object Texts {
    fun translate(text: String): String {
        if (Settings.language != "ru") return text
        for ((pattern, russian) in SENTENCES) if (pattern.matches(text)) return words(pattern.replace(text, russian))
        return words(text)
    }

    // What is left once a sentence is in Russian: names of places and of rows, which come in from many
    // sentences and every lookup line.
    private fun words(text: String) = WORDS.fold(text) { out, (pattern, russian) -> pattern.replace(out, russian) }

    private fun r(pattern: String) = Regex(pattern)

    // "x y z" or a Places token; one group, so a rule copies it whole.
    private const val PLACE = "-?\\d+ -?\\d+ -?\\d+|[0-9A-Z]{4}(?:-[0-9A-Z]{4}){3}|\\?"

    private val SENTENCES: List<Pair<Regex, String>> = listOf(
        // Rollback
        r("A rollback needs time: how far back to undo, for example time:1h\\.") to "Откату нужно time: насколько назад отменять, например time:1h.",
        r("player: reads what a player carries and has no place to roll back; use user:\\.") to "player: читает то, что игрок несёт, и откатывать там нечего; используй user:.",
        r("A rollback needs radius: the blocks around you it covers, or user: for all they did\\.") to "Откату нужен radius: сколько блоков вокруг тебя он охватывает, или user: — тогда всё, что сделал игрок.",
        r("radius:global undoes what named players did; give user: as well\\.") to "radius:global отменяет сделанное названными игроками; укажи и user:.",
        r("amount: narrows a lookup to item rows; a rollback does not take it\\.") to "amount: сужает поиск до строк предметов; откат его не принимает.",
        r("rolledback: narrows what a lookup shows; a rollback does not take it\\.") to "rolledback: сужает только то, что показывает поиск; откат его не принимает.",
        r("action:steal is worked out for a lookup only; roll back action:withdraw instead\\.") to "action:steal вычисляется только для поиска; для отката укажи action:withdraw.",
        r("action:inventory and action:item roll back what crossed the hands of the players user: names, wherever they were: give user:, and no radius:, event: or other action:\\.") to "action:inventory и action:item откатывают то, что прошло через руки игроков из user:, где бы они ни были: укажи user:, без radius:, event: и других action:.",
        r("Rollback preview dropped\\.") to "Предпросмотр отката сброшен.",
        r("  you see the blocks as they would stand; nothing changes before /pp apply\\.") to "  вы видите блоки такими, какими они станут; до /pp apply в мире ничего не меняется.",
        r("  right-click a container it gives back to, to see what it would hold\\.") to "  ПКМ по контейнеру, в который откат возвращает предметы, покажет, что в нём будет.",
        r("  you see the nearest blocks \\((\\d+) of (\\d+)\\) as they would stand; nothing changes before /pp apply\\.") to
            "  вы видите ближайшие блоки ($1 из $2) такими, какими они станут; до /pp apply в мире ничего не меняется.",
        r("No rollback preview to drop\\.") to "Нет предпросмотра отката.",
        r("Stopping the rollback that runs now: the chunks it has not reached yet stay as they are\\.") to
            "Останавливаю идущий откат: чанки, до которых он не дошёл, останутся как есть.",
        r("Nothing to apply: preview a rollback with /pp rollback first\\.") to "Нечего применять: сначала предпросмотр через /pp rollback.",
        r("The preview is still being read; apply once it has reported\\.") to "Предпросмотр ещё читается; примени, когда он отчитается.",
        r("Another rollback is still running; apply again once it has reported\\.") to "Другой откат ещё идёт; примени снова, когда он отчитается.",
        r("Rollback refused: (\\d+) positions changed in that window, more than the (\\d+) one rollback may write; narrow the radius or the time\\.") to
            "Откат отклонён: за это окно изменилось позиций: $1, а один откат записывает не больше $2; сузь радиус или время.",
        r("  cut it into (\\d+)×(\\d+) squares: radius:(\\d+) around points (\\d+) apart\\.") to
            "  раздели на квадраты $1×$2: radius:$3, центры шагом $4.",
        r("Rollback refused: that window holds more block history than one rollback reads; narrow the radius or the time\\.") to
            "Откат отклонён: в этом окне больше истории блоков, чем читает один откат; сузь радиус или время.",
        r("Rollback refused: that window holds more item history than one rollback reads; narrow the radius or the time\\.") to
            "Откат отклонён: в этом окне больше истории предметов, чем читает один откат; сузь радиус или время.",
        r("Rollback refused: that window holds more entity history than one rollback reads; narrow the radius or the time\\.") to
            "Откат отклонён: в этом окне больше истории сущностей, чем читает один откат; сузь радиус или время.",
        r("Debug is on: lookups and rollbacks write what they read into the server log, under \\[debug\\], until /pp debug off or a restart\\.") to
            "Отладка включена: lookup и откат пишут в лог сервера, что читают, с меткой [debug], до /pp debug off или рестарта.",
        r("Debug is off\\.") to "Отладка выключена.",
        r("Rollback refused: (\\d+) rows in that window could not be read by this build, and a rollback over part of the history would put back part of the place; nothing was done\\.") to
            "Откат отклонён: строк в этом окне, которые эта сборка не смогла прочитать: $1; откат по части истории вернул бы место лишь отчасти, ничего не сделано.",
        r("Rollback refused: a running clock could not file the moves it held back in time, and the journal would be read a move behind; try again\\.") to
            "Откат отклонён: работающие часы не успели дописать отложенные ходы, и журнал прочитался бы с отставанием на ход; попробуй ещё раз.",
        r("Rollback refused: (.*)\\.") to "Откат отклонён: $1.",
        r("The rollback failed; the server log has the details\\.") to "Откат не удался; подробности в логе сервера.",
        r("Taking back what the rollback gave back failed; the server log has the details\\.") to "Изъятие возвращённого откатом не удалось; подробности в логе сервера.",
        r("Nothing to roll back: (.*)\\.") to "Откатывать нечего: $1.",
        r("  /pp apply within (\\d+) minutes runs it, /pp cancel drops it(.*)\\.") to "  /pp apply в течение $1 мин применит, /pp cancel сбросит$2.",
        r("  would take back from (.*)\\.") to "  будет изъято: $1.",
        r("  taking back from (.*):") to "  изымаю: $1:",
        r("  would give back to (\\S+) what they lost: (.*)") to "  будет возвращено игроку $1 потерянное: $2",
        r("  giving back to (\\S+) what they lost: (.*)") to "  возвращаю игроку $1 потерянное: $2",
        r("  would swap back (.*) from (\\S+) for (.*)\\.") to "  будет обменено обратно у $2: $1 на $3.",
        r("  swapping back (.*) from (\\S+) for (.*):") to "  обмениваю обратно у $2: $1 на $3:",
        r("  took back (\\d+) (\\S+) from the container at (.*) it was put into\\.") to "  изъято $1 $2 из контейнера $3, куда их положили.",
        r("  took back (\\d+) (\\S+) out of a shulker box lying at (.*)\\.") to "  изъято $1 $2 из шалкерового ящика, лежащего на $3.",
        r("  took back (\\d+) (\\S+) lying in the world\\.") to "  изъято $1 $2, лежавших в мире.",
        r("  took back (\\d+) (\\S+) from (\\S+)\\.") to "  изъято $1 $2 у $3.",
        r("  (\\S+) held only (\\d+) of (\\d+) (\\S+); the rest is beyond reach\\.") to "  у $1 было только $2 из $3 $4; остальное недосягаемо.",
        r("  (\\S+) held only (\\d+) of (\\d+) (\\S+); the rest is looked for where they put it and what they made of it\\.") to
            "  у $1 было только $2 из $3 $4; остальное ищется там, куда он это положил, и в том, что он из этого сделал.",
        r("  (\\d+) (\\S+) are beyond reach\\.") to "  $1 $2 недосягаемы.",
        r("  (\\d+) (\\S+) were lying in the world and are gone since\\.") to "  $1 $2 лежали в мире и с тех пор пропали.",
        r("  gave back (\\d+) (\\S+) to (\\S+); (\\d+) more at their next join\\.") to "  возвращено $1 $2 игроку $3; ещё $4 при следующем входе.",
        r("  gave back (\\d+) (\\S+) to (\\S+)\\.") to "  возвращено $1 $2 игроку $3.",
        r("  (\\d+) entities to change back are gone since\\.") to "  сущностей, которые надо было изменить обратно, больше нет: $1.",
        r("  (\\d+) slot postings found no room or nothing left to take out\\.") to "  слотов без места или без того, что можно забрать: $1.",
        r("  (\\d+) positions failed; the server log has the details\\.") to "  позиций с ошибкой: $1; подробности в логе сервера.",
        r("  stopped by /pp cancel: (\\d+) positions in chunks it had not reached are left as they were\\.") to
            "  остановлено через /pp cancel: позиций в нетронутых чанках осталось как было: $1.",
        r("  the window may be shorter than a full rollback needs: (\\d+) of these positions stood as the same player had left them when it opened, and go back to that; a longer time: reaches further\\.") to
            "  окно может быть короче, чем нужно: позиций, которые на начало окна стояли так, как их оставил тот же игрок, и вернутся к этому: $1; больший time: возьмёт дальше.",
        // Lookup
        r("player: reads what went through a player's hands, which has no position; drop the radius\\.") to
            "player: читает то, что прошло через руки игрока, а у этого нет места; уберите радиус.",
        r("The lookup failed; the server log has the details\\.") to "Поиск не удался; подробности в логе сервера.",
        r("A world-wide lookup needs user:<name>, or action:-block with include:<blocks>\\.") to
            "Поиску по всему миру нужен игрок user:<имя> или action:-block с include:<блоки>.",
        r("No ore group of xray\\.ores holds (.*)\\.") to "Ни одна группа руд в настройках не содержит $1.",
        r("Nobody mined (.*) here in that time\\.") to "Здесь за это время никто не добывал $1.",
        r("The read stopped before the end of the window; a shorter time: reads all of it\\.") to
            "Чтение остановилось раньше конца окна; более короткий time: прочитает его целиком.",
        r("This world's block log is not open\\.") to "Журнал блоков этого мира не открыт.",
        r("Unknown player: (.*)") to "Неизвестный игрок: $1",
        r("Unknown world: (.*)") to "Неизвестный мир: $1",
        r("Unknown place\\.") to "Неизвестное место.",
        r("Teleport only works in spectator mode\\.") to "Телепорт работает только в режиме наблюдателя.",
        r("(.*) is not online\\.") to "$1 не в сети.",
        // Inspector, purge, status, self-checks, reconcile
        r("Only a player can use the inspector\\.") to "Инспектором может пользоваться только игрок.",
        r("That answer is not your last inspection: click the block again\\.") to "Это не последний ответ инспектора: кликни по блоку ещё раз.",
        r("Purge refused: give an age of at least a day, for example 90d\\.") to "Очистка отклонена: укажи возраст не меньше дня, например 90d.",
        r("Purge refused: a rollback is running\\.") to "Очистка отклонена: идёт откат.",
        r("Purging everything older than (\\S+); this walks the whole journal\\.") to "Удаляю всё старше $1; это проход по всему журналу.",
        r("Counting what a purge of everything older than (\\S+) would delete\\.") to "Считаю, что удалит очистка всего старше $1.",
        r("Purged (\\d+) item rows, (\\d+) block rows, (\\d+) entity rows, (\\d+) chat lines; (\\d+) opening balances written\\.") to
            "Удалено строк: предметов $1, блоков $2, сущностей $3, чата $4; записано начальных остатков: $5.",
        r("A purge would delete (\\d+) item rows, (\\d+) block rows, (\\d+) entity rows, (\\d+) chat lines; (\\d+) opening balances to write\\. /pp purge (\\S+) confirm runs it\\.") to
            "Очистка удалит строк: предметов $1, блоков $2, сущностей $3, чата $4; запишет начальных остатков: $5. /pp purge $6 confirm запустит её.",
        // CoreProtect import
        r("An import is already running; /pp import status tells how far it got\\.") to "Импорт уже идёт; '/pp import status' покажет, докуда он дошёл.",
        r("Import refused: until is a moment such as 2026-10-14T06:00:00Z\\.") to "Импорт отклонён: 'until' – это момент, например 2026-10-14T06:00:00Z.",
        r("Import refused: say copy for a copy of the file, live for the file CoreProtect writes\\.") to "Импорт отклонён: укажи 'copy' для копии файла или 'live' для файла, в который пишет CoreProtect.",
        r("Import refused: this journal begins at (\\S+); until may not be later\\.") to "Импорт отклонён: этот журнал начинается в $1; 'until' не может быть позже.",
        r("Import refused: there is no file (.+)\\.") to "Импорт отклонён: файла $1 нет.",
        r("Importing CoreProtect history older than (\\S+) from (.+); /pp import status tells how far it got\\.") to "Импортирую историю CoreProtect старше $1 из $2; '/pp import status' покажет, докуда дошло.",
        r("No import was started since the server started\\.") to "С запуска сервера импорт не начинался.",
        r("Import (.+), table (\\S*) at row (-?\\d+)\\.") to "Импорт: $1, таблица $2, строка $3.",
        r("Import counts: (.*)") to "Счётчики импорта: $1",
        r("No import is running\\.") to "Импорт не идёт.",
        r("The import stops after the page it is on; running it again goes on from there\\.") to "Импорт остановится после текущей страницы; повторный запуск продолжит с этого места.",
        r("The purge failed; the server log has the details\\.") to "Очистка не удалась; подробности в логе сервера.",
        r("The chat lookup failed; the server log has the details\\.") to "Поиск по чату не удался; подробности в логе сервера.",
        r("The status failed; the server log has the details\\.") to "Состояние не удалось получить; подробности в логе сервера.",
        r("  ledger (.*), (\\d+) transfers waiting to be written") to "  журнал предметов $1, ждут записи перемещений: $2",
        r("  (\\S+): not recorded \\(config\\.yml\\)") to "  $1: не записывается (config.yml)",
        r("  (\\S+): (.*), (\\d+) changes waiting to be written") to "  $1: $2, ждут записи изменений: $3",
        r("  unexplained since the last report: nothing") to "  необъяснённое с прошлого отчёта: ничего",
        r("  unexplained since the last report: (.*)") to "  необъяснённое с прошлого отчёта: $1",
        r("  rollback: none running") to "  откат: не идёт",
        r("  registry (\\S+) has handed out (\\d+) of its (\\d+) numbers and reuses none of them: a wider field has to be in place before the last one is gone") to
            "  реестр $1 выдал $2 из $3 номеров и не переиспользует их: поле надо расширить до того, как кончится последний",
        r("  (\\d+) gaps, see the server log") to "  разрывов: $1, смотри лог сервера",
        r("  gap: (.*)") to "  разрыв: $1",
        r("  rollback: one running for (\\d+) s") to "  откат: идёт уже $1 с",
        r("Running both self-checks to the end; this reads the whole journal\\.") to "Запускаю обе самопроверки до конца; это читает весь журнал.",
        r("The self-checks failed; the server log has the details\\.") to "Самопроверки не удались; подробности в логе сервера.",
        r("Transaction invariant: (\\d+) entries, (\\d+) gaps, (\\d+) unreadable\\.") to "Инвариант транзакций: записей $1, разрывов $2, нечитаемых $3.",
        r("  stopped on the round limit; run it again to cover the rest\\.") to "  остановлено на пределе раундов; запусти ещё раз, чтобы пройти остальное.",
        r("Name the player to reconcile\\.") to "Назови игрока для сверки.",
        r("(\\S+) matches the ledger; nothing differs\\.") to "$1 совпадает с журналом; расхождений нет.",
        r("(\\S+) differs from the ledger on (\\d+) forms:") to "$1 расходится с журналом по предметам: $2",
        r("unknown parameter '(.*)', expected one of (.*)") to "неизвестный параметр '$1'; ожидается один из: $2",
        r("'(.*)' has no value") to "у '$1' нет значения",
        r("'(.*)' is not a time, expected 1h, 2h-1h, 14:00, 03\\.11 or 03\\.11_14:00-03\\.11_18:00") to "'$1' – не время; ожидается 1h, 2h-1h, 14:00, 03.11 или 03.11_14:00-03.11_18:00",
        r("'(.*)' is not a radius, expected 0 to (\\d+) blocks or 'global'") to "'$1' — не радиус; ожидается от 0 до $2 блоков или 'global'",
        r("'(.*)' is not an action, expected one of (.*)") to "'$1' — не действие; ожидается одно из: $2",
        r("'(.*)' is a half of chat, which only /pp chat reads") to "'$1' – половина чата, её читает только /pp chat",
        r("'(.*)': a theft is worked out for each withdrawal, so exclude:steal is not taken; use exclude:withdraw instead") to "'$1': кражу вычисляют для каждого изъятия отдельно, поэтому exclude:steal не принимается; вместо него exclude:withdraw",
        r("'(.*)' is not a page number") to "'$1' — не номер страницы",
        r("'(.*)' is neither yes nor no") to "'$1' — ни 'yes', ни 'no'",
        r("'(.*)' is not an amount, expected 5, >=5, <10 or 5-10") to "'$1' — не количество; ожидается 5, >=5, <10 или 5-10",
        r("'(.*)' is not an event, click a lookup line to fill one in") to "'$1' — не событие; нажми на строку поиска, чтобы подставить его",
        r("unknown flag '(.*)', expected #count, #sum or #all") to "неизвестный флаг '$1'; ожидается #count, #sum или #all",
        r("'(.*)' is not a part, expected part:block or part:contents") to "'$1' – не часть; ожидается part:block или part:contents",
        r("'(.*)' is not a position, expected x,y,z") to "'$1' — не позиция; ожидается x,y,z",
        r("'(.*)' is not a moment; the page buttons fill it in") to "'$1' — не момент времени; его подставляют кнопки страниц",
        r("'(.*)' is not a row count between 1 and (\\d+)") to "'$1' — не число строк от 1 до $2",
        r("  \\.\\.\\. and (\\d+) more") to "  ... и ещё $1",
        r("Two planes: (\\d+) positions compared, (\\d+) gaps, (\\d+) overdrawn, (\\d+) the block plane never recorded, (\\d+) too recent to judge, (\\d+) unreadable\\.") to "Две плоскости: сравнено позиций $1, разрывов $2, перерасходов $3, не записано плоскостью блоков $4, слишком свежих $5, нечитаемых $6.",
        r("  gap in (\\S+) at ($PLACE): (\\S+) stands there, the item plane holds (-?\\d+) confirmed and (-?\\d+) inferred") to "  разрыв в $1 на $2: стоит $3, в плоскости предметов подтверждённых $4 и выведенных $5",
        r("  (\\d+) positions were touched too recently; 'verify recent' judges them too\\.") to "  позиций, тронутых слишком недавно: $1; их проверяет и 'verify recent'.",
        r("Anything held before the ledger was opened differs by exactly that much for ever; a difference that stays put is that constant rather than a leak\\.") to "Всё, что было до открытия журнала, навсегда расходится ровно на эту величину; неизменная разница — это она, а не утечка.",
        r("The ledger is not open\\.") to "Журнал не открыт.",
        r("Nothing said or run matches\\.") to "Ничего сказанного или выполненного не найдено.",
        r("Nothing was inside\\.") to "Внутри ничего не было.",
        // MCP
        r("Only a player can have an MCP token\\.") to "MCP-токен может быть только у игрока.",
        r("The MCP add-on is off; config\\.yml turns it on\\.") to "MCP-аддон выключен; его включают в config.yml.",
        r("Your MCP token is revoked\\.") to "Твой MCP-токен отозван.",
        r("You have no MCP token to revoke\\.") to "У тебя нет MCP-токена для отзыва.",
    )

    private val WORDS: List<Pair<Regex, String>> = listOf(
        r(" slot ") to " слот ",
        // Not inside a CoreProtect table's name: the import's counts name them as they are.
        r("\\bcontainer ") to "контейнер ",
        r(" from ") to " из ",
        r(" to ") to " в ",
        r(" at ($PLACE)") to " в $1",
        r("(\\d+) blocks around ") to "$1 блоков вокруг ",
        r("everything (.*) did since ") to "всё, что сделал $1, с ",
        r("what crossed the hands of (.*) since ") to "что прошло через руки $1, с ",
        r(" since ") to " с ",
        r(" until ") to " до ",
        r("event (\\d+) в ") to "событие $1 в ",
        r("(\\d+) items lying in the world: ") to "предметов в мире ($1): ",
        r("gone for good: ") to "пропало насовсем: ",
        r(" \\(offline, at their next join\\)") to " (не в сети, при следующем входе)",
        r("; /pp lookup with the same words shows the rows") to "; /pp lookup с теми же словами покажет строки",
        r("the block history of this world is not open") to "журнал блоков этого мира не открыт",
        r("those players did more in that window than one rollback reads; narrow the time") to "эти игроки сделали за окно больше, чем читает один откат; сузь время",
        r("the chunks it works in did not load within (\\d+) s") to "чанки отката не загрузились за $1 с",
    )
}
