# Beeings for Marrow (Blood / `.clot`)

Beeings ships a native **Marrow** port for **Minecraft 26.4.1**, written in **Blood 0.0.28** against the **Marrow v0.3.26–v0.3.28** SDK. The port lives in [`marrow/`](../marrow) and is packaged as one immutable, BLAKE3-verified `.clot` image: `build/release/beeings-marrow-0.1.1+26.4.1.clot`.

It keeps the same player-facing behavior as the Fabric, NeoForge, and Forge editions. Bees have moods and react to damage, hive and flower placement or breaks, honey harvests (smoked or unsmoked), offered flowers, nearby creatures and bees, rain, night, and idle moments with mood-tinted speech bubbles rendered natively with Minecraft's live font. The bundled BeeLLM models run off-thread in pure Blood via Marrow background jobs, with no external server, API keys, or separate model downloads.

## At a Glance

| Item | Value |
| --- | --- |
| Target Minecraft | `26.4.1` |
| Marrow SDK | `v0.3.28` (`sdk: "^0.3.26"`) |
| Blood language | `0.0.28` |
| Runtime | JDK 25 (Marrow FFM host) |
| Mod id / namespace | `beeings` |
| Side | `.Both` (`has_jobs: true`, `has_config_screen: true`) |
| Mod version | `0.1.1` (`beeings-marrow-0.1.1+26.4.1.clot`) |
| Release artifact | `build/release/beeings-marrow-0.1.1+26.4.1.clot` |
| Native config | `config/beeings.bcfg` (`marrow.Save` + native `config_schema()` UI) |
| Bundled models | `beellm-2.0-1m-mood.bin` (1.16 MiB), `beellm-2.0-12m-mood.bin` (12.19 MiB) |

## Architecture

### Source Layout

