# BeeChat

A client-only Fabric mod that gives nearby vanilla bees short, mood-tinted chat bubbles. The included stub responds to local cues such as held flowers, damage, weather, nectar, and nearby hives.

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

Edit the prompt strings and their conditions in `BeePrompts`.

## Connect a brain

Implement `dev.beechat.brain.BeeBrain` and call `BeeChatClient.setBrain(yourBrain)` from a client initializer, or replace the default `new StubBrain()` in `BeeChatClient`. BeeChat calls `respond(String prompt)` serially on a single daemon thread. Return plain bubble text with an optional leading mood tag such as `[happy:high]`. The scheduler drops stale results and the parser limits replies to 60 Unicode code points.
