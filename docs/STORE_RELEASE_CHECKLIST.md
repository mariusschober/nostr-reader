# Store Release & Physical-Device Smoke Test Checklist

## Local verification

Run from the repository root before release. GitHub Actions is disabled for this workflow.

```sh
(cd chrome && npm ci && npm run typecheck && npm test && npm run build)
(cd rust-core && cargo test --locked)
(cd android && ./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease bundleRelease verify16KbAlignment)
```

For the installed extension smoke test, set `CHROME_BIN` to Chrome for Testing and run `node chrome/scripts/run-installed-smoke.mjs`. For changes to the Swift reference package, run `(cd mac && swift test)` on macOS. Run instrumented tests only on an isolated emulator with `-PreaderQa=true`.

## 1. Pre-Publish Physical-Device Smoke Test (Android + Chrome)
1. **Install release/debug build on Android 15/16:** Confirm zero 16 KB compatibility warnings on launch.
2. **Pairing & N:1 Multi-Browser:** Pair Chrome #1 via QR; confirm Connected. Pair Chrome #2 (or second profile); confirm both remain active in Settings → Chrome and both deliver articles.
3. **Live <1s Delivery:** Keep Reader open on Android, click Save on an article in Chrome; verify it appears in Inbox within ~1–2s and Chrome shows `Delivered`.
4. **Mobile-First URL Extraction:** From mobile Chrome or X/Substack, tap **Share → Reader** on an article link; verify Reader fetches and extracts clean Markdown with title & domain (and falls back cleanly when airplane mode is on).
5. **Reader Craft & Controls:**
   - Verify no duplicate title and no clipped bottom line.
   - Open **Appearance** and confirm live preview on the article behind the bottom sheet.
   - Enable **Highlight**, verify colored Yellow/Green/Cyan/Purple swatches, highlight text, and confirm it appears in **Highlights**.
   - Launch **Speed (RSVP)** and confirm focal reticle, paragraph pauses, and progress/remaining time.
   - Launch **Listen (TTS)**, turn the screen off, and confirm playback continues with lock-screen / headset controls.
6. **Search, Backup & Obsidian Export:**
   - Tap Search on Inbox and search for a word inside an article body and a highlight quote.
   - Create an **Encrypted backup** (`.readerbackup`), delete an article, restore the backup, and confirm the article & highlights return.
   - Tap **Export highlights for Obsidian (.md ZIP)** and open a generated `.md` note.

## 2. Google Play Store Packaging (Android)
1. Generate an upload keystore (store securely outside Git):
   ```sh
   keytool -genkey -v -keystore reader-upload.jks -keyalg RSA -keysize 2048 -validity 10000 -alias reader-upload
   ```
2. Build a signed App Bundle (`.aab`) with Play App Signing:
   ```sh
   cd android
   ./gradlew bundleRelease
   ```
3. Verify Play Data Safety form matches [PRIVACY.md](../PRIVACY.md): **No data collected, no data shared with third parties, data encrypted in transit**.
4. Link hosted `PRIVACY.md` URL in Play Console.

## 3. Chrome Web Store Packaging
1. Build and verify the extension bundle:
   ```sh
   cd chrome
   npm ci && npm run typecheck && npm test && npm run build
   ```
2. Package `chrome/dist` into a release ZIP (`./scripts/package-chrome-extension.sh` or `cd chrome/dist && zip -r ../../reader-chrome.zip .`).
3. Upload to Chrome Web Store Developer Dashboard, declare minimal permissions (`activeTab`, `scripting`, `storage`, `alarms`, `contextMenus`), and link `PRIVACY.md`.