| Path | Role |
| --- | --- |
| [`marrow/package.blood`](../marrow/package.blood) | Blood package descriptor with `caps: []`, `test_caps: []` (zero OS/FFI in mod or packaged tests), and `unloaded: ["marrow.blood"]` |
| [`marrow/marrow.blood`](../marrow/marrow.blood) | Declarative Marrow `Mod { ... }` manifest (`sdk: "^0.3.26"`, `has_jobs: true`, `has_config_screen: true`, explicit capabilities and hooks) |
| [`marrow/lib.blood`](../marrow/lib.blood) | Mod entrypoint, domain-scoped `ServerState`/`ClientState`, stateful `on_job` inference worker, hooks, and config |
| [`marrow/net.blood`](../marrow/net.blood) | Wire codecs and `marrow.Net` channel helpers for `beeings:announce`, `beeings:bubble`, `beeings:spin`, and `beeings:hello` |
| [`marrow/reactions.blood`](../marrow/reactions.blood) | Per-bee reaction tracking, player sweeps, flower/creature/weather/social observation, anger filtering, and job dispatch |
| [`marrow/names.blood`](../marrow/names.blood) | Vanilla `#minecraft:flowers`, mob display names, and block state path/display-name helpers |
| [`marrow/directives.blood`](../marrow/directives.blood) | Active per-bee directive tracking and native vanilla mob navigation (`entity_move_to`, `entity_look_at`, `entity_set_anger`, `bee_info`) |
| [`marrow/bubbles.blood`](../marrow/bubbles.blood) | Client speech bubble lifecycle, wrapping, native `Gpu.world_text_draw_outlined` rendering, nametag lift, and `POSE_PART_ROOT` cosmetic spins |
| [`marrow/gguf.blood`](../marrow/gguf.blood) | Streaming GGUF v2/v3 reader with F32, F16, and block-32 Q8_0 tensors |
| [`marrow/tokenizer.blood`](../marrow/tokenizer.blood) | SentencePiece/SPM vocabulary, merge encoding, and decoding |
| [`marrow/llama.blood`](../marrow/llama.blood) | Llama model loading, RoPE, KV cache, sequential and batched prefill forward passes |
| [`marrow/engine.blood`](../marrow/engine.blood) | `BeeEngine`, sampling options, prefix cache, synchronous replies, and cancellable incremental sessions |
| [`marrow/config.blood`](../marrow/config.blood) | `BeeingsConfig`, defaults, bounds clamping, `marrow.Save` `.bcfg` load/save, and declarative `config_schema()` for Marrow's built-in config screen |
| [`marrow/reply.blood`](../marrow/reply.blood) | `Mood`, `Intensity`, `BeeReply`, tag parsing, wire codes, colors, and prefill text |
| [`marrow/mind.blood`](../marrow/mind.blood) | Event kinds, action lexicon, temperament bias, event policy, and directive resolution |
| [`marrow/prompts.blood`](../marrow/prompts.blood) | Server event prompts, client-fallback prompt, and canned `stub` brain replies |
| [`marrow/scheduler.blood`](../marrow/scheduler.blood) | Per-bee cooldowns, server-wide reply rate budget, and per-player bubble budget |
| [`marrow/engine_tests.blood`](../marrow/engine_tests.blood) | Pure engine unit tests (FP16, Q8_0, synthetic GGUF, sampler) |
| [`marrow/mind_tests.blood`](../marrow/mind_tests.blood) | Config, reply, mind, prompt, and scheduler tests |
| [`marrow/reaction_tests.blood`](../marrow/reaction_tests.blood) | Reaction sweeps, flower offering, social/weather events, and directives tests |
| [`marrow/mod_tests.blood`](../marrow/mod_tests.blood) | End-to-end `marrow.SimHost` tests covering domain state isolation, dedicated-server init, vanilla block hooks, `beehive_info`, `bee_info`, `entity_move_to`, `entity_set_anger`, `on_job`, `config_schema()`, and `@budget` |
| [`marrow/bubble_tests.blood`](../marrow/bubble_tests.blood) | Palette, wrapping, `world_text_draw_outlined` commands, nametag lift, `POSE_PART_ROOT` spins, and F1 tests |
| [`marrow-tests/golden_tests.blood`](../marrow-tests/golden_tests.blood) | Sibling host-FS test package verifying 20/20 golden parity on both bundled BeeLLM models and real-1M `on_job` asset streaming |
| [`marrow/assets/beeings/icon.png`](../marrow/assets/beeings/icon.png) | Mod icon packed into the `.clot` asset VFS |

The bundled model files under `src/main/resources/beeings/models/` are staged into the `.clot` asset VFS under `assets/beeings/` during packaging, together with `icon.png`. No Minecraft font bitmaps or Mojang assets are bundled.

### Zero-OS Blood Package and Explicit Marrow Capabilities

`marrow/package.blood` keeps Blood's compile-time OS/FFI firewall closed:

```blood
Package {
    name: "beeings"
    caps: []
    test_caps: []
    unloaded: ["marrow.blood"]
    deps: [
        Dep { name: "marrow", caps: [] },
        Dep { name: "prim", caps: [] },
        Dep { name: "wire", caps: [] },
        Dep { name: "math", caps: [] },
        Dep { name: "ai", caps: [] },
        Dep { name: "resource", caps: [] },
        Dep { name: "content", caps: [] },
    ]
}
```

- `caps: []` and `test_caps: []` mean the shipped mod passes `marrow check --strict-wiring --sandbox --blood` with zero violations and zero OS syscall or FFI access.
- Repository-local GGUF golden-parity tests live in the sibling `marrow-tests/` package (outside `marrow/`, never packed into `.marrow`).
- `unloaded: ["marrow.blood"]` excludes the declarative manifest from Blood compilation.

Runtime privileges are separate, explicit engine capabilities declared in `marrow/marrow.blood`: a standalone `.Both` mod for `mc: ["26.4.1"]` with `sdk: "^0.3.26"`, `has_jobs: true`, `has_config_screen: true`, `deps: []`, and `caps: [.Assets, .Net, .Render, .Save, .WorldRead, .WorldWrite]` (zero sensitive `.Files` permissions).

