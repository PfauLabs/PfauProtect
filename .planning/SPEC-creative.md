# Limited creative

A server sells creative mode for building. Anything creative makes may exist only as a placed block that
yields nothing: it drops nothing when broken, and no item, resource, entity or advantage leaves the creative
session any other way. Prior art: CreativeControl and ShareControl. Almost all of their open bugs came from
a mark that did not follow its block and from mechanics nobody handled: pistons, falling blocks, water,
donkey chests, ender chests, feeding animals. Hence the rule here: **whatever is not explicitly allowed
is denied**, and a mechanic that could move a marked block, or make something out of one, is refused
(fail-closed).

## Who is restricted

- The gamemode is switched externally (`/gamemode`, another plugin). We only react to
  `PlayerGameModeChangeEvent` at MONITOR, `ignoreCancelled`.
- A player who enters CREATIVE without `pfauprotect.creative.unrestricted` (default op) gets a **stash**.
  **Restricted = gamemode CREATIVE and a stash present.** This is a session state, not a live permission
  check. An op who enters creative gets no stash and plays plain vanilla creative.
- `creative.enabled: false` (the default) stops stashes from being made. A player who already has a stash
  still gets it back when leaving creative, so turning the feature off never traps anyone's items.

## Stash (separate saved inventory)

- On entering creative: `closeInventory()` first, so the crafting grid and the cursor return through
  normal capture, then a capture pass. After that every survival slot goes into the stash: 36 main slots,
  4 armour, offhand (inventory indices 0..40) and the cursor (index 41). The inventory is cleared and the
  stash is written to the player's PDC: key `pfauprotect:creative_stash`,
  `ItemStack.serializeItemsAsBytes` over a 42-element list, empties included.
  The PDC lives in the same `.dat` as the inventory, so a crash can't split them.
- On leaving creative (to any other mode): `closeInventory()`, a capture pass, clear the creative
  inventory, put the stash back into the same indices, remove the PDC key.
- On join: a player not in creative who still has a stash gets the leave step (safety).
- Journal: a new holder `CreativeStash(uuid, slot)` (a `PlayerHolder`; a new `HolderType` id, never
  reused) and new causes `CREATIVE_STASH` (slot → stash) and `CREATIVE_UNSTASH` (stash → slot). What is
  wiped on leaving is written as `CREATIVE_SET` from the slot to `Void`. Each move is one `Transfer` per
  non-empty stack, the slot holder taken from `playerHolders` / `PlayerCursor`.
- `ContainerCaptureListener` gets one public entry (name it e.g. `rewrite(player) { ... rows }`):
  `recompute(player)`, run the change, `sink(rows)`, `rebaseline(player, naming = false)`. The pass then
  never sees the swap as an unexplained change.
- `ownHolders` includes `CreativeStash(uuid, 0)`, and `ownSlots` counts the stash decoded from the PDC.
  Then the join reconciliation and the periodic reconciliation balance, and `u:` lookups see the stash.
  Lookup draws the holder (beside `PlayerEnder` in `Lookup.kt`) as "creative stash" /
  "хранилище творчества".
