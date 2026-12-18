# Changelog

All notable changes to **Beeings** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.0] - Unreleased

Initial public release of Beeings.

### Added
- **Multi-loader & multi-version support (12 targets):** Pre-built JARs for **Fabric**, **NeoForge**, and **Forge** across **Minecraft 1.21.4, 1.21.8, 1.21.11, and 26.3** from a unified Stonecutter source tree.
- **In-process pure-Java inference engine (`dev.beeings.engine`):** Zero-dependency GGUF loader, SentencePiece tokenizer, forward pass, and sampler running bundled [BeeLLM](https://huggingface.co/schizophyllume/BeeLLM) models (`BeeLLM-2.0-12M-Mood` and `BeeLLM-2.0-1M-Mood`, Apache-2.0) directly inside Minecraft.
- **Mood-tinted speech bubbles:** Floating bee speech bubbles with mood symbols and configurable `outline` (default, world-lit) or `plate` styles, plus optional F1 HUD toggle (`hideBubblesWithHud`).
- **World reactions & bee behaviors:** Bees react to damage, hive/flower placement and breaking, honey harvesting (with and without campfire smoke), offered flowers, passing creatures, nearby bee crowds and meetings, rain, night, and idle chatter—with temporary behavior directives (follow, hover, head to hive, wander, spin, go to named nearby block, or sting on hostile events).
- **Multiplayer & client-only fallback:** Dedicated servers announce Beeings to connected clients for shared reactions; vanilla clients can safely join Beeings servers, and Beeings clients on vanilla servers automatically generate cosmetic bubbles locally.
- **Player-centred pacing & configuration (`config/beeings.json`):** Configurable player range, per-bee cooldowns, per-player bubble cap, server-wide reply budget, mood spreading, model selection (`12m`, `1m`, `stub`), and pluggable `BeeBrain` API.
- **Release packaging & CI:** Automated multi-target GitHub Actions CI and tag-triggered draft GitHub Release workflow with release JAR collector, package verification, `SHA256SUMS.txt`, and `RELEASE-MANIFEST.md`.