| Capability | Service | Use in Beeings |
| --- | --- | --- |
| `.Assets` | `marrow.Assets` | Stream packed BeeLLM GGUF models (`read_asset_range` in 1 MiB chunks) and mod icon from the `.clot` asset VFS |
| `.Net` | `marrow.Net` | Sync server-authoritative announcements, speech bubbles, and cosmetic spins (`beeings:announce`, `beeings:bubble`, `beeings:spin`, `beeings:hello`) |
| `.Render` | `marrow.Gpu` | Read `Gpu.camera_pose()`, draw native 3D outlined/plate world text (`Gpu.world_text_draw_outlined`), and apply cosmetic bee root spins (`Gpu.entity_pose_offset(POSE_PART_ROOT)`) |
| `.Save` | `marrow.Save` | Persist and load native configuration in `config/beeings.bcfg` |
| `.WorldRead` | `marrow.WorldRead` | Query nearby bees/entities, `beehive_info`, `bee_info`, `entity_anger`, `entity_display_name`, `entity_custom_name`, `block_state_prop`, weather/time, and held items |
| `.WorldWrite` | `marrow.WorldWrite` | Native vanilla mob navigation (`entity_move_to`, `entity_stop_navigation`, `entity_look_at`), vanilla anger (`entity_set_anger`), and gentle flee velocity nudges |

State is split cleanly by Marrow domain handles (`marrow.state_claim_server<ServerState>` in `STATE_DOMAIN_SERVER` vs `marrow.state_claim_client<ClientState>` in `STATE_DOMAIN_CLIENT`, skipped on dedicated servers), so singleplayer integrated server ticks and client render/tick hooks never contend on a shared state lock.

### Pure-Blood Inference Engine and Off-Thread `on_job` Worker

The inference stack is implemented entirely in Blood with no JVM classes or external runtime dependencies:

- **GGUF loader ([`gguf.blood`](../marrow/gguf.blood)):** parses GGUF v2 and v3 metadata, tensor tables, and alignment, with F32, IEEE-754 F16, and symmetric block-32 Q8_0 tensors.
- **Tokenizer ([`tokenizer.blood`](../marrow/tokenizer.blood)):** builds the SentencePiece vocabulary from GGUF metadata and implements SPM merge encoding, control/byte-fallback token handling, and lossy UTF-8 decoding.
- **Llama runner ([`llama.blood`](../marrow/llama.blood)):** loads Llama weights, applies RoPE, and runs sequential or batched prefill forward passes with a reusable per-sequence KV cache.
- **Engine ([`engine.blood`](../marrow/engine.blood)):** exposes `bee_engine_load_bytes`, `bee_engine_reply`, `bee_engine_complete`, the bounded LRU KV prefix cache, deterministic greedy and seeded creative sampling (`GenOptions`), and incremental sessions through `bee_engine_start_reply` and `bee_engine_step`.

`engine_tests.blood` verifies **20/20 golden parity** (prompt token IDs and greedy replies for 20 prompts) on both bundled models:

- `BeeLLM-2.0-1M-Mood.gguf` (1.16 MiB)
- `BeeLLM-2.0-12M-Mood.gguf` (12.19 MiB)

#### Stateful Background Worker (`has_jobs: true`)

On Marrow v0.3.9, LLM inference runs completely off-thread in `on_job(kind, input)`:

- Server ticks submit prompts via `Core.job_submit` with `JOB_FLAG_SERIAL | JOB_FLAG_CANCEL_ON_WORLD` and poll completions via `Core.job_poll` + `Core.job_take`.
- Inside `on_job`, `WorkerEngineState` is persisted across jobs via `marrow.job_state_claim<WorkerEngineState>`, keeping the loaded GGUF weights and LRU KV prefix cache hot in worker memory.
- Model weights are streamed directly from the `.clot` VFS inside `on_job` using `Assets.read_asset_range` in 1 MiB chunks (lifting the single-reply asset size ceiling).
- Between decode steps, `on_job` checks `JobCtx.cancelled()` so world unload or shutdown aborts in-flight generation immediately without stalling ticks or frames.
- Live headless `26.4.1` benchmarks complete 12M replies in 1–3 server ticks (50–150 ms) with zero server-tick or frame stalls.

