# Reader Privacy Policy

**Effective date:** December 2026

Reader is designed to work without user accounts, without a Reader-operated backend, and without telemetry.

## What Reader collects
- **Nothing.** Reader has no analytics SDK, no crash reporting server, no ad network, and no Reader-operated cloud database.

## Where your data lives
- **On your Android device:** Saved articles, reading progress, highlights, and settings live locally in the app’s private SQLite database. Channel transport private keys are wrapped with Android Keystore and excluded from Android cloud/device backups.
- **In your Chrome browser:** Unsent captures are queued locally in extension storage/IndexedDB until your paired Android device confirms receipt, at which point the queued article payload is deleted.

## How syncing works (Nostr relays)
- When you pair Chrome with Android, Reader generates random, pseudonymous transport keys and delivers articles through independently operated Nostr relays using NIP-44 v2 + NIP-59 gift-wrap encryption.
- Relays cannot read your article titles, article text, or highlights.
- Relays and network observers can still see standard network metadata (IP address, connection timing, recipient routing key, and ciphertext size). Expiration tags and local deletion do not guarantee immediate deletion from third-party relay storage.

## Permissions explained
- **Camera (Android):** Used only on-demand to scan the Chrome pairing QR code. No photos or video are stored or uploaded.
- **Internet / Network State (Android):** Used to connect to configured Nostr relays and, when you explicitly share or paste a web URL into Reader, to fetch that webpage directly on-device.
- **Active Tab / Scripting / Context Menus (Chrome):** Used only when you explicitly trigger a save (toolbar click, keyboard shortcut, or context menu) to extract the current page or selection locally.

## Exports and backups
- **Encrypted backups (`.readerbackup`):** Protected with your chosen passphrase (PBKDF2-HMAC-SHA256 + AES-256-GCM) and saved wherever you choose. Pairing keys are never exported.
- **Plaintext Markdown / Obsidian ZIP exports:** Contain unencrypted text and highlights for your own archival/PKM use; handle exported files accordingly.

## Contact
Questions or security reports: open an issue at https://github.com/mariusschober/nostr-reader or follow [SECURITY.md](SECURITY.md).
