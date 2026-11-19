# Beeings load results by loader (Minecraft 1.21.11)

Measured 2026-11-19 with `LOADER=<loader> ./loadtest/run-all.sh compare`, then
`COMPARE_BEES=200 REPEATS=3` for the 200-bee rows. Each loader ran the same harness code on the
same machine: a dense bee farm, 2 fake players, a 60 s window after 20 s of warm-up. Bubble
requests are capped by the player-centred scheduler (about 1.5/s).

**What it means:** the server-tick cost Beeings adds is within the run-to-run noise on every loader.
- Identical 200-bee runs varied by up to about 0.8 ms (the spread column).
- At 1,000 bees, every loader measured slightly *under* its mod-off baseline.
- Forge's 200-bee average is +0.4–0.5 ms, which is smaller than its own spread.
- Model inference runs off the server thread: 73–78 ms per reply on every loader.

| loader | scenario | runs | MSPT | mod-off MSPT | Δ MSPT | spread | submit→finish p95 ms | inference mean/p95 ms |
|---|---|---|---|---|---|---|---|---|
| fabric | dense200-12m | 3 | 2.54 | 2.49 | 0.05 | 0.51 | 165 | 72.2/94.0 |
| fabric | dense200-stub-p2 | 3 | 2.56 | 2.49 | 0.06 | 0.14 | 0 | 0.0/0.0 |
| fabric | dense1000-12m | 1 | 16.10 | 16.37 | -0.26 | - | 171 | 76.1/99.0 |
| fabric | dense1000-stub-p2 | 1 | 16.19 | 16.37 | -0.17 | - | 0 | 0.0/0.0 |
| neoforge | dense200-12m | 3 | 2.67 | 2.49 | 0.19 | 0.75 | 172 | 74.0/94.0 |
| neoforge | dense200-stub-p2 | 3 | 2.58 | 2.49 | 0.09 | 0.82 | 0 | 0.0/0.0 |
| neoforge | dense1000-12m | 1 | 16.89 | 17.71 | -0.82 | - | 169 | 73.2/98.0 |
| neoforge | dense1000-stub-p2 | 1 | 17.02 | 17.71 | -0.69 | - | 0 | 0.0/0.0 |
| forge | dense200-12m | 3 | 2.80 | 2.26 | 0.54 | 0.73 | 160 | 71.8/96.0 |
| forge | dense200-stub-p2 | 3 | 2.70 | 2.26 | 0.44 | 0.85 | 0 | 0.0/0.0 |
| forge | dense1000-12m | 1 | 17.58 | 17.84 | -0.26 | - | 200 | 77.8/101.0 |
| forge | dense1000-stub-p2 | 1 | 17.19 | 17.84 | -0.65 | - | 0 | 0.0/0.0 |

Raw results: `loadtest/results/<loader>/`. The older Fabric-only results in `RESULTS.md` came from
Fabric API's fake player and pre-date the loader port.
