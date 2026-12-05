# Internal media picture-in-picture Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an always-on-top, moveable, resizable PiP window to the built-in media player, with transport controls and return-to-player behavior.

**Architecture:** Reuse the existing `BuiltinPlayer` node and its single `PlayerEngine`. Move the node between `AppWindow.playerLayer` and a compact secondary JavaFX `Stage`; keep playback lifecycle and state in `BuiltinPlayer`.

**Tech Stack:** Kotlin, JavaFX, existing VLC/MPV `PlayerEngine` interface.

**Spec:** `docs/superpowers/specs/2026-12-05-internal-media-pip-design.md`

## Global Constraints

- Reuse the existing player and stream without opening a second decoder.
- PiP is moveable, resizable, and always on top.
- Closing PiP pauses playback and restores the player in the main app window.
- Expanding PiP restores the main player without stopping playback.
- Native OS-specific PiP integration is out of scope.

## Review Focus

- Closing the PiP window must pause and restore the same player instance; cover in `BuiltinPlayer` lifecycle behavior.
- Returning from PiP while the main app is fullscreen must restore visibility and scene ownership correctly; cover in lifecycle behavior.
- A player quit or app close while PiP is open must close the secondary stage; cover in lifecycle behavior.
- PiP play/seek actions must use the current engine and position; cover via existing controls wiring review.
- User can resize and drag the PiP window; cover through JavaFX stage configuration and manual GUI verification if available.

---

### Task 1: Add PiP entry and floating player lifecycle

**Files:**
- Modify: `app/src/main/kotlin/com/lagradost/cloudstream3/linux/ui/BuiltinPlayer.kt`
- Modify: `app/src/main/resources/ui/theme.css`

**Interfaces:**
- Consumes: `ActivePlayer`, `PlayerEngine`, `AppWindow.enterPlayer(Node)`, `AppWindow.exitPlayer(Node)`.
- Produces: private `enterPip()`, `returnFromPip(pause: Boolean)`, and PiP stage ownership in `BuiltinPlayer`.

- [x] Add a PiP icon button to `BuiltinPlayer`'s top/control row with tooltip `Picture in picture`.
- [x] Implement a secondary undecorated, always-on-top, resizable JavaFX stage that hosts the existing `BuiltinPlayer` surface; set a compact initial size and allow native window dragging/resizing.
- [x] Add compact PiP controls with auto-hide, close/open-in-player actions at top right, and back 10 s, play/pause, and forward 10 s at bottom. Reuse existing `skip`, `togglePause`, and play-state listeners.
- [x] On PiP close, pause through the current engine, close the PiP stage, and reattach the same player to the main app window without disposing it.
- [x] On expand, reattach the same player to the main app window without pausing; preserve the main window's fullscreen state and let its existing fullscreen control work.
- [x] Ensure `quit`/`finish` closes any PiP stage and restores app layers before releasing the engine.
- [x] Review lifecycle for stage close, app close, source error, and playback completion; compile Kotlin and check the diff. Manual GUI verification remains outstanding.