- While a stash stands the survival items are in it, so a rollback works on the stash, not on the creative slots:
  confiscation takes what is owed out of the stash, and restitution puts what is given into it (the slot the item
  was first in, armour and off-hand included, then the stash's storage). Both write `ROLLBACK` rows with a
  `CreativeStash` end themselves, since no pass sees the stash. The items come back into the inventory when
  creative ends.

## Item filter (what creative can hold)

- `InventoryCreativeEvent`: the cursor the client asks for must be an allowed block material, else the
  event is cancelled. When it is allowed, the cursor is replaced with a fresh `ItemStack(type, amount)`
  with no components, which removes container contents, BE data, names and lore.
- `PlayerPickBlockEvent` / `PlayerPickItemEvent` in creative: refused if the block isn't allowed, and
  never with data (cancel it if the API can't turn the data off).
- **Authoritative gate, `BlockPlaceEvent` (also `BlockMultiPlaceEvent`) of a restricted player:** cancel
  unless the material is allowed and the item in hand `isSimilar(ItemStack(type))`, i.e. carries no
  components.

### Allowed materials

Computed once at enable (and on reload) from `Material` values that are `isBlock && isItem && !isLegacy`:

1. **Hard deny in code, not configurable** (each one turns creative into resources, entities or
   free mining):
   - any `hasGravity()`, TNT;
   - shulker boxes, spawner, trial spawner, vault, creaking heart, budding amethyst, sculk catalyst,
     beehive, bee nest;
   - infested blocks, turtle egg, sniffer egg, frogspawn, dragon egg, respawn anchor;
   - wither skeleton skull (+ wall), carved pumpkin, jack o'lantern;
   - command, structure and jigsaw blocks, barrier, light, bedrock, end portal frame, reinforced
     deepslate;
   - plants that grow or multiply: saplings, mangrove propagule, `Tag.CROPS`, stems, cactus, sugar cane,
     bamboo, kelp, all vines (incl. cave/weeping/twisting), chorus, cocoa, sweet berry bush, nether wart,
     mushrooms, crimson/warped fungus.
2. **Functional** (denied unless listed in `creative.functional`):
   - every material whose `createBlockData().createBlockState()` is a `TileState`, except signs,
     hanging signs, banners and heads (other than the wither skull);
   - crafting table, grindstone, stonecutter, loom, cartography table, smithing table, fletching table,
     composter, cauldron, lodestone, note block;
   - `#beacon_base_blocks` (a beacon pyramid for free) and `#enchantment_power_provider`
     (bookshelves for enchanting).
3. `creative.deny`: extra materials/tags the admin forbids.
4. Everything else is allowed.

## What a restricted player cannot do

Each is cancelled, with one short message where the player acted (rate-limited, one per second):

- drop an item (`PlayerDropItemEvent`). Death: `keepInventory = true`, drops cleared, `droppedExp = 0`;
- pick up items, arrows or XP (`PlayerAttemptPickupItemEvent`, `EntityPickupItemEvent`,
  `PlayerPickupArrowEvent`, `PlayerPickupExperienceEvent`);
- open any inventory except their own (`InventoryOpenEvent`; ender chest, minecarts and donkeys
  included); craft (`PrepareItemCraftEvent` result null, `CraftItemEvent` cancel);
- right-click a block: `setUseInteractedBlock(DENY)` (placing against it still works), except doors,
  trapdoors, fence gates, buttons, levers, repeaters, comparators, daylight detectors, bells and signs.
  This closes flower pots, composters, shelves, decorated pots, jukeboxes, cauldrons, lecterns and
  chiseled bookshelves;
- touch entities: `PlayerInteractEntityEvent`/`AtEntity`, armor stand manipulate, any damage they deal
  (directly or by projectile), hanging break, vehicle damage/destroy/enter, `EntityPlaceEvent`, leash,
  shear;
- launch projectiles; use buckets (`PlayerBucketEmptyEvent`/`FillEvent`);
- run commands outside `creative.commands`. Default whitelist: `msg, tell, w, r, me, list, help,
  gamemode`. The check is on the first word with the namespace stripped and lowercased.

## Marks (blocks placed in creative)

- Stored in the chunk PDC: key `pfauprotect:creative`, sorted `INTEGER_ARRAY` of packed local positions
  (x 4 bits, z 4 bits, y as `y - world.minHeight`), with `pfauprotect:creative_from`, a parallel `LONG_ARRAY`
  of the millis each mark was set. A mark that ends (unmark, lazy stale clear) goes to
  `pfauprotect:creative_history`, `LONG_ARRAY` of triples (position, from, until); intervals closed more than
  `creative.marks.history-days` ago (default 0 = forever; a rollback older than a set limit brings blocks back unmarked) are pruned when the chunk is next written.
  `CreativeMarks.markedAt(block, t)` says whether the position was marked at `t`. Read and written only on the
  chunk's region thread. No RocksDB on that thread.
- Marked after the restricted player's `BlockPlaceEvent` is accepted (MONITOR, `ignoreCancelled`). A
  multi-block (bed, door, tall plant) marks both halves. Any non-creative placement at a marked position
  clears the mark there.
- A mark counts only while the block there is neither air nor liquid. A stale mark is cleared when
  noticed.
- Marked block removed:
  - **player break**: `expToDrop = 0`. In `BlockDropItemEvent`, take out the block's own drops (what
    `getDrops(tool, player)` of the block and of its other half returned at break time, matched by type
    and amount) and leave the rest, i.e. survival contents of a container;
  - **`BlockDestroyEvent`** (support lost, wither, ravager): `setWillDrop(false)`;
  - **`BlockBreakBlockEvent`** (water, piston breaking it): drops cleared;
  - **explosions**: listener registered after `BlockDestructionListener`, at MONITOR (capture has read the
    states by then). Each marked block in `blockList()` is set to AIR with `applyPhysics = false`, so the
    explosion finds air there. Marked blocks that hold an inventory are taken out of `blockList()`
    instead, so they survive (fail-closed: their contents must not vanish);
  - **burn, fade or form into air or liquid**: the mark is cleared.
- Refused (cancelled) when a marked block is involved:
  - pistons (extend/retract: any moved block marked);
  - an enderman picking it up (`EntityChangeBlockEvent`);
  - `BlockFertilizeEvent`, `PlayerHarvestBlockEvent`, `PlayerShearBlockEvent`;
  - `CreatureSpawnEvent` with reason `BUILD_*` when any block in x±1, y..y+2, z±1 of the spawn location
    is marked.
- Journal: placement by a restricted player gets a new cause `BLK_CREATIVE_PLACE`. `BlockCaptureListener`
  receives a `(Player) -> Boolean` from the root wiring, which avoids a package cycle. Lookup and inspector
  show it as "placed (creative)" / "поставил (творчество)".
- Rollback: a position the rollback sets back to a block gets the mark if `CreativeMarks.markedAt(block, t - 1)`,
  where `t` is the timestamp of the journal row whose `before` the rollback restores (the settlement's `back`
  step). Recorded history, not a guess from rows; read on the region thread from the chunk PDC. Every other
  position the rollback changes loses its mark.

## Config (`creative:` in config.yml)

```yaml
creative:
  enabled: false
  functional: []        # functional blocks creative may place: materials or #tags
  deny: []              # extra materials or #tags creative may never take
  commands: [msg, tell, w, r, me, list, help, gamemode]
```

Permission `pfauprotect.creative.unrestricted` (default op), declared in `build.gradle.kts` `bukkit {}`.

## Not done (on purpose)

- Regions and per-world settings. The feature is global.
- Moving a mark with its block: pistons and falling blocks are refused instead.
- Redstone dust, string and seeds: these items place a block but aren't block items, so creative has none.
- WorldEdit.

## Status

- [x] A: done (bca6152, 510e374). Code lives in the root package (`Stash.kt`, `CreativeModes.kt`, `CreativeRules.kt`, `CreativeMaterials.kt`): a new top-level package fails the cycle check. Holder 11, causes 0xBA/0xBB, 0xBC kept for `BLK_CREATIVE_PLACE`.
- [x] B: marks, no drops, mechanisms, `BLK_CREATIVE_PLACE` (0xBC), rollback marks.
- [x] C: every rule configurable (see below); docs/architecture.md and README sections.
- [x] Live bot run CR1–CR19 (mc-testbot, pack pfauprotect) green after the placement and bone-meal fixes.
- [x] /code-review and local cr: findings fixed (eeadba4), bot run CR1–CR23 green.

## Stage C: everything configurable (open source)

Other servers will run this, so no rule is fixed in code. The code keeps only the mechanism; every list and
every rule has a config entry whose default is today's behaviour. Entries in material lists are a material
name, a `#tag` of blocks, or a glob with `*` (`*_shulker_box`, `infested_*`, `*vine*`), case-insensitive,
`minecraft:` optional. An unknown entry gets one warning in the log and is otherwise ignored.

```yaml
creative:
  enabled: false
  blocks:
    # Never available to creative. The default list is today's HARD_DENY plus the patterns from
    # CreativeMaterials.hardDenied (shulker boxes, infested, vines, #saplings, #crops).
    deny: [...]
    deny-falling: true            # blocks that fall: sand, gravel, concrete powder, anvils, dripstone
    # Functional blocks are denied unless listed in `allow-functional`. Block entities count as functional,
    # except those matching `plain-block-entities`; `functional` names the extra non-block-entity ones.
    functional: [crafting_table, grindstone, stonecutter, loom, cartography_table, smithing_table,
                 fletching_table, composter, cauldron, lodestone, note_block,
                 "#beacon_base_blocks", "#enchantment_power_provider"]
    plain-block-entities: ["*_sign", "*_banner", "*_head", "*_skull"]
    allow-functional: []
  # Blocks a restricted player may still right-click (everything else: placing against it only).
  usable: [lever, repeater, comparator, daylight_detector, bell, "#doors", "#trapdoors", "#fence_gates",
           "#buttons", "#all_signs"]
  commands: [msg, tell, w, r, me, list, help, gamemode]
  # Each rule can be switched off: true = refused in restricted creative.
  refuse:
    drop: true
    pickup: true          # items, arrows, experience
    death-drops: true
    containers: true      # opening any inventory but their own
    crafting: true
    block-use: true       # right-click on blocks outside `usable`
    entities: true        # interact, damage, vehicles, leash, shear, armor stands, placing entities
    projectiles: true
    buckets: true
    commands: true
  marks:
    enabled: true         # off: creative blocks are not marked and drop as usual
    # no-drops: anyone breaks it, nothing drops. creative-only: only a player in creative can break it.
    break: no-drops
    # no-drops: an explosion destroys it without a drop. protect: it survives explosions.
    explosions: no-drops
    pistons: true         # refuse pistons that move a marked block
    endermen: true
    growth: true          # bone meal, harvesting, shearing marked blocks
    golems: true          # golems and withers built from marked blocks
```

- Keep the stash (the entering/leaving logic) as is. It is not optional: without it, creative has no
  boundary.
- The existing keys `creative.functional` / `creative.deny` are replaced by the ones above. The feature is
  not released, so no migration.
- `docs/architecture.md` gets a short "Limited creative" paragraph in its style. The README gets a section
  for server owners: what it does, the config with explanations, the permission, and the known limits
  (from "Not done").