### Mind, Events, and Native Mob Directives

[`mind.blood`](../marrow/mind.blood), [`reply.blood`](../marrow/reply.blood), [`reactions.blood`](../marrow/reactions.blood), and [`directives.blood`](../marrow/directives.blood) mirror the Java behavior policy:

- **Event kinds:** `Hurt`, `HiveBroken`, `HivePlaced`, `HoneyTaken`, `HoneyTakenSmoked`, `FlowerOffered`, `FlowerPlanted`, `FlowerBroken`, `CreatureArrived`, `BeeCrowd`, `BeeMeeting`, `Rain`, `Night`, and `Idle`.
- **Direct vanilla event hooks:**
  - `.CombatDamage` reads `marrow.current_combat_event()` for urgent `Hurt` reactions.
  - `.BlockPlace` and `.BlockBreak` fire directly for vanilla blocks in Marrow v0.3.9 with exact player attribution, detecting hive placements/breaks and flower planting/breaking with zero block-polling.
  - `.BlockInteract` uses `WorldRead.beehive_info(dim, x, y, z)` (`honey_level >= 5` and `is_sedated`), falling back to `WorldRead.block_state_prop` + lit-campfire check below the hive, paired with `marrow.stack_is` / item hashes for `minecraft:glass_bottle` and `minecraft:shears`.
  - Held flowers use `WorldRead.player_selected_slot` + `WorldRead.player_slot_get` with vanilla flower hashes and `marrow.stack_has_tag` (`minecraft:flowers`, `minecraft:small_flowers`, `beeings:flowers`).
  - Direct non-ambient reactions (`FlowerOffered`) supersede pending equal-priority ambient remarks (`BeeMeeting`) so bees immediately notice an offered flower.
- **Native vanilla mob directives (`directives.blood`):**
  - `Follow`, `Hover`, `ReturnToHive`, `Wander`, and `FlyToBlock` steer through Minecraft's real pathfinder via `WorldWrite.entity_move_to`, `WorldWrite.entity_stop_navigation`, and `WorldWrite.entity_look_at`.
  - `ReturnToHive` prefers the bee's own remembered hive from `WorldRead.bee_info(bee).hive_pos` before falling back to scanning nearby hives.
  - `Sting` checks `WorldRead.bee_info(bee).has_stung` and creative/spectator safety, then hands off directly to vanilla anger via `WorldWrite.entity_set_anger(bee, target, ticks)`. Bees that are already angry (tracked locally or via `WorldRead.entity_anger(bee)`) suppress calm/happy replies.
  - `Spin` broadcasts a 12-byte `beeings:spin` S2C packet so clients apply a smooth 480 deg/s cosmetic rotation via `Gpu.entity_pose_offset(bee, POSE_PART_ROOT, ...)` without fighting server physics or AI yaw.
  - `behaviours: false` disables directive behaviors, including cosmetic spins, while keeping speech reactions.

### Multiplayer Sync and Client-Only Fallback

The Marrow build is a `.Both` mod:

- **Server authority:** Server hooks detect events, maintain per-bee/scheduler state, submit off-thread `on_job` inference, and drive native mob directives.
- **S2C/C2S sync:** Server hooks announce Beeings (`beeings:announce`), broadcast speech bubbles (`beeings:bubble`) and cosmetic spins (`beeings:spin`) via `Net.send_tracking`, and answer `beeings:hello` handshakes.
- **Vanilla clients & client-only fallback:** Clients without Beeings can join a Beeings server cleanly; Beeings clients joining a vanilla server automatically fall back to local cosmetic speech bubbles after a short grace period without writing world state.
- **World-switch cleanup:** Client bubbles and spins reset cleanly when `WorldRead.world_identity()` changes `world_epoch` or `dim_epoch`.

