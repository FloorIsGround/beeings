# BeeChat

A client-only Fabric mod that gives nearby vanilla bees short, mood-tinted chat bubbles. Replies come from a bundled [BeeLLM](https://huggingface.co/schizophyllume/BeeLLM) mood model that runs inside the mod in pure Java: no native libraries, no network, no server. Bees react to local cues such as held flowers, damage, weather, nectar, and nearby hives.

## Build and try it

Use a Java 21 JDK. Run `./gradlew build` to compile and run the JUnit tests, or `./gradlew runClient` to launch the development client. In a creative singleplayer world, hold a flower within five blocks of a bee to prompt a reply. `./gradlew runClientGameTest` exercises that interaction in a disposable singleplayer world and captures a screenshot under `build/run/clientGameTest/screenshots/`.

The installable JAR is in `build/libs/`. Install it alongside Fabric API on a Minecraft 1.21.11 Fabric client. BeeChat uses only local client state and has no server installation or custom packets.

## Configure

BeeChat creates `config/beechat.json` on first launch. Edit it and restart the client.

| Setting | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Enables scheduling and bubbles |
| `radius` | `16.0` | Maximum distance in blocks, bounded to 1–64 |
| `cooldownSeconds` | `8.0` | Per-bee interval before the next request, with up to 25% jitter |
| `maxConcurrent` | `2` | Maximum total running and queued requests across all bees |
| `bubbleDurationSeconds` | `4.0` | How long a bubble stays visible, including its fade |
| `model` | `"12m"` | `"12m"` (BeeLLM-2.0-12M-Mood, ~70 ms/reply), `"1m"` (BeeLLM-2.0-1M-Mood, ~5 ms/reply) or `"stub"` (canned replies) |

Edit the prompt strings and their conditions in `BeePrompts`.

## Connect a brain

Implement `dev.beechat.brain.BeeBrain` and call `BeeChatClient.setBrain(yourBrain)` from a client initializer, or replace the default `new StubBrain()` in `BeeChatClient`. BeeChat calls `respond(String prompt)` serially on a single daemon thread. Return plain bubble text with an optional leading mood tag such as `[happy:high]`. The scheduler drops stale results and the parser limits replies to 60 Unicode code points.

## Inference engine

`dev.beechat.engine` is a small llama-architecture runner (GGUF reader, SentencePiece tokenizer, F32/F16 forward pass, sampler) with no dependencies. `BeeEngineParityTest` checks prompt tokenization and greedy replies for 20 prompts on both bundled models against golden output from llama.cpp b12503 (`src/test/resources/golden/`).

`BeeEngine.reply(prompt, prefill, …)` forces the start of the bee's reply (for example `[angry:high]`) and lets the model continue it; `complete(text, …)` does raw continuation without the chat format.

## Credits

The bundled models are BeeLLM by schizophyllume, Apache-2.0; see `src/main/resources/assets/beechat/models/NOTICE.txt`.
