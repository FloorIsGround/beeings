# Beeings for Marrow (Blood / `.clot`)

Beeings ships a native **Marrow** port for **Minecraft 26.4.1**, written in **Blood 0.0.22** against the **Marrow v0.3.6** SDK. The port lives in [`marrow/`](../marrow) and is packaged as one immutable, BLAKE3-verified `.clot` image: `build/release/beeings-marrow-0.1.0+26.4.1.clot`.

It keeps the same player-facing behavior as the Fabric, NeoForge, and Forge editions. Bees have moods and react to damage, hive and flower events, honey harvests, offered flowers, nearby creatures and bees, rain, night, and idle moments with mood-tinted speech bubbles. The bundled BeeLLM models run in-process in pure Blood, with no external server, API keys, or separate model downloads.

## At a Glance

| Item | Value |
| --- | --- |
| Target Minecraft | `26.4.1` |
| Marrow SDK | `v0.3.6` |
| Blood language | `0.0.22` |
| Runtime | JDK 25 (Marrow FFM host) |
| Mod id / namespace | `beeings` |
| Side | `.Both` |
| Mod version | `0.1.0` (`beeings-marrow-0.1.0+26.4.1.clot`) |
| Release artifact | `build/release/beeings-marrow-0.1.0+26.4.1.clot` |
| Native config | `config/beeings.bcfg` (`marrow.Save`) |
| Client JSON compatibility | `config/beeings/beeings.json` (`marrow.Files`) |
| Bundled models | `BeeLLM-2.0-1M-Mood.gguf` (1.16 MiB), `BeeLLM-2.0-12M-Mood.gguf` (12.19 MiB) |

## Architecture

### Source Layout

| Path | Role |
| --- | --- |
| [`marrow/package.blood`](../marrow/package.blood) | Blood package descriptor with `caps: []` (zero OS/FFI in mod code) and `unloaded: ["marrow.blood"]` |
| [`marrow/marrow.blood`](../marrow/marrow.blood) | Declarative Marrow `Mod { ... }` manifest with explicit engine capabilities and hooks |
| [`marrow/lib.blood`](../marrow/lib.blood) | Mod entrypoint and hook integration for resident state, assets, server/client ticks, and config |
| [`marrow/net.blood`](../marrow/net.blood) | Wire codecs and `marrow.Net` channel helpers for `beeings:announce`, `beeings:bubble`, and `beeings:hello` |
| [`marrow/directives.blood`](../marrow/directives.blood) | Active per-bee directive tracking and server-tick velocity, pose, and sting steering |
| [`marrow/bubbles.blood`](../marrow/bubbles.blood) | Client speech bubble lifecycle, GPU resources, billboard math, light tint, and world rendering |
| [`marrow/font.blood`](../marrow/font.blood) | Pixel font (ASCII, `♪`, `♥`, `…`), line wrapping, and the `outline`/`plate` text rasterizer |
| [`marrow/gguf.blood`](../marrow/gguf.blood) | Streaming GGUF v2/v3 reader with F32, F16, and block-32 Q8_0 tensors |
| [`marrow/tokenizer.blood`](../marrow/tokenizer.blood) | SentencePiece/SPM vocabulary, merge encoding, and decoding |
| [`marrow/llama.blood`](../marrow/llama.blood) | Llama model loading, RoPE, KV cache, sequential and batched prefill forward passes |
| [`marrow/engine.blood`](../marrow/engine.blood) | `BeeEngine`, sampling options, prefix cache, synchronous replies, and tick-sliced incremental sessions |
| [`marrow/config.blood`](../marrow/config.blood) | `BeeingsConfig`, defaults, bounds clamping, legacy JSON parser, and `marrow.Save` `.bcfg` load/save |
| [`marrow/reply.blood`](../marrow/reply.blood) | `Mood`, `Intensity`, `BeeReply`, tag parsing, wire codes, colors, and prefill text |
| [`marrow/mind.blood`](../marrow/mind.blood) | Event kinds, action lexicon, temperament bias, event policy, and directive resolution |
| [`marrow/prompts.blood`](../marrow/prompts.blood) | Server event prompts, client-fallback prompt, and canned `stub` brain replies |
| [`marrow/scheduler.blood`](../marrow/scheduler.blood) | Spatial grid, per-bee cooldowns, bounded reaction queue, rate budget, mood spreading, and bubble budget |
| [`marrow/engine_tests.blood`](../marrow/engine_tests.blood) | Engine unit tests and 20-prompt golden-parity tests for both bundled models |
| [`marrow/mind_tests.blood`](../marrow/mind_tests.blood) | Config, reply, mind, prompt, spatial grid, and scheduler tests |
| [`marrow/mod_tests.blood`](../marrow/mod_tests.blood) | End-to-end `marrow.SimHost` integration, steering, networking, bubble rendering, and `@budget` tests |
| [`marrow/bubble_tests.blood`](../marrow/bubble_tests.blood) | Palette, font, wrapping, rasterizer, billboard math, and light tint tests |
| [`marrow/assets/beeings/icon.png`](../marrow/assets/beeings/icon.png) | Mod icon packed into the `.clot` asset VFS |

