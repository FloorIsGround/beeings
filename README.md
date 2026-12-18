# Beeings

<p align="center">
  <img src="src/main/resources/assets/beeings/icon.png" alt="Beeings icon by NyakoHeart" width="160" />
</p>

Beeings makes Minecraft bees feel a little more alive: they have moods and react to you, the weather, the world around them, and each other in tiny mood-tinted speech bubbles. The bundled [BeeLLM](https://huggingface.co/schizophyllume/BeeLLM) mood models run in-process in pure Java—no external server, API keys, or separate model downloads required.

Available for **Fabric**, **NeoForge**, and **Forge** across **Minecraft 1.21.4, 1.21.8, 1.21.11, and 26.3**.

| | |
| --- | --- |
| ![Bees buzzing together with mood bubbles](docs/media/beeings-swarm.png) | ![Bees hovering and reacting in a flower forest](docs/media/beeings-hovers.png) |

## Supported Versions & Loaders

Every release ships 12 pre-built JARs covering all supported Minecraft versions and mod loaders:

| Minecraft | Fabric | NeoForge | Forge | Java |
| --- | --- | --- | --- | --- |
| **1.21.4** | `beeings-fabric-<ver>+1.21.4.jar` | `beeings-neoforge-<ver>+1.21.4.jar` | `beeings-forge-<ver>+1.21.4.jar` | Java 21+ |
| **1.21.8** | `beeings-fabric-<ver>+1.21.8.jar` | `beeings-neoforge-<ver>+1.21.8.jar` | `beeings-forge-<ver>+1.21.8.jar` | Java 21+ |
| **1.21.11** | `beeings-fabric-<ver>+1.21.11.jar` | `beeings-neoforge-<ver>+1.21.11.jar` | `beeings-forge-<ver>+1.21.11.jar` | Java 21+ |
| **26.3** | `beeings-fabric-<ver>+26.3.jar` | `beeings-neoforge-<ver>+26.3.jar` | `beeings-forge-<ver>+26.3.jar` | Java 25+ |

- **Fabric**: requires [Fabric API](https://modrinth.com/mod/fabric-api) matching your Minecraft version.
- **NeoForge**: standalone (no extra library mods required).
- **Forge**: standalone (no extra library mods required).

## Installation

Download the JAR matching your Minecraft version and mod loader from [GitHub Releases](https://github.com/FloorIsGround/beeings/releases) (or [Modrinth](https://modrinth.com/user/flooristired)) and drop it into your `mods/` folder.

### Singleplayer
Install Beeings (plus Fabric API if you use Fabric) in your client `mods/` folder. The integrated server generates replies, updates bee moods, and drives bee behaviors automatically.

### Multiplayer (Dedicated Server + Clients)
- Install Beeings on the **server** to enable shared bee reactions, moods, and behaviors across all players.
- Install Beeings on each **client** that wants to see the mood-tinted speech bubbles.
- Beeings is optional on both sides: vanilla clients without Beeings can still join a Beeings server without issues.

### Client-Only on Vanilla Servers
A client with Beeings installed can join any vanilla server (or a server where Beeings is disabled). When the server does not announce Beeings, the client automatically falls back to generating cosmetic speech bubbles locally around nearby bees.

## What Bees React To

Hold a flower within five blocks of a bee, plant one nearby, harvest honey, or watch bees notice each other and passing creatures.

Server reactions cover damage, hive and flower placement or breaks, honey harvest with and without campfire smoke, offered flowers, newly arrived creatures, nearby bee crowds and meetings, rain, night, and occasional idle chatter. Damage and hive disturbances can trigger vanilla anger, while passive arrivals and flower interactions stay safe even if the model writes a sting action. Bees can also follow, hover near an actor, head toward their hive, wander, spin, or fly to a nearby block named in a reply.

## Configuration

Beeings creates `config/beeings.json` on first launch. Restart after editing it. A dedicated server reads its own file; singleplayer reads the local file independently on the client and integrated server.

| Setting | Default | Bounds / Options | Effect |
| --- | --- | --- | --- |
| `enabled` | `true` | `true` / `false` | Enables Beeings on this side |
| `behaviours` | `true` | `true` / `false` | Enables the server's temporary behavior directives, including cosmetic spins |
| `temperament` | `0.3` | `0.0`–`1.0` | Base chance that a bee lets the model override the mood for a soft event, adjusted per bee |
| `radius` | `16.0` | `1.0`–`64.0` | Server radius (blocks) for damage and block events; also controls client bubble visibility and fallback scheduling |
| `cooldownSeconds` | `6.0` | `0.0`–`300.0` | Per-bee interval between reactions to things that happen to it, plus up to 25% jitter |
| `maxQueuedJobs` | `2` | `1`–`16` | Maximum outstanding inference jobs, including the running job (legacy configs may still use `maxConcurrent`) |
| `bubbleDurationSeconds` | `4.0` | `0.5`–`60.0` | Client bubble lifetime in seconds, including the fade |
| `bubbleStyle` | `"outline"` | `"outline"` / `"plate"` | Client look: `"outline"` (no background, text outlined in a darker shade of its mood colour) or `"plate"` (dark plate like a name tag) |
| `hideBubblesWithHud` | `false` | `true` / `false` | Hide bubbles along with the HUD when F1 is pressed (off by default so screenshots keep them) |
| `playerRange` | `24.0` | `4.0`–`128.0` | Bees farther than this (blocks) from every player stay quiet and cost nothing |
| `ambientCooldownSeconds` | `25.0` | `0.0`–`3600.0` | Per-bee wait between unprompted remarks (idle, weather, crowds, passing creatures), plus up to 50% jitter |
| `maxRepliesPerSecond` | `0` | `0.0`–`200.0` | Server-wide reply budget; `0` picks an automatic budget for the model (`6` for `12m`, `20` for `1m` and `stub`) |
| `maxBubblesPerPlayer` | `3` | `1`–`64` | Bubbles that may be around one player at once (hurt, hive-broken, and honey-taken reactions always show) |
| `moodSpreadChance` | `0.2` | `0.0`–`1.0` | Chance a bee's unprompted remark takes the mood a nearby bee recently showed (never anger); `0` turns it off |
| `model` | `"12m"` | `"12m"` / `"1m"` / `"stub"` | `"12m"` for BeeLLM-2.0-12M-Mood, `"1m"` for the smaller BeeLLM-2.0-1M-Mood, or `"stub"` for canned replies |

## Build, Test & Package

One source tree builds every loader and Minecraft version with [Stonecutter](https://stonecutter.kikugie.dev): each target is a Gradle subproject named `<minecraft>-<loader>` (see [`settings.gradle.kts`](settings.gradle.kts)), with per-target versions in [`stonecutter.properties.toml`](stonecutter.properties.toml). Loader-specific entrypoints live in `dev.beeings.fabric`, `dev.beeings.neoforge`, and `dev.beeings.forge`, guarded by `//? if fabric {` / `neoforge` / `forge` comments; everything else is shared.

Run Gradle on a **Java 25 JDK** (required by Stonecutter and for `26.3` targets). Targets for `1.21.x` compile for Java 21 via Gradle toolchains (so having both Java 21 and Java 25 installed—or allowing Gradle toolchain provisioning—is recommended).

- `./gradlew build`: builds all 12 target JARs (in `versions/<target>/build/libs/`) and runs the JUnit test suite.
- `./gradlew collectReleaseJars` (or `./tools/collect-release-jars.sh` after `build`): collects all 12 downloadable release JARs into `build/release/`, verifies packaged contents, and generates `SHA256SUMS.txt` and `RELEASE-MANIFEST.md`.
- `./gradlew :1.21.11-fabric:runClient`, `:1.21.11-neoforge:runClient`, or `:1.21.11-forge:runClient`: launch a development client (substitute any target from the matrix above).
- `./gradlew :1.21.11-fabric:runClientGameTest`: runs the Fabric in-game client test suite with deterministic replies and the real 12M model; screenshots land in `versions/1.21.11-fabric/build/verification/`.
- `python3 tools/smoke.py <target>` (e.g. `1.21.11-forge`): starts a dev server + client, checks logs and server announcement, and captures screenshots under `build/smoke/`.

## Connect a Brain

Implement `dev.beeings.brain.BeeBrain` and call `BeeingsServer.setBrain(server, brain)` from the server thread, or `BeeingsClient.setBrain(brain)` for the client fallback. Replies can start with a mood tag such as `[happy:high]`. The server calls `respond(prompt, prefill)` on a background daemon thread and applies the result after rechecking the entities. `BeeMind` handles prompts, per-bee temperament, and the behavior policy. `BeePrompts` supplies prompts for the client fallback.

## Inference Engine

`dev.beeings.engine` is a self-contained llama-architecture runner (streaming GGUF reader, SentencePiece tokenizer, F32/F16/Q8_0 SIMD-friendly forward pass with batched prefill and LRU KV prefix cache, zero-allocation sampler) with zero external runtime dependencies. `BeeEngineParityTest` checks prompt tokenization and greedy replies across 20 prompts on both bundled Q8_0 models (`src/test/resources/golden/`), `BeeEngineOptimizationTest` verifies batched prefill, prefix caching, streaming GGUF, and truncation edge cases, and `Q8QuantizationTest` verifies F32/F16/Q8_0 loading and quantization math.

`BeeEngine.reply(prompt, prefill, …)` forces the start of the bee's reply (for example `[angry:high]`) and lets the model continue it. `complete(text, …)` performs raw continuation without the chat format.

## Credits & Licensing

- **Beeings** is licensed under the **MIT License** — see [`LICENSE`](LICENSE).
- Mod icon artwork by **NyakoHeart** ([`src/main/resources/assets/beeings/icon.png`](src/main/resources/assets/beeings/icon.png)).
- The bundled **BeeLLM** mood models (`BeeLLM-2.0-12M-Mood.gguf` and `BeeLLM-2.0-1M-Mood.gguf`) are created by **schizophyllume** ([Hugging Face](https://huggingface.co/schizophyllume/BeeLLM)), quantized to symmetric block-32 `Q8_0` (norm tensors kept in `F32`) via `tools/quantize_q8.py`, and distributed under the **Apache License 2.0** — see [`src/main/resources/beeings/models/BeeLLM-LICENSE.txt`](src/main/resources/beeings/models/BeeLLM-LICENSE.txt) and [`src/main/resources/beeings/models/NOTICE.txt`](src/main/resources/beeings/models/NOTICE.txt). Both notice/license files and `LICENSE_beeings` are packaged inside every release JAR.