### Native World-Space Speech Bubbles

Speech bubbles are rendered in `on_world_render_instanced()` via `marrow.WorldTextBuilder` and `marrow.Gpu.world_text_draw_outlined`, using Minecraft's live `Font` renderer:

- **Live Minecraft Font & Unicode:** Full Unicode, mood glyphs (`♪`, `♥`, `!`, `?`, `z`), and active resource-pack fonts render natively with zero bundled font bitmaps.
- **Styles:**
  - `bubble_style: "outline"` (default): uses Minecraft's real 8-way glow-ink outline (`outline_rgba != 0`, 30% brightness of the mood text color) with `WORLD_TEXT_FLAG_AUTO_LIGHT | WORLD_TEXT_FLAG_MIN_LIGHT` and minimum block light `9` so bubbles stay readable at night.
  - `bubble_style: "plate"`: passes `outline_rgba = 0` with `WORLD_TEXT_FLAG_SHADOW | WORLD_TEXT_FLAG_AUTO_LIGHT` and `#18130E9B` plate background per line.
- **Layout, nametag lift, and stacking:** Lines wrap at 125 px (up to 3 lines with `…` truncation), scale at `0.025` blocks/px, sit `0.15` blocks above the bee's bounding box (`+0.25` blocks extra lift when `WorldRead.entity_custom_name` reports a visible custom name tag), stack along the camera's up vector, and fade smoothly over the last 850 ms.
- **Smooth tracking:** Singleplayer trails server positions by 3 ticks (`1/3` per client tick) to match Minecraft's client entity interpolation, while multiplayer uses direct client positions (`1.0`).
- **F1 screenshots:** Bubbles stay visible when the HUD is hidden unless `hideBubblesWithHud: true` is set (`hud.hidden` read via `Save.cfg_get`).
- **Zero idle allocations:** When no bubbles or spins are active, `on_world_render_instanced()` performs zero heap allocations (guarded by `@budget(max_heap_allocs: 0)`).

## Configuration

Marrow uses the native `marrow.Save` configuration store at `<gameDir>/config/beeings.bcfg`, exposed directly in-game through Marrow's built-in config screen (`pub fn config_schema() -> content.CfgSchema` with `has_config_screen: true`). Keys are scoped with the `beeings.` prefix, loaded before `on_init()`, written atomically with debounced flush, and refreshed live on `on_config_reload` without requiring sensitive `.Files` permissions.

| JSON key | `.bcfg` key | Default | Bounds / options | Effect |
| --- | --- | --- | --- | --- |
| `enabled` | `beeings.enabled` | `true` | `true` / `false` | Enables Beeings on this side |
| `behaviours` | `beeings.behaviours` | `true` | `true` / `false` | Enables server behavior directives, including cosmetic spins |
| `temperament` | `beeings.temperament` | `0.3` | `0.0` to `1.0` | Base chance that a bee lets the model override mood for a soft event, adjusted per bee |
| `radius` | `beeings.radius` | `16.0` | `1.0` to `64.0` | Server event radius in blocks; also client bubble visibility and fallback scheduling radius |
| `cooldownSeconds` | `beeings.cooldown_seconds` | `6.0` | `0.0` to `300.0` | Per-bee interval between reactions to things that happen to it, plus up to 25% jitter |
| `maxQueuedJobs` | `beeings.max_queued_jobs` | `2` | `1` to `16` | Maximum queued inference jobs (legacy JSON alias `maxConcurrent`) |
| `bubbleDurationSeconds` | `beeings.bubble_duration_seconds` | `4.0` | `0.5` to `60.0` | Client bubble lifetime in seconds, including fade |
| `bubbleStyle` | `beeings.bubble_style` | `"outline"` | `"outline"` / `"plate"` | Client bubble look: 8-way outlined text or a dark plate |
| `hideBubblesWithHud` | `beeings.hide_bubbles_with_hud` | `false` | `true` / `false` | Hide bubbles along with the HUD when F1 is pressed |
| `playerRange` | `beeings.player_range` | `24.0` | `4.0` to `128.0` | Bees farther than this from every player stay quiet and cost nothing |
| `ambientCooldownSeconds` | `beeings.ambient_cooldown_seconds` | `25.0` | `0.0` to `3600.0` | Per-bee wait between unprompted remarks, plus up to 50% jitter |
| `maxRepliesPerSecond` | `beeings.max_replies_per_second` | `0` | `0.0` to `200.0` | Server-wide reply budget; `0` picks `6` for `12m` and `20` for `1m`/`stub` |
| `maxBubblesPerPlayer` | `beeings.max_bubbles_per_player` | `3` | `1` to `64` | Bubbles allowed around one player; urgent hurt, hive-broken, and honey-taken reactions always show |
| `moodSpreadChance` | `beeings.mood_spread_chance` | `0.2` | `0.0` to `1.0` | Chance an unprompted remark takes a nearby bee's recent mood (never anger); `0` disables spreading |
| `model` | `beeings.model` | `"12m"` | `"12m"` / `"1m"` / `"stub"` | `"12m"` for `BeeLLM-2.0-12M-Mood`, `"1m"` for `BeeLLM-2.0-1M-Mood`, or `"stub"` for canned replies |