The bundled model files under `src/main/resources/beeings/models/` are staged into the `.clot` asset VFS under `assets/beeings/` during packaging, together with `icon.png`.

### Zero-OS Blood Package and Explicit Marrow Capabilities

`marrow/package.blood` keeps Blood's compile-time OS/FFI firewall closed:

```blood
Package {
    name: "beeings"
    caps: []
    test_caps: [.Fs, .Env]
    unloaded: ["marrow.blood"]
    deps: [
        Dep { name: "marrow", caps: [] },
        Dep { name: "prim", caps: [] },
        Dep { name: "math", caps: [] },
        Dep { name: "ai", caps: [] },
        Dep { name: "resource", caps: [] },
    ]
}
```

- `caps: []` means the mod itself has zero OS syscall or FFI access. All filesystem and network behavior goes through the Marrow host.
- `test_caps: [.Fs, .Env]` is used only by the `blood test` harness so the golden-parity tests can read repository models and golden TSV files.
- `unloaded: ["marrow.blood"]` excludes the declarative manifest from Blood compilation.

Runtime privileges are separate, explicit engine capabilities declared in `marrow/marrow.blood`: a standalone `.Both` mod for `mc: ["26.4.1"]` with `sdk: "^0.3.1"`, `deps: []`, and `caps: [.Assets, .Net, .Render, .Save, .WorldRead, .WorldWrite, .Files]`.

| Capability | Service | Use in Beeings |
| --- | --- | --- |
| `.Assets` | `marrow.Assets` | Read the packed BeeLLM models and icon from the `.clot` asset VFS |
| `.Net` | `marrow.Net` | Sync server-authoritative reactions and bubble events to clients (`.NetS2c`/`.NetC2s`) |
| `.Render` | `marrow.Gpu` | Read `Gpu.camera_pose()`, upload bubble textures and quads, and draw them in the world |
| `.Save` | `marrow.Save` | Persist and load native configuration in `config/beeings.bcfg` |
| `.WorldRead` | `marrow.WorldRead` | Query nearby bees/entities, block states, block change rings, weather/time, and raycasts |
| `.WorldWrite` | `marrow.WorldWrite` | Server-side bee steering (`entity_set_velocity`, `entity_set_pose`) and damage outcomes |
| `.Files` | `marrow.Files` | Read client-side legacy `config/beeings/beeings.json` compatibility file |

Marrow scopes these capabilities by side. `.Files` and `.Render` are client-only services, `.WorldWrite` is server-only, and `.Assets`, `.Net`, `.Save`, and `.WorldRead` are common. The `.Both` manifest therefore lets server hooks own reactions, inference, and steering while client hooks own bubbles and local fallback generation.

### Pure-Blood Inference Engine

The inference stack is implemented entirely in Blood with no JVM classes or external runtime dependencies:

- **GGUF loader ([`gguf.blood`](../marrow/gguf.blood)):** parses GGUF v2 and v3 metadata, tensor tables, and alignment, with F32, IEEE-754 F16, and symmetric block-32 Q8_0 tensors. Q8_0 block scales are decoded to F32 and the dequantized matrix path is tested against F32 reference math.
- **Tokenizer ([`tokenizer.blood`](../marrow/tokenizer.blood)):** builds the SentencePiece vocabulary from GGUF metadata and implements SPM merge encoding, control/byte-fallback token handling, and lossy UTF-8 decoding.
- **Llama runner ([`llama.blood`](../marrow/llama.blood)):** loads Llama weights, applies RoPE, and runs sequential or batched prefill forward passes with a reusable per-sequence KV cache. Batched prefill is bit-exact with sequential forward calls.
- **Engine ([`engine.blood`](../marrow/engine.blood)):** exposes `bee_engine_load_bytes`, `bee_engine_reply`, `bee_engine_complete`, the bounded LRU KV prefix cache, deterministic greedy and seeded creative sampling (`GenOptions`), and incremental sessions through `bee_engine_start_reply` and `bee_engine_step`.

