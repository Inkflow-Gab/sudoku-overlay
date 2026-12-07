# Sudoku Overlay

An Android floating scanner + offline Sudoku solver.

- Minimal floating bubble lives on top of other apps.
- Tap the bubble, tap **Scan**. The app reads the whole screen, finds the 9×9 board automatically, reads the clues with ML Kit, solves them in milliseconds and paints green answers over the empty cells. No alignment step.
- Every board is OCR'd twice (grayscale and black/white) and disagreements are re-read cell by cell. Small pencil notes are ignored instead of being mistaken for clues.
- Optional **Fill answers** button (Accessibility service) taps each empty cell and its number button. The game's own accessibility pad bounds are used and refreshed while filling; manual calibration is only a fallback. It re-reads the board first, so starting a new game is safe, and stops + taps Undo if the mistake counter goes up.
- **Done** clears the green answers and resets the board state before the next puzzle. It keeps the saved number-pad calibration.
- Turn off the game's **Pencil / Fast Pencil** mode before Fill; otherwise the digits are entered as notes.
- The number pad is read from the game's accessibility tree when possible. Otherwise **Setup pad** lets you touch the game's 1–9 buttons once; calibrated buttons are remembered.
- No network, no accounts, no ads. Everything is on-device.

## Permissions

- **Display over other apps** – for the floating overlay.
- **Screen capture (MediaProjection)** – one-time consent per session; used only when you tap Scan or when Fill checks the mistake counter.
- **Accessibility (optional)** – only for auto-fill taps and reading the game's number-pad buttons. No screen content is sent anywhere.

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
5. Tap the bubble → **Scan**. The board is found automatically; no aligning is needed.
6. Green answers appear.
7. Optional: enable the overlay in Accessibility, then **Fill answers**. If the game hides its pad from accessibility, tap **Setup pad** and touch the game's 1–9 buttons once.
8. Tap **Done** when the puzzle is finished or before starting a new game. The next **Scan** or **Fill answers** reads the new board from scratch.

## Layout caveat

Pencil notes are detected by size and ignored, but a very unusual note style may still confuse OCR. If a scan is rejected, clear the notes or tap Done and scan again.