## Build, Test & Package

### Prerequisites

- **Blood 0.0.28** available as `blood` on `PATH` (with Clang 16+ or `BLOOD_CC` wrapper).
- **Marrow v0.3.28** CLI and SDK (`marrow` on `PATH`, or `MARROW_BIN` / `MARROW_SDK`).
- **JDK 25** for running Minecraft 26.4.1 with Marrow.

### Check, Test, Package, and Live Headless E2E

Run from the repository root:

```sh
# 1. Validate DAG, manifest, strict-wiring, sandbox, and Blood compilation.
marrow check marrow --strict-wiring --sandbox --blood

# 2. Run pure unit and SimHost tests inside marrow/.
marrow test marrow

# 3. Build, run all pure + sibling golden-parity (20/20 on 1M & 12M) tests, fuse (--release), and inspect the .clot.
./tools/build-marrow.sh

# 4. Pack registry code + assets layers, round-trip verify registry CI fusion, and emit mods/beeings.json.
./tools/pack-marrow.sh

# 5. Run the live headless Minecraft 26.4.1 E2E verification (captures 4 screenshots under build/smoke/marrow/).
./tools/smoke-marrow.sh
```

`./tools/pack-marrow.sh` stages the bundled BeeLLM weights under Marrow's sanctioned lowercase binary-data path (`assets/beeings/data/beellm-2.0-*-mood.bin`), produces the reproducible `beeings-<ver>.marrow` code archive and hash-named `beeings-assets-<blake3>.zip` layer, round-trip verifies `marrow fuse --compile --release --no-export-content`, and writes a ready-to-submit `build/release/marrow-pack/beeings-registry-entry.json` for [MarrowMC/registry](https://github.com/MarrowMC/registry). Separate GitHub Actions workflows (`.github/workflows/marrow-ci.yml` and `.github/workflows/marrow-release.yml` on `marrow-v*` tags) run the full check, test, fuse, and pack pipeline independently of the Java workflows.

`./tools/smoke-marrow.sh` boots a real headless Minecraft `26.4.1` client via `marrow mc-driver` (with `SDL_VIDEO_DRIVER=offscreen` and `ALSOFT_DRIVERS=null`), spawns bees in a superflat test arena, verifies real 12M `on_job` inference logs (`CreatureArrived`, `FlowerOffered`, `Hurt`) with zero warnings/traps, and verifies rendered bubble pixels across four captured PNGs (`01_bees_ambient.png`, `02_flower_offered.png`, `03_f1_bubbles_visible.png`, `04_angry_reaction.png`).

### Development Loop

```sh
marrow dev beeings --game-dir /path/to/minecraft-26.4.1-game-dir
```