`engine_tests.blood` verifies **20/20 golden parity** (prompt token IDs and greedy replies for 20 prompts) on both bundled models:

- `BeeLLM-2.0-1M-Mood.gguf` (1.16 MiB)
- `BeeLLM-2.0-12M-Mood.gguf` (12.19 MiB)

Both models are loaded at runtime with `marrow.Assets.read_asset` using the `xxh64(full_asset_path, 0)` hash of the packed `assets/beeings/...` path. Both fit below the Marrow v0.3.6 single-asset reply cap of 16,777,204 bytes.

Generation defaults in `gen_options_default` match the Java `BeeEngine` constants (up to 48 tokens, temperature `0.7`, top-k `40`, top-p `0.9`, repeat penalty `1.15`), while live reaction generation in `lib.blood` uses compact 32-token sampling (`temperature: 0.8`, `top_k: 40`, `top_p: 0.95`) for snappy speech bubbles; greedy decoding uses temperature `0.0`, no top-k/top-p filtering, and no repeat penalty. A reply can be prefilled with a mood tag such as `[angry:high]` so the model continues inside that mood.

#### Tick-Sliced Incremental Decoding

Full replies never run to completion inside one Minecraft tick. The integration starts a session with `bee_engine_start_reply(eng, prompt, prefill, opts)` and advances it in `on_client_tick` or `on_server_tick` using `bee_engine_step(eng, sess, max_steps)`:

- `GenStep.InProgress { generated_tokens }` means the prompt prefill or decode loop is still running.
- `GenStep.Finished { text }` carries the final reply when EOS or `max_tokens` is reached.

The tick loop bounds work per tick with a wall-clock budget from `Core.wall_time_ns()`, so vanilla ticks and frames are not stalled by prefill or token decoding. The bounded LRU prefix cache (up to 32 entries, up to 64 prompt tokens per entry, and an 8 MiB byte budget) avoids recomputing shared chat prompt prefixes.

### Mind, Events, and Actions

[`mind.blood`](../marrow/mind.blood) and [`reply.blood`](../marrow/reply.blood) mirror the Java behavior policy:

- Event kinds: `Hurt`, `HiveBroken`, `HivePlaced`, `HoneyTaken`, `HoneyTakenSmoked`, `FlowerOffered`, `FlowerPlanted`, `FlowerBroken`, `CreatureArrived`, `BeeCrowd`, `BeeMeeting`, `Rain`, `Night`, and `Idle`.
- Moods: `Neutral`, `Happy`, `Loving`, `Playful`, `Sleepy`, `Curious`, `Confused`, `Scared`, `Sad`, and `Angry`, each with `Low`, `Medium`, or `High` intensity, wire codes, RGB/RGBA colors, and darker outline colors.
- Temperament: `bee_personality_bias(bee_id)` and `mind_decide(...)` decide when the model can override the mood for a soft event, using the configured `temperament` base chance.
- Safety: hard events and soft events are classified separately. Passive arrivals and flower interactions never resolve to a sting action; `event_allows_sting(kind)` gates hostile actions.
- Action lexicon: `mind_resolve_directive(kind, reply, behaviours_enabled)` scans the reply for action phrases (including fuzzy matching of nearby block names) and returns a `BeeDirectiveSpec` with `ActionKind`: `None`, `Sting`, `Flee`, `Follow`, `Hover`, `ReturnToHive`, `Wander`, `Spin`, or `FlyToBlock`.

In the Marrow port, event sources are server-authoritative:

- **Damage:** `.CombatDamage` reads the combat event through `marrow.current_combat_event()` and enqueues urgent `Hurt` reactions for damaged bees and nearby bees.
- **Vanilla right-click interactions:** `.BlockInteract` fires for vanilla blocks. Hive and nest honey harvest attempts (glass bottle or shears) are detected from `WorldRead.get_block` plus `WorldRead.block_state_name(...)` (`honey_level=5`) with a 5-block vertical lit-campfire check below the hive, and flower offering/interaction is detected from block states and held items read through `WorldRead.player_slot_get(...)` with `Data.tag_has(...)` and canonical item hashes.
- **Observed block changes:** Because vanilla block place and break are not hooked, the server drains the 4,096-entry `WorldRead.block_changes(after_seq, mut out)` ring (`BlockChange { seq, dim, x, y, z, state }`) against a bounded tracked-block table seeded by observed placements and `.BlockInteract` events. This detects hive and flower placements and breaks of tracked blocks.
- **Weather, time, and actors:** `WorldRead.world_info(dim)` provides `day_time`, `rain`, and `thunder` tracked per dimension; nearby bees, creatures, crowds, and meetings come from `WorldRead.entity_query_box(...)` and `WorldRead.entity_get(...)`, matching bee type hashes against `minecraft:bee`.

