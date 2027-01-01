# Release notes

## v0.1.11 — 2027-01-01

- Redesign the Lite home screen as a full-screen two-column dashboard combining the pairing code, connection status, tools, and up to 30 watch-history cards.
- Add a default-focused continue-watching card, clearer episode/progress labels, and progress bars for saved watch history.
- Upgrade the bottom playback HUD with a full-width gradient scrim, larger controls, live playback status/time, and a continuously updated progress bar.
- Rebuild Diagnostics as a full-screen two-column layout with category controls and a full-height terminal log; restore the compact playback diagnostic summary.

## v0.1.10 — 2027-01-01

- Fix AUTO aspect-ratio handling for portrait short dramas by deriving the viewport from source metadata and the container format instead of trusting malformed decoder output.
- Recalculate video geometry on format changes, seamless episode transitions, and player resets; switch to TextureView only when an unapplied quarter-turn rotation requires it.
- Fix the playback HUD getting stuck on a black screen after playback ends/fails, keep TV key down/up events paired, and refresh the current episode in the open HUD.
- Recover handoff mDNS registration after TCP listener failure, restore immersive mode after dialogs, and guard update UI callbacks against Activity teardown.
- Add video geometry to the diagnostic report, harden Android 5/6 APK installer cache permissions, and expand aspect-ratio regression tests.

## v0.1.9 — 2027-01-01

- Fix vertical short-drama presentation by explicitly using the same PlayerView layout and fit resize mode as Next in automatic mode.
- Wire the playback HUD's aspect-ratio control to the actual centered video viewport: automatic/original, 9:16, 16:9, 4:3, and 1:1.
- Persist the selected ratio on the TV and add viewport/mode regression tests.

## v0.1.8 — 2027-01-01

- Move playback controls from the center panel to a slim, full-width bottom HUD inspired by hongguoTV-next.
- Put playback, 10-second seeking, episode navigation, speed, quality, pause screen-saver, home, and hide actions in one horizontally scrollable remote-friendly row.
- Restore the centered panel geometry when leaving playback controls so home, history, and diagnostics keep their existing layout.

## v0.1.7 — 2027-01-01

- Fix the Kotlin type-inference error in the handoff acknowledgement polling loop; keep the timeout and terminal playback states explicitly typed.
- Carry forward the v0.1.6 Lite handoff fix: verify the active transfer against ExoPlayer's live playback state, keep false success acknowledgements out, and publish v1-compatible capability and acknowledgement aliases.

## v0.1.6 — 2027-01-01

- Harden the playback acknowledgement path by confirming the active transfer against both the model state and ExoPlayer's live `isPlaying` signal.
- Keep failures and cancellations tied to the current transfer; do not report success merely because a request was received.
- Align device-info capability metadata with the actual v1 `play` / `play_ack` contract and include snake_case aliases alongside the existing camelCase acknowledgement fields.
- Add protocol regression assertions for device-info capabilities and play acknowledgement identity fields.

## v0.1.5 — 2027-01-01

- Replace the full-screen-height playback option grid with a compact TV HUD.
- Cycle playback speed and available quality from single controls, keeping the overlay small and remote-friendly.
- Make Back close the HUD first and then return to the Lite home screen on the next press; add a direct “返回首页” control.

## v0.1.2 — 2027-01-01

- Build against the latest `xiaobei206/openhongguo` fork, v1.1.4 (`9ff5738d`).
- Restore TV remote controls for play/pause, 10-second seeking, previous/next episode, and back/menu behavior.
- Add a high-contrast focus ring and focus animation to buttons, history items, and debug switches.
- Add a TV-side playback history with resume positions, and persist progress periodically.
- Keep playback managed by MediaSession across Activity lifecycle transitions and allow an accepted handoff to finish its acknowledgement.
- Prevent playback-state refreshes from immediately hiding a manually opened menu.

## v0.1.3 — 2027-01-01

- Build and verify against the latest `xiaobei206/openhongguo` fork, v1.1.4 (`9ff5738d`).
- Add a dedicated full-screen playback menu opened by the remote's confirm key or Back key.
- Add play/pause, 10-second seek, previous/next episode, 1×–3× speed controls, and a quality selector limited to qualities available from the current episode.
- Keep remote focus visible and stable while navigating, changing speed, or changing quality; replace diagnostic toggles with high-contrast remote-selectable controls.
- Refresh the current quality after the new stream starts while preserving focus.
- Keep TV playback history and periodic resume-progress persistence, and protect accepted handoff replies across Activity lifecycle changes.

## v0.1.4 — 2027-01-01

- Add a dedicated, scrollable playback menu for TV remotes: confirm/Back opens it; choose play/pause, 10-second seek, previous/next episode, 1×–3× speed, and the currently available video qualities.
- Keep focus visible and stable after changing speed, quality, or screen-awake settings; highlight the actual active quality.
- Add a persistent “防电视屏保/休眠” setting and apply keep-screen-on to the Activity window, root view, and video view while playing or when the pause-awake preference is enabled.
- Keep TV playback history and periodic resume-progress persistence.
- Build and test against the pinned maintained `xiaobei206/openhongguo` v1.1.4 commit (`9ff5738d`).
