# Changelog

All notable changes to **Beeings** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- **Native Blood/Marrow port (`marrow/`):** Marrow v0.3.9 and Blood 0.0.22 port for **Minecraft 26.4.1**, packaged as `beeings-marrow-0.1.0+26.4.1.clot` via `./tools/build-marrow.sh`.
- **Zero-OS Blood package:** `marrow/package.blood` keeps `caps: []` (zero OS/FFI in mod code), with explicit Marrow engine capabilities `.Assets`, `.Net`, `.Render`, `.Save`, `.WorldRead`, `.WorldWrite`, and `.Files`, plus `has_jobs: true`, declared in `marrow/marrow.blood`.
- **Pure-Blood off-thread inference engine:** GGUF v2/v3 loader, SentencePiece tokenizer, and Llama forward pass (`marrow/gguf.blood`, `tokenizer.blood`, `llama.blood`, `engine.blood`) with **20/20 golden parity** on both bundled `BeeLLM-2.0-1M-Mood.gguf` (1.16 MiB) and `BeeLLM-2.0-12M-Mood.gguf` (12.19 MiB), a bounded LRU KV prefix cache, and stateful off-thread `on_job` inference (`job_state_claim`, `Assets.read_asset_range`, `JobCtx.cancelled()`) with domain-scoped `ServerState`/`ClientState` handles so inference never stalls ticks or frames.
- **Full Beeings behavior & direct vanilla hooks:** Mind, temperament, action lexicon and directive safety policy, per-bee cooldown and rate-budget scheduler, mood spreading, direct vanilla `.BlockPlace`/`.BlockBreak` hooks, `WorldRead.beehive_info` (`honey_level`, `is_sedated`), and native vanilla mob navigation (`entity_move_to`, `entity_look_at`, `entity_set_anger`, `bee_info`, `entity_anger`).
- **Native Minecraft font bubbles & cosmetic spins:** 3D world-space speech bubbles rendered directly with Minecraft's live `Font` via `Gpu.world_text_draw_outlined` (zero bundled font bitmaps, full Unicode, 8-way glow-ink `"outline"` and `"plate"` styles, `AUTO_LIGHT` + min block light 9, custom nametag lift, and F1 screenshot behavior) plus smooth client-side cosmetic bee spins via `beeings:spin` + `Gpu.entity_pose_offset(POSE_PART_ROOT)`.
- **Multiplayer sync and fallback:** Server-authoritative S2C/C2S synchronization over `marrow.Net`, vanilla client compatibility, and automatic client-only cosmetic bubble generation on vanilla servers.
- **Marrow configuration & headless E2E harness:** Native `config/beeings.bcfg` via `marrow.Save` with client-side `config/beeings/beeings.json` compatibility via `marrow.Files`, updated [`docs/marrow.md`](docs/marrow.md), and `./tools/smoke-marrow.sh` live headless Minecraft `26.4.1` E2E verification.

## [0.1.0] - 2026-12-18

Initial public release of Beeings.

### Added
- **Multi-loader & multi-version support (12 targets):** Pre-built JARs for **Fabric**, **NeoForge**, and **Forge** across **Minecraft 1.21.4, 1.21.8, 1.21.11, and 26.3** from a unified Stonecutter source tree.
- **In-process pure-Java inference engine (`dev.beeings.engine`):** Zero-dependency streaming GGUF loader (F32/F16/Q8_0), SentencePiece tokenizer, SIMD-friendly transposed forward pass with 4-token batched prefill, precomputed RoPE tables, bounded LRU KV-cache prefix reuse, and zero-allocation primitive top-K/top-P sampler running bundled Q8_0-quantized [BeeLLM](https://huggingface.co/schizophyllume/BeeLLM) models (`BeeLLM-2.0-12M-Mood` and `BeeLLM-2.0-1M-Mood`, Apache-2.0, ~13 MiB release JARs) directly inside Minecraft.
- **Mod icon & documentation:** Bundled mod icon artwork by **NyakoHeart** across Fabric, NeoForge, and Forge, plus in-game screenshots and full 12-target documentation.
- **Mood-tinted speech bubbles:** Floating bee speech bubbles with mood symbols and configurable `outline` (default, world-lit) or `plate` styles, plus optional F1 HUD toggle (`hideBubblesWithHud`).
- **World reactions & bee behaviors:** Bees react to damage, hive/flower placement and breaking, honey harvesting (with and without campfire smoke), offered flowers, passing creatures, nearby bee crowds and meetings, rain, night, and idle chatter, with temporary behavior directives (follow, hover, head to hive, wander, spin, go to named nearby block, or sting on hostile events).
- **Multiplayer & client-only fallback:** Dedicated servers announce Beeings to connected clients for shared reactions; vanilla clients can safely join Beeings servers, and Beeings clients on vanilla servers automatically generate cosmetic bubbles locally.
- **Player-centred pacing & configuration (`config/beeings.json`):** Configurable player range, per-bee cooldowns, per-player bubble cap, server-wide reply budget, mood spreading, model selection (`12m`, `1m`, `stub`), and pluggable `BeeBrain` API.
- **Release packaging & CI:** Automated multi-target GitHub Actions CI and tag-triggered draft GitHub Release workflow with release JAR collector, package verification, `SHA256SUMS.txt`, and `RELEASE-MANIFEST.md`.