Directive application is also server-side, in `on_server_tick`:

- Steering actions (`Follow`, `Hover`, `ReturnToHive`, `Wander`, `Spin`, `FlyToBlock`, `Flee`) compute a desired motion and call `WorldWrite.entity_set_velocity(...)` each tick, with `WorldWrite.entity_set_pose(...)` for spin and facing updates. Vanilla physics still applies drag, gravity, and collisions.
- `Sting` steers toward the target and applies sting damage once on contact via `WorldWrite.apply_damage(...)` (`minecraft:sting`) only when permitted by `event_allows_sting(kind)` (`Hurt`, `HiveBroken`, `HoneyTaken`); passive events never trigger it.
- `behaviours: false` disables directive behaviors, including cosmetic spins, while keeping speech reactions.

### Scheduler, Pacing, and Mood Spread

[`scheduler.blood`](../marrow/scheduler.blood) provides the same pacing model as the Java editions:

- `SpatialGrid` indexes bees/candidates by cell size and dimension, supporting radius queries with optional exclusions.
- `BeeScheduler` tracks per-bee cooldowns with jitter (`cooldown_seconds`, `ambient_cooldown_seconds`), urgent versus ambient priority, and a bounded queue (`max_queued_jobs`).
- `scheduler_enqueue` enforces the queue cap; `scheduler_pop_ready` releases reactions when their cooldown and the server-wide reply budget allow. `config_effective_rate(cfg)` computes the budget: `max_replies_per_second` when non-zero, otherwise `6` for `12m` or `20` for `1m` and `stub`.
- `scheduler_record_reaction` enforces per-bee cooldowns and records jitter; `scheduler_can_react` checks readiness.
- Mood spreading is handled by `scheduler_record_mood(...)` and `scheduler_sample_spread_mood(...)`: an unprompted ambient remark can adopt a nearby bee's recent mood (within 4 blocks in the same dimension, never anger) with probability `mood_spread_chance`.
- Client bubble budgets are enforced in [`bubbles.blood`](../marrow/bubbles.blood) (`bubbles_add`, capped by `max_bubbles_per_player` with urgent priority and a bounded hard cap), while `scheduler_can_show_bubble` / `scheduler_record_bubble` provide matching server-side spatial budget helpers.
- A bee farther than `player_range` blocks from every player stays quiet and costs nothing.

`QueuedReaction` stores the bee id, dimension, position, actor id, event kind, prompt, prefill, urgency flag, and enqueue tick so results are applied only after revalidating the entity on the server.

### Multiplayer Sync and Client-Only Fallback

The Marrow build is a `.Both` mod:

- **Server authority:** Server hooks detect events, maintain per-bee/scheduler state, run tick-sliced inference, and apply steering. Clients do not choose reactions, cooldowns, or world changes.
- **S2C sync:** Server hooks announce Beeings (`beeings:announce`) via `Net.send_player` and broadcast speech bubbles (`beeings:bubble`) via `Net.send_tracking`, with bounds-checked binary codecs in [`net.blood`](../marrow/net.blood).
- **C2S sync:** Clients send a single `beeings:hello` handshake packet via `Net.send_server(...)` on join so the server can respond with its current enabled state.
- **Vanilla clients:** Clients without Beeings can still join a Beeings server and simply see no bubbles; the `.Both` mod runs server-side regardless of client mods.
- **Client-only fallback on vanilla servers:** When a Beeings client joins a vanilla server (or a server with Beeings disabled), no enabled `beeings:announce` arrives. After a short grace period the client automatically switches to local cosmetic bubble generation around nearby bees using the bundled model, `prompt_client_fallback(...)`, and the normal bubble rendering, without steering or world writes.

### World-Space Speech Bubbles

Speech bubbles are textured quads in the world, drawn from `on_world_render_instanced()` (the `.WorldRenderInstanced` hook) through `marrow.Gpu`. They use the same size, palette, outline, wrapping, and position as `BeeBubble.java`.