## Installing on Minecraft 26.4.1 (PrismLauncher + Marrow)

Marrow runs on unmodified vanilla Minecraft 26.4.1 with JDK 25 and does not use Fabric, NeoForge, Forge, or Mixin. Always keep `marrow-agent-core.jar`, `marrow-bridge-core.jar`, `libmarrow.so`, and the fused `.clot` from the same Marrow release (`v0.3.28`).

### Client (PrismLauncher)

```sh
marrow install --prism 26.4.1 --create
marrow install --prism /path/to/prism-instance --mc 26.4.1 \
  --clot /path/to/beeings-marrow-0.1.1+26.4.1.clot
```

### Dedicated Server

```sh
java -Xss8m --enable-native-access=ALL-UNNAMED \
  -javaagent:marrow-agent-core.jar \
  -Dmarrow.server=true -Dmarrow.mc=26.4.1 \
  -Dmarrow.dll=libmarrow.so \
  -Dmarrow.clot=beeings-marrow-0.1.1+26.4.1.clot \
  -jar server.jar nogui
```

Use `-Dmarrow.dll=marrow.dll` on Windows or `-Dmarrow.dll=libmarrow.dylib` on macOS, and add `-Dmarrow.gamedir=<dir>` if the server game directory differs from the working directory.

## Remaining Marrow v0.3.9 Notes

All six upstream primitives tracked in [MarrowMC/marrow#592](https://github.com/MarrowMC/marrow/issues/592) shipped in Marrow v0.3.8 and are active in Beeings (with v0.3.9 fixing the dedicated-server `Tags not bound` startup crash and flushing mod saves on signal shutdown):

1. `Gpu.world_text_draw_outlined` (live Minecraft `Font`, 8-way outline & plate styles, `AUTO_LIGHT` + `MIN_LIGHT`, zero bundled fonts)
2. `Gpu.entity_pose_offset(POSE_PART_ROOT)` (smooth client-side cosmetic bee spins)
3. Domain-scoped state handles (`STATE_DOMAIN_SERVER` / `STATE_DOMAIN_CLIENT`)
4. Stateful `on_job` background worker (`job_state_claim`, `Assets.read_asset_range`, `JobCtx.cancelled()`)
5. Direct vanilla `HOOK_BLOCK_PLACE` / `HOOK_BLOCK_BREAK` + `WorldRead.beehive_info` + `WorldRead.block_state_prop`
6. Native vanilla mob navigation (`entity_move_to`, `entity_stop_navigation`, `entity_look_at`), `bee_info`, `entity_anger` / `entity_set_anger`, `entity_display_name`, `entity_custom_name`, `marrow.player_entity`, `marrow.stack_is`, and `marrow.stack_has_tag`

Minor differences from the mixin editions:

- **Native `.bcfg` config screen:** Both clients and dedicated servers use `config/beeings.bcfg` via `marrow.Save` and Marrow's native `config_schema()` UI (`has_config_screen: true`), requiring no `.Files` filesystem capability.
- **Singleplayer bubble follow:** In singleplayer, mirrored entity positions update from server ticks, so bubbles smooth-follow at 1/3 per client tick to match Minecraft's client entity interpolation.

## Credits & Licensing

- **Beeings** is licensed under the **MIT License** (see [`LICENSE`](../LICENSE)).
- Mod icon artwork by **NyakoHeart** ([`marrow/assets/beeings/icon.png`](../marrow/assets/beeings/icon.png)).
- The bundled **BeeLLM** mood models (`BeeLLM-2.0-12M-Mood.gguf` and `BeeLLM-2.0-1M-Mood.gguf`) are created by **schizophyllume** ([Hugging Face](https://huggingface.co/schizophyllume/BeeLLM)), quantized to symmetric block-32 `Q8_0` with F32 norms via `tools/quantize_q8.py`, and distributed under the **Apache License 2.0** (see `src/main/resources/beeings/models/BeeLLM-LICENSE.txt` and `src/main/resources/beeings/models/NOTICE.txt`).
