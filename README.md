# Sudoku Overlay

An Android floating scanner + offline Sudoku solver.

- Floating bubble lives on top of other apps.
- Position a resizable cyan box over the 9×9 board, tap **Scan**.
- The app snaps to the grid lines, reads the clues with ML Kit, solves them in milliseconds and paints the answer digits over the empty cells.
- Optional **Fill** button (Accessibility service) taps each empty cell and its number button.
- If the app cannot find the number pad automatically, tap **Pad** and touch the 1–9 buttons once to calibrate it.
- No network, no accounts, no ads. Everything is on-device.

## Permissions

- **Display over other apps** – for the floating overlay.
- **Screen capture (MediaProjection)** – one-time consent per session; used only when you tap Scan.
- **Accessibility (optional)** – only for auto-fill taps. No screen content is read or sent by this service.

## Build

The APK is built by GitHub Actions on every push to `main`.
Download `sudoku-overlay-debug-apk` from the latest workflow run's Artifacts section.

To build locally:

```bash
./gradlew :app:assembleDebug
```

(Android SDK 35, JDK 17, Gradle 8.9.)

## Using it

1. Install `app-debug.apk`.
2. Open **Sudoku Overlay** → grant overlay permission.
3. Tap **Start overlay** → allow screen capture → choose **Entire screen**.
4. Open your Sudoku game.
5. Tap the bubble → **Adjust** → drag the box around the 9×9 grid → tap **Adjust** again.
6. **Scan** → green answers appear.
7. Optional: enable the overlay in Accessibility, then **Fill**. If needed, **Pad** and tap the game's 1–9 buttons once.

## Layout caveat

The scanner works best with a clean board of printed clues on a light background. Pencil notes inside cells can confuse digit recognition; clear them before scanning if reading fails.