- **Text:** Marrow v0.3.6 has no world text, so [`font.blood`](../marrow/font.blood) draws each bubble into an RGBA8 texture with its own 8 px pixel font. It covers ASCII `0x20` to `0x7E`, `♪`, `♥`, and `…`. Lines break at 125 px, a bubble has at most 3 lines, and cut text ends in `…`.
- **Styles:** `bubble_style: "outline"` paints the 8 neighbors of every glyph pixel in the text color at 30% brightness. `bubble_style: "plate"` fills a `#18130E` rectangle at alpha 155 behind the text.
- **Colors:** `mood_rgba` and `mood_outline_rgba` return `0xRRGGBBAA`. Only `Intensity.High` uses the saturated palette.
- **Quad:** One font pixel is 0.025 blocks, so the quad measures `0.025 * tex_w` by `0.025 * tex_h`. Its rotation `Ry(180 - yaw) * Rx(-pitch)` maps `+X` to screen right, `+Y` to screen up, and `+Z` to the camera. The quad has both windings because the pipeline culls back faces.
- **Position:** The bottom edge sits 0.15 blocks above the bee's bounding box (0.6 blocks high if the host reports none), and the text grows along the camera's up axis. Bubbles follow their bee once per client tick and interpolate between ticks. In singleplayer the host reports server positions, so bubbles trail them by about 3 ticks, like the vanilla client entity.
- **Occlusion and order:** Quads are depth tested, so terrain hides them. They blend and write no depth, so they are drawn far to near.
- **Light:** v0.3.6 ignores per-instance light, so the mod computes the vanilla lightmap color from block light, sky light, time, and weather, and multiplies it into the tint. The outline style uses at least block light 9, as in Java. The brightness video setting, night vision, darkness, and torch flicker have no effect on bubbles.
- **Fade:** The last 850 ms fade through the tint's alpha. The texture is not uploaded again.
- **GPU resources:** Each bubble uploads its mesh and texture once, and a new texture only when `bubble_style` changes. Expiry, eviction, and shutdown free both. World load hides all bubbles at once and leaves the freeing to the next client tick, because v0.3.6 gives `.WorldLoad` no `marrow.Gpu` access. With no active bubbles the hook allocates nothing (verified with `@budget(max_heap_allocs: 0)`).
- **F1:** The world hook also runs while the HUD is hidden, so bubbles stay visible for screenshots by default. With `hideBubblesWithHud: true` the mod reads the host's `hud.hidden` key and draws nothing while it is set.

Known differences from the Java editions:

- The plate is one rectangle around all lines with a 2 px margin. Java draws one plate per line.
- Centered lines can sit half a font pixel off, because the texture has whole pixels only.
- Characters outside the font show the missing glyph box. The bundled models only write ASCII.
- Java moves a bubble up when the bee shows a name tag. `EntityInfo` does not expose names, so the port does not.

## Configuration

Marrow uses the native `marrow.Save` configuration store at `<gameDir>/config/beeings.bcfg`. Keys are scoped with the `beeings.` prefix, loaded before `on_init()`, written atomically with debounced flush, and bounded to 64 KiB per value and 1,024 entries. `on_config_reload` re-reads settings.

For compatibility with the Java editions, the client can also read a legacy `<gameDir>/config/beeings/beeings.json` through `marrow.Files`. `marrow.Files` is client-only and read-only, rooted at `<gameDir>/config/beeings/`, limited to 1 MiB per file and 1,024 directory entries, and never follows symlinks. The JSON parser accepts the Java camelCase keys (including the legacy `maxConcurrent` alias for `maxQueuedJobs`) and applies the same defaults and bounds clamping.

