# Sudoku Overlay

An Android floating scanner + offline Sudoku solver, tuned for Sudoku.com / Easybrain (`com.easybrain.sudoku.android`) and standard light/dark 9×9 boards.

- **Compact floating bubble + menu**: drag the bubble anywhere (it snaps to the nearest screen edge). The bubble and its menu are separate overlay windows, so opening or closing the menu never moves the bubble, stretches, or runs off-screen. The menu opens to whichever side has room, stays inside system-bar/cutout insets, and re-fits on rotation.
- **Automatic board detection (`BoardDetector`)**: finds all ten grid lines in each axis using local-contrast ridges, harmonic 10-line comb fitting and robust per-line refinement. Handles Easybrain's selected-cell / row / column / same-digit highlights, thick 3×3 separators with faint inner lines, rounded or missing outer borders, full-bleed boards, dark themes, cards/dimmed screens and portrait or landscape layouts — no alignment box needed.
- **Shape-first, highlight- and note-aware reading (`DigitShape` + `GridReader`)**: during cell analysis the detector also rasterises each cell's largest unmerged ink component into a 20×28 shift-tolerant shape descriptor (`DigitShape`) and matches it against system sans/serif/mono font templates (with a source-gray footless variant for `1`). Strong shape matches plus cross-cell twin votes solve clean boards without any OCR call; uncertain cells fall back to a capped (≤1500 px) ML Kit whole-board pass, at most 10 targeted two-crop cell re-reads, lookalike mapping (`I/l → 1`, `S → 5`, `B → 8`), and solver consistency checks. A timed-out or failed OCR call recreates the ML Kit recognizer so a stalled recognizer does not carry over into later games. Strict scans require ≥17 conflict-free clues and a **unique solution**; bounded solver-guided repair only accepts unambiguous fixes.
- **Exact answer overlay (`GridOverlayView`)**: centres each green answer on the detected cell lines (not an average cell size) and maps screen pixels into the overlay window so system bars don't shift digits.
- **Safe auto-fill (`SolverService` + `AutoFillService`)**: re-reads the live board before every fill, finds the game's own 1–9 pad via Accessibility (horizontal row below the board or 3×3 / row pad beside it) with OCR and one-time manual **Pad** calibration as fallbacks, watches the mistake counter and taps **Undo** + stops if a mistake appears, then verifies the filled board with overlays hidden and retries cells that stayed empty. Tap the bubble anytime during fill for **Stop fill**.
- **Clear / Pad / Exit**: **Clear** removes painted answers for the next puzzle without losing your pad setup; **Exit** closes the overlay.
- No network permission, no accounts, no ads. Everything runs on-device.

## Permissions

- **Display over other apps** – for the floating bubble, menu and answer layer.
- **Screen capture (MediaProjection)** – consent per session; captures are taken with overlay windows hidden and stay on-device.
- **Accessibility (optional)** – only for auto-fill taps, Undo, and reading the game's number-pad buttons and mistake counter.

## Download & build

- **Direct `.apk` (no unzip):** grab `sudoku-overlay-v<version>.apk` from [**Releases**](../../releases). Pushing a `v*` tag — or running **Actions → Build APK → Run workflow** with **Publish a GitHub Release with a direct .apk download** checked — builds the APK and attaches the raw `.apk` to `v<versionName>` (branch builds are marked pre-release).
- **CI runs without a release** (pull requests / `main` pushes): download `sudoku-overlay-debug-apk` from the workflow run's **Artifacts** section (GitHub wraps Actions artifacts in a `.zip`).

To build locally (Android SDK 35, JDK 17, Gradle 8.9 — no wrapper is checked in):

```bash
gradle :app:assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

Debug builds use `keystore/debug.keystore` (`stableDebug`), so updates install in place over earlier debug builds.

## Using it

1. Download `sudoku-overlay-v1.8.apk` directly from [Releases](../../releases/tag/v1.8) (or [download the raw APK](../../releases/download/v1.8/sudoku-overlay-v1.8.apk) — no unzip), install it over v1.6/v1.7, open **Sudoku Overlay**, and grant **Display over other apps**. (On Android, allow installs from your browser/file manager if prompted.)
2. (Optional) Enable **Sudoku Overlay** in **Settings → Accessibility** for auto-fill.
3. Tap **Start overlay** → allow screen capture → choose **Entire screen**.
4. Open your Sudoku game with the full 9×9 board visible (turning Notes / Auto-notes off gives the cleanest scan).
5. Drag the bubble out of the way, tap it → **Scan**. Green answers fade into the empty cells.
6. Tap **Fill answers** to enter them automatically; tap the bubble → **Stop fill** to stop early. If the game hides its number pad from both Accessibility and OCR, tap **Pad** and touch the game's 1–9 buttons once.
7. Tap **Clear** before the next puzzle (or just tap **Scan** / **Fill answers** again — both read from scratch). After rotating the phone, tap **Scan** once more.

## Troubleshooting

- **"Board not found"** – keep the entire 9×9 grid on screen and dismiss pop-ups / level-complete dialogs covering it.
- **"Conflicting digits" / "No solution" / "Board looks ambiguous"** – a wrong user entry on the board, heavy pencil marks, or an occlusion made the clues inconsistent; the scanner rejects the board rather than guessing.
- **Pencil notes** are filtered by glyph size and component shape; very large custom note fonts can still look like clues, so disabling notes is recommended before scanning or filling.
