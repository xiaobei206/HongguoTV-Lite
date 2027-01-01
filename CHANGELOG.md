# Release notes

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