| JSON key | `.bcfg` key | Default | Bounds / options | Effect |
| --- | --- | --- | --- | --- |
| `enabled` | `beeings.enabled` | `true` | `true` / `false` | Enables Beeings on this side |
| `behaviours` | `beeings.behaviours` | `true` | `true` / `false` | Enables server behavior directives, including cosmetic spins |
| `temperament` | `beeings.temperament` | `0.3` | `0.0` to `1.0` | Base chance that a bee lets the model override mood for a soft event, adjusted per bee |
| `radius` | `beeings.radius` | `16.0` | `1.0` to `64.0` | Server event radius in blocks; also client bubble visibility and fallback scheduling radius |
| `cooldownSeconds` | `beeings.cooldown_seconds` | `6.0` | `0.0` to `300.0` | Per-bee interval between reactions to things that happen to it, plus up to 25% jitter |
| `maxQueuedJobs` | `beeings.max_queued_jobs` | `2` | `1` to `16` | Maximum queued reactions (legacy JSON alias `maxConcurrent`); in Marrow v0.3.6 this bounds the in-process reaction queue |
| `bubbleDurationSeconds` | `beeings.bubble_duration_seconds` | `4.0` | `0.5` to `60.0` | Client bubble lifetime in seconds, including fade |
| `bubbleStyle` | `beeings.bubble_style` | `"outline"` | `"outline"` / `"plate"` | Client bubble look: outlined text or a dark plate |
| `hideBubblesWithHud` | `beeings.hide_bubbles_with_hud` | `false` | `true` / `false` | Hide bubbles along with the HUD when F1 is pressed |
| `playerRange` | `beeings.player_range` | `24.0` | `4.0` to `128.0` | Bees farther than this from every player stay quiet and cost nothing |
| `ambientCooldownSeconds` | `beeings.ambient_cooldown_seconds` | `25.0` | `0.0` to `3600.0` | Per-bee wait between unprompted remarks, plus up to 50% jitter |
| `maxRepliesPerSecond` | `beeings.max_replies_per_second` | `0` | `0.0` to `200.0` | Server-wide reply budget; `0` picks `6` for `12m` and `20` for `1m`/`stub` |
| `maxBubblesPerPlayer` | `beeings.max_bubbles_per_player` | `3` | `1` to `64` | Bubbles allowed around one player; urgent hurt, hive-broken, and honey-taken reactions always show |
| `moodSpreadChance` | `beeings.mood_spread_chance` | `0.2` | `0.0` to `1.0` | Chance an unprompted remark takes a nearby bee's recent mood (never anger); `0` disables spreading |
| `model` | `beeings.model` | `"12m"` | `"12m"` / `"1m"` / `"stub"` | `"12m"` for `BeeLLM-2.0-12M-Mood`, `"1m"` for `BeeLLM-2.0-1M-Mood`, or `"stub"` for canned replies |

Non-finite, malformed, or out-of-range values fall back to defaults or clamp to the listed bounds.

## Build, Test & Package

### Prerequisites

