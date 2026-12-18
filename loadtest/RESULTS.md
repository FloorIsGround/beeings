# Beeings load-test results

> Note (2026-11-19): the 200-bee stub row below takes its rates from a stale repeat run (-r2), recorded
> before the player-centred scheduler (about 30 submits/s). The scheduler caps the rate at about 1.6/s.
> The aggregator now averages repeats. Current numbers for all three loaders are in `RESULTS-loaders.md`.

27 runs aggregated from `/home/floor/.t3/scratch/2026-11-18-how-feasible-do-you-think-85c587ff/beeings/loadtest/results` (60 s window after 20 s warm-up unless noted).

| scenario | bees | layout | players | model | MSPT mean | base MSPT | Δ MSPT | MSPT p95 | spread(3 runs) | heap MB (Δ) | obs/s | submit/s | finish/s | bubbles/s | directives/s | submit→finish p95 ms | inference mean/p95 ms | avg pending (expired) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| dense0-stub-p2 | 0 | dense | 2 | stub | 0.42 | 0.37 | 0.05 | 0.75 | 0.00 (1x) | 237 (-0+) | 0 | 0.0 | 0.0 | 0.0 | 0.0 | - | -/- | 0.0 (0.0) |
| dense50-stub-p2 | 50 | dense | 2 | stub | 1.20 | 0.71 | 0.49 | 2.08 | 0.00 (1x) | 241 (1+) | 100 | 7.5 | 7.5 | 7.5 | 7.5 | 50 | 0.0/0.0 | 0.0 (0.0) |
| dense200-stub-p0 | 200 | dense | 0 | stub | 1.69 | 1.79 | -0.10 | 3.03 | 0.00 (1x) | 217 (0+) | 0 | 0.0 | 0.0 | 0.0 | 0.0 | - | -/- | 0.0 (0.0) |
| dense200-12m-prof | 200 | dense | 2 | 12m | 3.59 | 2.20 | 1.39 | 4.78 | 0.00 (1x) | 325 (75+) | 398 | 12.3 | 12.3 | 12.1 | 5.5 | 200 | 81.0/98.0 | 0.0 (0.0) |
| dense200-12m | 200 | dense | 2 | 12m | 2.25 | 2.20 | 0.05 | 3.62 | 0.00 (1x) | 324 (74+) | 400 | 1.4 | 1.4 | 1.4 | 0.3 | 166 | 73.6/93.0 | 4.5 (0.0) |
| dense200-1m | 200 | dense | 2 | 1m | 2.56 | 2.20 | 0.36 | 3.82 | 0.00 (1x) | 255 (5+) | 400 | 29.7 | 29.6 | 29.6 | 29.6 | 50 | 6.4/8.0 | 0.0 (0.0) |
| dense200-stub-p2 | 200 | dense | 2 | stub | 3.28 | 2.20 | 1.08 | 4.77 | 0.97 (3x) | 251 (1+) | 400 | 29.8 | 29.7 | 29.7 | 29.7 | 51 | 0.0/0.0 | 0.0 (0.0) |
| dense500-stub-p2 | 500 | dense | 2 | stub | 7.92 | 5.42 | 2.50 | 10.34 | 0.00 (1x) | 279 (10+) | 1000 | 40.0 | 40.0 | 39.9 | 39.9 | 51 | 0.0/0.0 | 0.0 (0.0) |
| dense1000-12m | 1000 | dense | 2 | 12m | 15.30 | 14.54 | 0.76 | 20.89 | 0.00 (1x) | 373 (74+) | 2000 | 1.4 | 1.4 | 1.3 | 0.1 | 163 | 71.1/94.0 | 136.8 (0.0) |
| dense1000-stub-p2-prof | 1000 | dense | 2 | stub | 14.74 | 14.54 | 0.20 | 19.60 | 0.00 (1x) | 298 (-0+) | 2000 | 1.6 | 1.6 | 1.6 | 1.6 | 0 | 0.0/0.0 | 133.5 (0.0) |
| dense1000-stub-p2 | 1000 | dense | 2 | stub | 14.46 | 14.54 | -0.08 | 18.35 | 5.38 (3x) | 298 (-1+) | 2000 | 1.6 | 1.6 | 1.6 | 1.6 | 0 | 0.0/0.0 | 130.3 (0.0) |
| spread200-12m-rain | 200 | spread | 2 | 12m | 2.22 | 1.80 | 0.42 | 3.19 | 0.00 (1x) | 317 (74+) | 61 | 1.1 | 1.1 | 1.1 | 0.4 | 194 | 75.0/93.0 | 20.4 (6.2) |
| spread200-stub-p2 | 200 | spread | 2 | stub | 1.89 | 1.80 | 0.09 | 2.86 | 0.00 (1x) | 243 (0+) | 400 | 23.9 | 24.0 | 24.0 | 24.0 | 50 | 0.0/0.0 | 10.5 (0.0) |
| spread1000-stub-p2 | 1000 | spread | 2 | stub | 7.22 | 6.94 | 0.29 | 9.68 | 0.00 (1x) | 265 (-0+) | 72 | 1.3 | 1.3 | 1.3 | 1.1 | 1 | 0.0/0.0 | 29.3 (8.7) |
