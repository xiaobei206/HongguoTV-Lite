# Release notes

## v0.1.2 — 2027-01-01

- Build against the latest `xiaobei206/openhongguo` fork, v1.1.4 (`9ff5738d`).
- Restore TV remote controls for play/pause, 10-second seeking, previous/next episode, and back/menu behavior.
- Add a high-contrast focus ring and focus animation to buttons, history items, and debug switches.
- Add a TV-side playback history with resume positions, and persist progress periodically.
- Keep playback managed by MediaSession across Activity lifecycle transitions and allow an accepted handoff to finish its acknowledgement.
- Prevent playback-state refreshes from immediately hiding a manually opened menu.