- **Blood 0.0.22** available as `blood` on `PATH` (or from `.toolchain/blood/bin/blood` with `BLOOD_STD_STORE` pointing at the unpacked toolchain's `share/blood/std-store`).
- **Marrow v0.3.6** CLI and SDK (`marrow` on `PATH`); run `marrow sdk install` once if building out-of-tree, or pass `--sdk <dir>` / set `MARROW_SDK`.
- **JDK 25** for running Minecraft 26.4.1 with Marrow and for the Marrow runtime.

### Check, Test, and Package

Run from the repository root:

```sh
# 1. Validate the Blood package DAG, manifest, capability declarations, and hook wiring.
marrow check marrow

# 2. Run the pure-Blood SimHost unit tests and golden-parity engine tests.
export BEEINGS_REPO_ROOT="$PWD"
marrow test marrow

# 3. Build and fuse the release .clot package.
./tools/build-marrow.sh

# 4. Verify the BLAKE3 digest, metadata, sections, and embedded mods.
marrow inspect build/release/beeings-marrow-0.1.0+26.4.1.clot
```

- `marrow check marrow` validates the package DAG, manifest schema, capability set, and hooks against the `26.4.1` target, and warns about hooks that are not wired on that target.
- `marrow test marrow` stages the SDK closure in an isolated temporary workspace, uses a private temporary `--db`, and runs the in-memory `marrow.SimHost` tests. `BEEINGS_REPO_ROOT` lets the engine tests read `src/main/resources/beeings/models/*.gguf` and `src/test/resources/golden/*.tsv` from the repository. The suite covers F16/Q8_0 math, synthetic GGUF parsing, 20/20 golden parity on both bundled models, prefix-cache and incremental step equivalence, sampler behavior, reply parsing, config default/clamping/JSON/`Save` roundtrips, mind event classification and directives, action lexicon parsing, prompts and stub replies, spatial grid, scheduler cooldowns/queue/rate/mood spread/bubble budgets, the bubble font, rasterizer, billboard math, and light tint, and full `SimHost` end-to-end hook/UI/networking/steering tests.
- `./tools/build-marrow.sh` runs the release build and `.clot` fusion pipeline, staging the bundled model assets and icon, and writes `build/release/beeings-marrow-0.1.0+26.4.1.clot`. The `.clot` is a single immutable, BLAKE3-256-verified 16-slot Clot image (`CLOTIMG1` header with `MMET` metadata, compiled native mod payload, manifests, and `SECT_ASSET_VFS` assets).
- `marrow inspect ...` maps the `.clot`, verifies its digest, and prints metadata (`mc`, `marrow_version`, `bmod_abi`, `sdk_schema_hash`), sections (including `ASSET_VFS`), and mods. Add `--json` for machine-readable output.

### Development Loop

```sh
marrow dev beeings --game-dir /path/to/minecraft-26.4.1-game-dir
```

`marrow dev` watches `marrow/` and its assets, rebuilds on save, and reloads the mod in the running Marrow game. Use `--poll` if native file events are unavailable, or `--once` for a single rebuild. The dev loop requires a running `--agent` game instance.

### Assets and `.clot` Packaging Notes

- Every file under `marrow/assets/<namespace>/...` is packed into `SECT_ASSET_VFS` as raw bytes (no extension whitelist), preserving the `assets/<namespace>/...` path. `marrow/assets/beeings/icon.png` becomes `assets/beeings/icon.png` and is also served to Minecraft's resource manager; it is 146,267 bytes (~142.8 KiB), well under the 4 MiB lazy UI sprite limit.
- The two BeeLLM models are staged under `assets/beeings/models/` and read with `marrow.Assets.read_asset`. The v0.3.6 single-asset reply cap is 16,777,204 bytes; the bundled models are 1,213,472 bytes (1.16 MiB) and 12,779,360 bytes (12.19 MiB).
- `marrow.Assets.read_asset` has no offset/streaming variant in v0.3.6, so any model larger than 16,777,204 bytes cannot be fully loaded without a core SDK change.

## Installing on Minecraft 26.4.1 (PrismLauncher + Marrow)

Marrow runs on unmodified vanilla Minecraft 26.4.1 with JDK 25 and does not use Fabric, NeoForge, Forge, or Mixin. Install the Marrow v0.3.6 CLI and runtime first (`marrow doctor` verifies `blood`, JDK 25, and host artifacts).

### Client (PrismLauncher)

1. Create a vanilla Minecraft 26.4.1 PrismLauncher instance (or use an existing vanilla one):

   ```sh
   marrow install --prism 26.4.1 --create
   ```

2. Attach Marrow and the prebuilt Beeings `.clot` to the instance:

   ```sh
   marrow install --prism /path/to/prism-instance --mc 26.4.1 \
     --clot /path/to/beeings-marrow-0.1.0+26.4.1.clot
   ```

   `marrow install --prism` stages Marrow's agent and runtime under `<gameDir>/marrow/` and adds the single `-javaagent:` and `-Dmarrow.clot=` launch properties to the instance's PrismLauncher patch. Add `--dry-run` to preview the changes. `--clot` accepts multiple `.clot` paths separated by `:` on Linux/macOS or `;` on Windows if you combine Beeings with other Marrow mods. To build and pack from a source directory instead, use `--build-pack <mods-dir>`.

3. Launch the instance with JDK 25 from PrismLauncher. On first launch Beeings writes its defaults to `<gameDir>/config/beeings.bcfg`. If you keep a legacy `config/beeings/beeings.json`, the client reads it through `marrow.Files`.

### Dedicated Server

Run the vanilla 26.4.1 server with the Marrow agent and the Beeings `.clot`:

```sh
java -Xss8m --enable-native-access=ALL-UNNAMED \
  -javaagent:marrow-agent-core.jar \
  -Dmarrow.server=true -Dmarrow.mc=26.4.1 \
  -Dmarrow.dll=libmarrow.so \
  -Dmarrow.clot=beeings-marrow-0.1.0+26.4.1.clot \
  -jar server.jar nogui
```

Use `-Dmarrow.dll=marrow.dll` on Windows or `-Dmarrow.dll=libmarrow.dylib` on macOS, and add `-Dmarrow.gamedir=<dir>` if the server game directory differs from the working directory. Install Beeings on the server for shared reactions, moods, and steering; install it on clients that should display speech bubbles. Vanilla clients can still join a Beeings server, and Beeings clients on vanilla servers fall back to local cosmetic bubbles automatically.

## Marrow v0.3.6 SDK Boundaries

Marrow v0.3.6 is a capability-split native SDK with an explicit surface. Some hooks and data available to mixin-based Fabric, NeoForge, and Forge mods are not exposed in v0.3.6. The port works within the supported SDK surface and documents the differences here rather than faking behavior.

### 1. No Vanilla Mob AI Goal Injection or Bee-Internal State Access

- `WorldRead.entity_get(...)` exposes `EntityInfo` with `type_hash`, `dim`, `flags`, `pos`, `vel`, bounding box, `yaw`, `pitch`, and `health`, plus item/uuid/name helpers. There is no entity NBT/component access and no per-entity tick callback or AI goal/task API for vanilla mobs.
- Vanilla bee anger (`remainingAnger`), hive binding, nectar (`hasNectar`), flower memory, and sting cooldown are not exposed in v0.3.6.
- **Port behavior:** A server tick loop queries nearby bees with `WorldRead.entity_query_box(...)` and `WorldRead.entity_get(...)` (matching the `minecraft:bee` type hash), computes steering, and applies it with `WorldWrite.entity_set_velocity(...)` every tick plus `WorldWrite.entity_set_pose(...)` for spin and facing updates. Combat hurt detection uses `.CombatDamage` (`marrow.current_combat_event()`), and sting actions apply damage via `WorldWrite.apply_damage(...)` (`minecraft:sting`) when permitted by the safety policy. Vanilla anger is not modified, so unlike the mixin editions, damage and hive disturbances do not directly raise vanilla bee anger; they produce Beeings reactions, steering directives, and damage-policy effects through supported APIs.

### 2. No Vanilla Block-Break or Block-Place Hooks

- `.BlockPlace` and `.BlockBreak` fire only for Marrow mod-owned blocks; vanilla block break and place are not dispatched. `.BlockInteract` does fire for vanilla blocks.
- **Port behavior:** Vanilla right-click events (honey bottle/shears on nests and hives, campfire interactions, flower placement/offering) are detected in `on_block_interact()` using block state names, block state IDs, held item stacks, and sneaking/hand flags. Post-interaction state changes and vanilla flower/hive breaks are observed on the next `ServerTick` with `WorldRead.get_block(...)` comparisons and the `WorldRead.block_changes(after_seq, ...)` 4,096-entry ring. The ring is sequence-aware: a gap in `seq` signals missed changes.

### 3. No World Text or Per-Instance Light in v0.3.6

- `marrow.Ui` text is 2D only, and `Gpu` draws meshes without a text helper. The v0.3.6 runtime also ignores `MeshInstance.light_mat`.
- **Port behavior:** Speech bubbles are textured quads with text from the mod's own font, and world light goes into the instance tint. See [World-Space Speech Bubbles](#world-space-speech-bubbles).

### 4. No Background Job Pool for Stateful Inference in v0.3.6

- Marrow job workers (when `has_jobs` is enabled) run pure, stateless `input -> output` callbacks with all SDK services denied, no persistent worker state, and 16 MiB input/output caps. They cannot hold a loaded model, call `marrow.Assets`/`Save`/`Net`, or stream tokens incrementally.
- **Port behavior:** The model and generation session live in mod state, and decoding is **tick-sliced** through `bee_engine_start_reply` and `bee_engine_step` within a per-tick wall-clock budget measured with `Core.wall_time_ns()`. Minecraft ticks never block for a full LLM completion. `max_queued_jobs` bounds the in-process reaction queue as it does in the Java scheduler; it does not submit work to a background thread pool.

### Other v0.3.6 Limits

- **Single-asset read cap:** `marrow.Assets.read_asset` returns at most 16,777,204 bytes per reply and has no offset/streaming read. Both bundled models fit; models larger than this cap require a core SDK change.
- **Client-only JSON compatibility:** `marrow.Files` is client-only and read-only with a 1 MiB file cap, so `config/beeings/beeings.json` compatibility is available on the client. Dedicated servers use `config/beeings.bcfg` via `marrow.Save`.
- **No vanilla entity spawning by type hash:** `WorldWrite.spawn_entity(...)` spawns only Marrow-registered entity archetypes, not vanilla `minecraft:bee`. The port reacts with existing vanilla bees and does not spawn new vanilla bees.
- **Config reload:** `marrow.Save` loads `.bcfg` before `on_init()` and flushes atomically. Restart the game or trigger the mod reload after editing `config/beeings.bcfg`.

## Credits & Licensing

- **Beeings** is licensed under the **MIT License** (see [`LICENSE`](../LICENSE)).
- Mod icon artwork by **NyakoHeart** ([`marrow/assets/beeings/icon.png`](../marrow/assets/beeings/icon.png)).
- The bundled **BeeLLM** mood models (`BeeLLM-2.0-12M-Mood.gguf` and `BeeLLM-2.0-1M-Mood.gguf`) are created by **schizophyllume** ([Hugging Face](https://huggingface.co/schizophyllume/BeeLLM)), quantized to symmetric block-32 `Q8_0` with F32 norms via `tools/quantize_q8.py`, and distributed under the **Apache License 2.0** (see `src/main/resources/beeings/models/BeeLLM-LICENSE.txt` and `src/main/resources/beeings/models/NOTICE.txt`).
