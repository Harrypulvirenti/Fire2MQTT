"""Curated per-app state detection rules for Fire TV.

Rule list format is intentionally compatible with python-androidtv's
state_detection_rules schema to enable upstream PR contribution.

Each list is evaluated in order:
  - A plain string ("idle", "standby", "off", "playing", "paused") is an unconditional fallback.
    ("standby" is kept for format compatibility; the media player reports it as "off".)
  - A dict {"<state>": {<conditions>}} matches only when ALL conditions are satisfied.
    Supported condition keys: media_session_state (int), audio_state (str), wake_lock_size (int).

media_session_state integers mirror Android PlaybackState.STATE_*:
  0 = None/unknown, 1 = STOPPED, 2 = PAUSED, 3 = PLAYING
"""
from __future__ import annotations

from .apps import canonical_package

CURATED_RULES: dict[str, list] = {
    # ── Crunchyroll ──────────────────────────────────────────────────────
    # Verified by direct dumpsys media_session observation.
    "com.crunchyroll.crunchyroid": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Netflix ──────────────────────────────────────────────────────────
    "com.netflix.ninja": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Prime Video ──────────────────────────────────────────────────────
    # Prime multiplexes ads + content through one MediaSession and churns it
    # (BUFFERING→NONE→STOPPED→PLAYING) every few tenths of a second at title
    # start and ad boundaries; it never populates a title. The sub-second
    # flicker is smoothed by media_player.py's state debounce, not here.
    "com.amazon.avod.thirdpartyclient": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── F1 TV ─────────────────────────────────────────────────────────────
    # F1 TV publishes no MediaSession at all, so media_session_state never
    # leaves 0. Fall back to audio_state (active audio playback) instead:
    # "playing" while audio is producing, "idle" otherwise. Pause can't be
    # distinguished from stop via audio playback, so there's no "paused" rule.
    "com.formulaone.production": [
        {"playing": {"audio_state": "playing"}},
        "idle",
    ],

    # ── YouTube (Fire TV edition) ─────────────────────────────────────────
    # YouTube sets state=3 during buffering; media_player.py's state debounce
    # coalesces very-short playing→paused→playing cycles into "playing".
    "com.amazon.firetv.youtube": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Disney+ ──────────────────────────────────────────────────────────
    "com.disney.disneyplus": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Jellyfin ─────────────────────────────────────────────────────────
    # Jellyfin's Android TV app registers no MediaSession (seen on 0.19.10), so
    # fall back to audio_state when there's no session state to go on.
    "org.jellyfin.androidtv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        {"playing": {"audio_state": "playing"}},
        "idle",
    ],

    # ── Plex ─────────────────────────────────────────────────────────────
    # Same sessionless shape as Jellyfin on some builds: audio_state fallback.
    "com.plexapp.android": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        {"playing": {"audio_state": "playing"}},
        "idle",
    ],

    # ── Emby ─────────────────────────────────────────────────────────────
    "tv.emby.embyatv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Spotify ──────────────────────────────────────────────────────────
    "com.spotify.music": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Twitch ───────────────────────────────────────────────────────────
    # Twitch live streams have no "paused" state, only playing or stopped.
    "tv.twitch.android.app": [
        {"playing": {"media_session_state": 3}},
        "idle",
    ],

    # ── Max (HBO) ────────────────────────────────────────────────────────
    "com.hbo.hbonow": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Apple TV ────────────────────────────────────────────────────────
    "com.apple.atve.amazon.appletv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Kodi ────────────────────────────────────────────────────────────
    "org.xbmc.kodi": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Wholphin (unofficial Jellyfin client) ───────────────────────────
    # Verified by direct dumpsys media_session observation on 1.0.2.
    # Session disappears entirely when backing out of the player.
    "com.github.damontecres.wholphin": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Nuvio ────────────────────────────────────────────────────────────
    # Built on Media3/ExoPlayer; assumed to follow the standard MediaSession
    # convention like most other curated apps. Not yet verified via dumpsys.
    "com.nuvio.tv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Dream Player (Enigma2 / Dreambox receiver client) ────────────────
    # Assumed to follow the standard MediaSession convention. Not yet
    # verified via dumpsys; requested in issue #36.
    "de.cyberdream.dreamepg.tv.player": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],

    # ── Mediaset Infinity / RaiPlay ──────────────────────────────────────
    # Assumed to follow the standard MediaSession convention. Not yet
    # verified via dumpsys; requested in issue #74.
    "it.mediaset.infinitytv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],
    "it.rainet.androidtv": [
        {"playing": {"media_session_state": 3}},
        {"paused": {"media_session_state": 2}},
        "idle",
    ],
}

# Fallback for any foreground package that isn't in CURATED_RULES (and has no user
# override). Most media apps that publish a MediaSession follow this same
# playing=3/paused=2 convention, so this gives partial support to uncurated apps
# instead of leaving them stuck at "idle".
DEFAULT_RULES: list = [
    {"playing": {"media_session_state": 3}},
    {"paused": {"media_session_state": 2}},
    "idle",
]


def rules_for(package: str, user_rules: dict) -> list:
    """Rules for ``package``: a user override, else the curated rule, else DEFAULT_RULES.

    Aliases (e.g. a Fire-TV-specific build) resolve to the canonical package the curated rules
    and user overrides are keyed by, so detection still works for them.
    """
    canonical = canonical_package(package)
    if canonical in user_rules:
        return user_rules[canonical]
    return CURATED_RULES.get(canonical, DEFAULT_RULES)
