# Known limitations — 0.9.0-beta.1 candidate

Latest focused evidence is in [ARCHIVE_REFRESH.md](ARCHIVE_REFRESH.md) and
[UI_REFRESH.md](UI_REFRESH.md). [BETA_TEST_REPORT.md](BETA_TEST_REPORT.md) records
the preceding beta checkpoint. These limits remain unless explicitly superseded
by a later scoped result; older checks are historical.

- **NOT MEASURED (on latest `main`):** physical-device end-to-end QA on the TCL Nxtpaper 70 Pro for the P0–P2 upgrades (URL share extraction, live foreground streaming, N:1 multi-browser pairing, `.readerbackup` restore, Obsidian ZIP export, background `TtsPlaybackService` with real headsets/calls, and Android 15/16 launch without 16 KB warnings).
- **NOT MEASURED:** current authenticated provider UIs and optional NIP-07/Amber signers. Preview adapters remain preview; see [source matrix](docs/beta/SOURCE_SUPPORT_MATRIX.md).
- **Observed performance limit:** one earlier TCL debug/instrumented 166,939-byte article opened in 1,160 ms including tap waits; six of 390 frames exceeded 100 ms, maximum 303.97 ms. p95 was 9.41 ms. The 1,000-document/10,000-highlight corpus has not been benchmarked.
- Very large articles use explicit bounded parts of approximately 196,608 canonical UTF-16 units. Selection and narration operate within the current part; dragging across part boundaries and automatic speech continuation are not implemented.
- **NOT MEASURED:** full process-death, tablet/foldable, large-font, TalkBack, wide-table and review accessibility matrix.
- Background TTS (`TtsPlaybackService` / `MediaSessionService`) is wired and passes unit/lint checks; real-device screen-off, call-interruption, and Bluetooth headset verification is pending on physical hardware.
- Android foreground sync uses live WebSocket streaming; background delivery still uses OS-scheduled WorkManager catch-up (with per-relay watermarks and binary-subdivision pagination). A user force-stop requires reopen.
- Encrypted backup/restore (`.readerbackup`, PBKDF2-HMAC-SHA256 + AES-256-GCM) preserves documents (including `finishedAt`), highlights, and v13 labels; pairing keys are intentionally excluded so re-pairing is required on a new device. Plaintext Markdown and Obsidian ZIP exports (with sanitized article label YAML tags) remain one-way.
- Android compiles and targets **SDK 35**, enables R8 minification for release builds, builds Play App Bundles (`bundleRelease`), and passes `readelf` 16 KB (`0x4000`) ELF alignment checks across all 12 bundled `.so` libraries. Play App Signing upload keystore and store listing submission remain pending.
- Automated GitHub Actions CI ([`.github/workflows/verify.yml`](.github/workflows/verify.yml)) runs on `push` / `pull_request` and passes across Chrome, Android (`testDebugUnitTest`, `lintDebug`, `assembleDebug`, `assembleRelease`, `verify16KbAlignment`, emulator instrumented tests), and reference Rust/Swift suites.
- NIP-44 has no forward secrecy. Relays can observe routing keys, IP, timing and sizes (NIP-40 wrapper expiration tags are now jittered to preserve NIP-59 timestamp obfuscation). Blossom (`reader-blossom/1`) encrypted blob codecs, BUD-02 HTTP upload/download clients, and Android SSRF-guarded ciphertext disk cache are implemented and unit-tested on Chrome and Android; wiring inline article image offload into the Chrome capture pipeline remains opt-in v1.1 work.
- Remaining engineering backlog (v1.1+): replacing pure-Java `Secp256k1.kt` with native `libsecp256k1`, replacing Chrome's `nostr-tools` internal socket/auth hooks with a standalone WebSocket client, bidirectional multi-device state sync, Firefox/Safari extensions, and finishing the macOS/iOS UniFFI client.
