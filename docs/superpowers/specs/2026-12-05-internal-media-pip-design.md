# Internal media picture-in-picture design

## Intent and goals

Let users keep watching internal media in a compact, IINA-inspired desktop window while using the rest of RoarStream. Reuse the current player and stream, with a moveable and resizable always-on-top PiP window. Provide 10-second back/forward, play/pause, close, and return-to-main-player controls.

## Behavior

- Add a PiP action to the built-in media player.
- Detach the existing player surface into a compact floating window; playback continues.
- The PiP window can be moved and resized, and stays above other windows.
- PiP controls appear on pointer activity and auto-hide after 2.7 seconds of inactivity; close and open-in-player actions sit at the top right.
- Entering PiP temporarily exits main-window fullscreen so the desktop remains usable; returning to the player restores its previous fullscreen state.
- Its controls seek back/forward by 10 seconds and toggle playback.
- Close pauses playback and returns the still-open player to the main app window.
- Expand/fullscreen returns the player to the main app window; the main player's fullscreen control remains available there.

## Constraints and non-goals

- Support the existing JavaFX desktop player and its VLC/MPV engines without opening a second decoder or changing stream state.
- Keep the PiP controls visually consistent with RoarStream, using IINA's compact-player layout as reference.
- Native OS-specific PiP integration, PiP persistence across app exit, and new playback features are out of scope.

## Approaches

1. **Floating JavaFX window (selected):** detach and reattach the existing player surface. Gives consistent controls and move/resize behavior across supported desktop platforms while preserving the active stream.
2. **Native OS PiP:** delegates to platform-specific facilities. Provides OS-native styling but has inconsistent controls and resizability across platforms.

The floating window is selected because the requested consistent controls, resizing, and placement are required across desktop environments.

## Builder decisions

Use the existing `BuiltinPlayer` surface and lifecycle. Returning from PiP must restore the same player instance and stream. Closing PiP pauses first, then restores the main player; it does not stop or dispose playback.
