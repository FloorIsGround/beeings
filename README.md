# Beeings

Beeings makes Minecraft bees feel a little more alive: they have moods and react to you, the weather, the world around them and each other, in tiny mood-tinted speech bubbles. The bundled [BeeLLM](https://huggingface.co/schizophyllume/BeeLLM) mood models run in-process in pure Java. On Minecraft 1.21.11, install Beeings with Fabric API (Fabric) or on its own (NeoForge).

In singleplayer, the integrated server supplies the replies and controls bee behavior. On multiplayer, install Beeings on the server to enable shared reactions and on each client that should see the bubbles. A Beeings client on a server without Beeings generates cosmetic bubbles locally. Hold a flower within five blocks of a bee, plant one nearby, or watch a bee notice another creature.

Server reactions cover damage, hive and flower placement or breaks, honey harvest with and without campfire smoke, offered flowers, newly arrived creatures, rain, night, and occasional idle chatter. Damage and hive disturbances can trigger vanilla anger. A passive arrival or a flower interaction stays safe even when the model writes a sting action. Bees can also follow, hover near an actor, head toward their hive, wander, spin, or fly to a nearby block named in a reply.

## Build and verify

One source tree builds every loader and Minecraft version with [Stonecutter](https://stonecutter.kikugie.dev): each target is a Gradle subproject named `<minecraft>-<loader>` (see `settings.gradle.kts`), with per-target versions in `stonecutter.properties.toml`. Loader-specific code lives only in `dev.beeings.fabric` / `dev.beeings.neoforge`, guarded by `//? if fabric {` comments; everything else is shared.

Run Gradle on a Java 25 JDK (Stonecutter needs it); the mod itself still compiles for Java 21.

- `./gradlew build`: every target's JAR (in `versions/<target>/build/libs/`) plus the JUnit suite.
- `./gradlew :1.21.11-fabric:runClient` or `:1.21.11-neoforge:runClient` to try a development world.
- `./gradlew :1.21.11-fabric:runClientGameTest`: the in-game test suite (Fabric only), with deterministic replies and the real 12M model; screenshots land in `versions/1.21.11-fabric/build/verification/`.

## Configure

Beeings creates `config/beeings.json` on first launch. Restart after editing it. A dedicated server reads its own file. Singleplayer reads the local file independently on the client and integrated server.

| Setting | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Enables Beeings on this side |
| `behaviours` | `true` | Enables the server's temporary behavior directives, including cosmetic spins |
| `temperament` | `0.3` | Base chance that a bee lets the model override the mood for a soft event, bounded to 0–1 and adjusted per bee |
| `radius` | `16.0` | Server radius for damage and block events. Also controls client bubble visibility and fallback scheduling. Bounded to 1–64 blocks |
| `cooldownSeconds` | `6.0` | Per-bee interval between reactions to things that happen to it, plus up to 25% jitter |
| `maxQueuedJobs` | `2` | Maximum outstanding inference jobs, including the running job. Bounded to 1–16. Existing configs can still use `maxConcurrent` |
| `bubbleDurationSeconds` | `4.0` | Client bubble lifetime, including the fade |
| `bubbleStyle` | `"outline"` | Client look: `"outline"` (no background, text outlined in a darker shade of its mood colour) or `"plate"` (dark plate like a name tag) |
| `hideBubblesWithHud` | `false` | Hide bubbles along with the HUD when F1 is pressed. Off so screenshots keep them |
| `playerRange` | `24.0` | Bees farther than this from every player stay quiet and cost nothing. Bounded to 4–128 blocks |
| `ambientCooldownSeconds` | `25.0` | Per-bee wait between unprompted remarks (idle, weather, crowds, passing creatures), plus up to 50% jitter |
| `maxRepliesPerSecond` | `0` | Server-wide reply budget. `0` picks one for the model: 6 for `12m`, 20 for `1m` and `stub` |
| `maxBubblesPerPlayer` | `3` | Bubbles that may be around one player at once. Hurt, hive-broken and honey-taken reactions always show |
| `moodSpreadChance` | `0.2` | Chance a bee's unprompted remark takes the mood a nearby bee recently showed (never anger). `0` turns it off |
| `model` | `"12m"` | `"12m"` for BeeLLM-2.0-12M-Mood, `"1m"` for the smaller BeeLLM-2.0-1M-Mood, or `"stub"` for canned replies |

## Connect a brain

Implement `dev.beeings.brain.BeeBrain` and call `BeeingsServer.setBrain(server, brain)` from the server thread, or `BeeingsClient.setBrain(brain)` for the client fallback. Replies can start with a mood tag such as `[happy:high]`. The server calls `respond(prompt, prefill)` on one daemon thread and applies the result after rechecking the entities. `BeeMind` handles prompts, per-bee temperament, and the behavior policy. `BeePrompts` supplies prompts for the client fallback.

## Inference engine

`dev.beeings.engine` is a small llama-architecture runner (GGUF reader, SentencePiece tokenizer, F32/F16 forward pass, sampler) with no dependencies. `BeeEngineParityTest` checks prompt tokenization and greedy replies for 20 prompts on both bundled models against golden output from llama.cpp b12503 (`src/test/resources/golden/`).

`BeeEngine.reply(prompt, prefill, …)` forces the start of the bee's reply (for example `[angry:high]`) and lets the model continue it. `complete(text, …)` does raw continuation without the chat format.

## Credits

The bundled models are BeeLLM by schizophyllume, Apache-2.0. See `src/main/resources/assets/beeings/models/NOTICE.txt`.

## License

Beeings is MIT licensed (see `LICENSE`). The bundled BeeLLM models are Apache-2.0 and keep their own license and notice files.
