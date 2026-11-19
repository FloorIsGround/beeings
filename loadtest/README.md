# Beeings load-test harness

Headless dedicated-server measurement harness for the Beeings mod, on Fabric, NeoForge and Forge
(1.21.11 targets). It never ships with the mod (`loadtest` is its own Gradle source set and its own
`beeings_loadtest` mod that exists only on the dev classpath) and it does not change mod behaviour: all mod-side hooks
are read-only loadtest mixins (counters, accessors) plus the public
`BeeingsServer.setBrain` API used to wrap the brain in a timer.

## Layout

- `java/dev/beeings/loadtestmixin/` — read-only mixins: counters for
  `BeeReactions.observe/nearby/nextArrival`, `BeeDirectiveGoal.apply`,
  `BeePayloads.Bubble` construction, accessors for `BeeingsServer.SERVERS` and
  `BeeReactions.brain/states`, and submit/finish detection at the public
  `BeeingsServer.tick` boundary (watches `State.inFlight` transitions).
- `java/dev/beeings/loadtest/` — the driver (`BeeingsLoadTest`), the vanilla fake player
  (`LoadBot`), scenario args, timing brain wrapper, state sampler, results writer. No loader API:
  `LoadtestServerMixin` on `MinecraftServer.tickServer`/`stopServer` drives it, so every loader runs
  the same code.
- `resources/beeings-loadtest.mixins.json` — the harness mixins (shared).
- `fabric/`, `neoforge/`, `forge/` — only the mod descriptor per loader (plus an empty `@Mod`
  class on NeoForge and Forge).
- `template/server.properties`, `template/eula.txt` — fresh run dir per scenario.
- `run-all.sh` — the scenario matrix driver (see below).
- `aggregate.py` — turns `results/<loader>/*.json` into the markdown results table
  (`--results-dir`). Files directly in `results/` are the older Fabric-only runs from before the
  multi-loader port.
- `analyze-jfr.py` — top hot methods from a recorded `.jfr` profile.

## Running

```bash
export JAVA_HOME=$HOME/.jdks/jdk-25.0.5.1+2   # Gradle runs on Java 25+; the mod still builds for Java 21
./loadtest/run-all.sh            # full matrix (~2 h, 28 server runs)
./loadtest/run-all.sh quick      # 200-bee smoke (three runs, ~4 min)
LOADER=neoforge ./loadtest/run-all.sh compare   # cross-loader set (six runs, ~10 min); fabric|neoforge|forge
```

Every loader has a `:1.21.11-<loader>:runServerLoadTest` task. On Forge it is an alias: ForgeGradle 7
only launches runs named like its own configs, so the `server` run switches to load-test mode
(run dir, harness mod and mixins, scenario properties) when `runServerLoadTest` is requested.

A single scenario:

```bash
rm -rf run/loadtest && mkdir -p run/loadtest/config
cp loadtest/template/server.properties loadtest/template/eula.txt run/loadtest/
cat > run/loadtest/config/beeings.json <<'EOF'
{ "enabled": true, "model": "12m", "maxQueuedJobs": 2, "radius": 16.0, "cooldownSeconds": 6.0 }
EOF
./gradlew :1.21.11-fabric:runServerLoadTest -Ploadtest.name=myrun \   # or -neoforge / -forge
    -Ploadtest.args="bees=200,layout=dense,players=2,model=12m,actions=0,rain=0,jfr=0"
# results: run/loadtest/results.json (+ run/loadtest/loadtest.jfr with jfr=1)
```

## Scenario arguments (`-Ploadtest.args`)

`bees=N` (0–1000), `layout=dense|spread`, `players=N` fake players near the bees,
`model=12m|1m|stub` (informational — the model is really chosen by `config/beeings.json`,
which the driver writes), `actions=P` probability that the wrapped brain answers with a
canned GO_TO_BLOCK reply (the stub model never emits actions; this exercises
`BeeDirectiveGoal.findBlock`), `rain=1` start rain at the window, `jfr=1` record a JFR
profile, `warmup=T`, `window=T` in ticks (default 400/1200 = 20 s/60 s).

## What is measured

- MSPT mean/p50/p95/max from the server's own rolling tick-time array
  (`MinecraftServer.getTickTimes()`), sampled every 100 ticks across the window.
- Beeings counters (read-only mixins): observations/s, broadcast events, creature-near
  consumption attempts, jobs submitted/finished (via `State.inFlight` transitions),
  bubbles constructed, directives applied; per-job submit→finish latency and per-reply
  inference latency (wrapped brain).
- Per-bee state (reflection through the loadtest accessor): bees tracked, average pending
  events, events expired past the 180-tick lifetime, in-flight jobs.
- Heap after GC at the end of the window.
- JFR (`jdk.ExecutionSample`, `jdk.ObjectAllocationSample`) during the window when
  `jfr=1`; `analyze-jfr.py` summarises hot methods.

## Caveats

- Fake players are `LoadBot`, a plain `ServerPlayer` with a channel-less connection that drops every
  packet and no per-tick update, the same on every loader (it mirrors Fabric API's `FakePlayer`, which
  the older Fabric-only results used). Beeings treats bots like vanilla clients: the harness wraps the
  loader platform so "can send?" is false for them. They need help to behave like connected clients: the
  harness gives them a cylindrical chunk filter and drives their chunk-batch
  acknowledgement manually (`ChunkDataSender.sendChunkBatches` + `onAcknowledgeChunks`).
  Their network handler discards all packets, so bubble *wire encoding* for a real client
  is not measured — only the mod-side cost of building payloads and looking up tracking
  players.
- Baseline runs set `enabled:false` in `config/beeings.json`; same world settings and bee
  counts otherwise.
- The harness measures on the server thread; its own overhead (per-bee-tick map lookup
  plus one reflective boolean read) is ~0.1 ms/s at 1000 bees and only present in
  Beeings-enabled runs.
