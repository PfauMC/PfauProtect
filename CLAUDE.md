# CLAUDE.md

PfauProtect: Canvas (Folia fork) plugin, Minecraft 26.3, Canvas build 956. Item ledger + per-world block log + rollback. Kotlin 2.4, JVM 25.

## Commands

```
./gradlew build                                                    # compile + tests + plugin jar
./gradlew test                                                     # all tests
./gradlew test --tests 'io.pfaumc.pfauprotect.storage.StorageTest' # one class
./gradlew test --tests 'io.pfaumc.pfauprotect.storage.StorageTest.*name*' # one method
./gradlew runServer                                                # Canvas server (not on Windows)
scripts/test-server.sh start|stop|logs                             # same server in a Linux container
PPT_LANG=ru scripts/test-server.sh start                           # Russian live check
```

- Nothing is shaded. Runtime deps go through `library(...)`; `kotlin.stdlib.default.dependency=false`, so declare a new dependency twice: `library(...)` and `testImplementation(...)`.
- Canvas build is pinned in `canvasBuild` (`build.gradle.kts`) and `CANVAS_BUILD` (`scripts/test-server.sh`): change both.
- RocksDB is `compileOnly`; native classifier jars: server gets `osx`, `linux64` (literals in `bukkit { libraries }`), tests also get `win64` (`testImplementation`). A platform the server must run on goes into both lists. `runServer` on Windows cannot load the plugin: use `scripts/test-server.sh`.
- First test run is slow (`ServerRegistries` bootstraps registries, writes gitignored `config/`, `logs/` to `build/test-work`). Tests run in up to 4 forks, each pays that bootstrap once.
- Shipping to vanilla needs no local build: CI `build` on a push to main uploads the tested jar as artifact `pfauprotect-<sha>`, `pfaumc-infra/stacks/core/scripts/bump-pfauprotect.sh <sha>` takes it from there (artifacts last 90 days).
- Never rebuild or run `gradle test` while a `runServer` server runs from this build (jar swap). The Docker server uses a copy in `run/plugins` made at `start`.

## Rules

- On-disk numbers (`Cause` codes, `HolderType`, `Kind`, registry ids) never change or get reused: add new values, never renumber.
- Bump `SCHEMA_VERSION` (`Storage.kt`) or `BLOCK_SCHEMA_VERSION` (`BlockStore.kt`) when a key layout, CF set or meaning of stored numbers changes.
- Folia: touch world/player state only on the owning region thread; RocksDB I/O off it, never on a region thread. Only exceptions: `Attribution.journalRemoverAt`, `journalPlacerAt` (one newest block-row read per event).
- `onDisable` closes per-world databases before the ledger.
- Register `NestedCaptureListener` before `BlockMechanismListener`.
- Rows are never rewritten; rollback only adds compensating rows (`Cause.ROLLBACK`).
- A new user message needs a line in `Texts.kt` (`TextsCoverageTest` fails otherwise). Messages are written in English.
- Tests live in the package of the code they test.

## Lint policy

- CI runs `./gradlew detektMain detektTest ktlintCheck` and the architecture test (`ArchitectureTest`, part of `test`). Use `detektMain`/`detektTest` (type-resolved), not plain `detekt`. Rules: `config/detekt/detekt.yml` (stdout calls, swallowed/empty/generic catches, detekt defaults), `.editorconfig` for ktlint.
- Architecture test: no cycles between top-level packages, no setter/field writes into non-DTO classes of another package, no directory with >15 `.kt` files, no file >2000 lines, no `@Suppress` without a comment on the same or previous line.
- Existing findings are frozen in baselines (`config/detekt/baseline/`, `config/ktlint/baseline.xml`, `config/archunit/`) and baselines only shrink: new code passes with zero additions. The architecture test fails on stale entries too.
- CI fails if any baseline file gets more entries than on the base branch; adding a new rule with existing violations needs the lead's OK and an admin merge.
- Fix findings properly, don't game the rule (no renames or splits just to dodge a check). A touched function or file with baseline findings gets fixed, then drop the entries: `detektBaselineMain`/`detektBaselineTest`/`ktlintGenerateBaseline`, `./gradlew test --tests '*ArchitectureTest' -Parch.update=true`. Never run them to add entries.
- `@Suppress` only with a reason comment.

## Docs

- Working on architecture (packages, storage, capture, attribution, commands, rollback, settings) or `/pp lookup` / `/pp purge` semantics – read `docs/architecture.md` first.
- Working on specs, phases or test plans – read `.planning/README.md` first.
- Before writing an event listener – read `.planning/PHASE2-FACTS.md` (verified Canvas event behaviour).

## Conventions

- Commit messages in Russian with `feat:`/`fix:`/`test:`/`refactor:`/`chore:`/`docs:`; body explains why.
- Code comments in English, explain why not what; match existing density.
