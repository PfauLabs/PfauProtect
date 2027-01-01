# CLAUDE.md

PfauProtect: Canvas (Folia fork) plugin, Minecraft 26.4.1, Canvas build 1066. Item ledger + per-world block log + rollback. Kotlin 2.4, JVM 25.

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
- Folia: touch world/player state only on the owning region thread; RocksDB I/O off it, never on a region thread. Only exceptions:
  - `Attribution.journalRemoverAt`, `journalPlacerAt` (with `placerOrJournal` over it), `planterAt`: one newest block-row read per event;
  - `Attribution.journalPourer`: one pass of one iterator per event over the newest rows of the liquids that met and their nearest sources (4 each), up to the first that names somebody;
  - `PlacedForms.formAt`/`takeFormsAt`: one batched placed-form read per event (every placed block has a form, too many to hold in memory, and a falling block carries its form at once). What only files the form (commands, rollback, `logChange`) calls `writeOff`, which reads on the writer thread;
  - `BlockLogs.open` from `WorldLoadEvent`: Canvas loads a world on the global tick thread, not a region, and a base opened later would lose the world's first rows.
- `onDisable` closes per-world databases before the ledger.
- Register `NestedCaptureListener` before `BlockMechanismListener`.
- Rows are never rewritten; rollback only adds compensating rows (`Cause.ROLLBACK`).
- A new user message is written as `tr(en, ru)` at the call site (`TextsCoverageTest` fails otherwise): English plus Russian. A phrase said from 3+ places becomes a getter in `Texts`. Never keep a `tr(...)` result in a `val` set once at init: the language is read at call time.
- Tests live in the package of the code they test.

## Lint policy

- CI runs `./gradlew detektMain detektTest ktlintCheck kotachiCheck` and the architecture test (`ArchitectureTest`, part of `test`). Use `detektMain`/`detektTest` (type-resolved), not plain `detekt`. Rules: `config/detekt/detekt.yml` (stdout calls, swallowed/empty/generic catches, detekt defaults), `.editorconfig` for ktlint.
- Architecture test: no cycles between top-level packages, no setter/field writes into non-DTO classes of another package, no directory with >15 `.kt` files, no file >2000 lines, no `@Suppress` without a comment on the same or previous line.
- Existing findings are frozen in baselines (`config/detekt/baseline/`, `config/ktlint/baseline.xml`, `config/archunit/`, `kotachi-baseline.json`) and baselines only shrink: new code passes with zero additions. The architecture test fails on stale entries too.
- CI fails if any baseline file gets more entries than on the base branch; adding a new rule with existing violations needs the lead's OK and an admin merge.
- Fix findings properly, don't game the rule (no renames or splits just to dodge a check). A touched function or file with baseline findings gets fixed, then drop the entries: `detektBaselineMain`/`detektBaselineTest`/`ktlintGenerateBaseline`, `./gradlew test --tests '*ArchitectureTest' -Parch.update=true`. Never run them to add entries.
- After Kotlin changes run `./gradlew kotachiCheck` (all 11 rules; also part of `check`) and fix what it reports. Suppress with `// kotachi-ignore[<rule>]: <reason>` only when the finding's `legit if` holds. Old findings are frozen in `kotachi-baseline.json` (keyed by declaration, not line); CI fails on any fingerprint not on the base branch, so the file only shrinks. After fixing baselined findings drop them with `./gradlew kotachiCheck --write-baseline=kotachi-baseline.json`; never to add entries.
- `@Suppress` only with a reason comment.

## Docs

- Working on architecture (packages, storage, capture, attribution, commands, rollback, settings) or `/pp lookup` / `/pp purge` semantics – read `docs/architecture.md` first.
- Working on specs, phases or test plans – read `.planning/README.md` first.
- Before writing an event listener – read `.planning/PHASE2-FACTS.md` (verified Canvas event behaviour).

## Conventions

- Commit messages in Russian with `feat:`/`fix:`/`test:`/`refactor:`/`chore:`/`docs:`; body explains why.
- Code comments in English, explain why not what; match existing density.
