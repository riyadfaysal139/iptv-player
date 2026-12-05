"""Pick up the first subtitle on offer when a stream carries none.

VLSub's manual flow is two searches: fingerprint the file, and if that finds
nothing (providers re-encode, so the fingerprint is rarely in the index) search
by name. This does the same pair automatically and takes the first result,
which is the one the dialog would have offered at the top anyway.

Deliberately best-effort. A wrong subtitle is a two-second fix from the SUBS
menu, so the only unacceptable outcome is getting in the way: every failure
here is silent, and nothing is fetched when the stream already has subtitles.

Kept free of Qt so the parts worth testing - the query, the choice, the order
of the two searches - can be tested without a display.
"""

from __future__ import annotations

import re

from .subtitles import (BACKEND_REST, LANGUAGES, SubtitleError, hash_any)

# "Show — S01E02" is how the title bar names an episode. The name search wants
# the show alone; season and episode travel as their own criteria. The dash is
# optional because some listings write "Show S01E02".
_EPISODE_SUFFIX = re.compile(
    r"\s*(?:[—–\-]\s*)?S\d{1,2}\s*[EEx]\d{1,3}\s*$", re.IGNORECASE)

DEFAULT_ENABLED = True


def enabled(db) -> bool:
    """Is automatic pickup on? On unless the user turned it off."""
    try:
        return db.get_bool("subtitle_auto", DEFAULT_ENABLED)
    except Exception:
        return DEFAULT_ENABLED


def show_title(title: str) -> str:
    """The show name to search for, given the title bar's text."""
    text = (title or "").strip()
    stripped = _EPISODE_SUFFIX.sub("", text).strip()
    return stripped or text


def languages_for(db) -> list[str]:
    """The preferred languages, in the code the chosen backend wants.

    The dialog stores language *labels* ("Bengali"), so they are mapped back
    through the same table its combo boxes are built from. Defaults to English
    rather than searching every language, which would pick whatever had the
    most downloads regardless of what the user reads.
    """
    try:
        wanted = [db.get_setting("subtitle_language", "") or "",
                  db.get_setting("subtitle_language2", "") or ""]
        rest = (db.get_setting("subtitle_backend", "") or "") == BACKEND_REST
    except Exception:
        return ["eng"]
    index = 1 if rest else 0        # REST wants ISO 639-1, VLSub 639-2/B
    by_label = {label: (iso3, iso2) for label, iso3, iso2 in LANGUAGES}
    codes = []
    for label in wanted:
        pair = by_label.get(label.strip())
        if pair and pair[index] not in codes:
            codes.append(pair[index])
    return codes or ["eng"]


def choose(results):
    """The first result worth downloading, or None.

    `VLSubClient._search` already sorts exact fingerprint matches ahead of the
    rest and then by download count, so taking the head of that list is the
    same choice the dialog would put on top of the list.
    """
    for result in results or []:
        if getattr(result, "ref", ""):
            return result
    return None


def fetch(client, *, url: str = "", query: str = "", season: int = 0,
          episode: int = 0, languages=(), dest_dir, base_name: str):
    """Find the best subtitle and save it. Returns (path, how, result).

    `how` names which of the two searches paid off, for the status line - it is
    the difference between "an exact match for this file" and "the first thing
    that matched the name", and only the user can judge the second.
    """
    results = []
    if url:
        try:
            moviehash, size = hash_any(url)
            results = client.search_hash(moviehash, size, languages)
        except (SubtitleError, OSError):
            # An unhashable stream is the normal case, not an error worth
            # reporting: the name search is the fallback either way.
            results = []
        except Exception:
            results = []

    how = "fingerprint"
    if not results:
        if not (query or "").strip():
            raise SubtitleError("Nothing to search for.")
        results = client.search_name(query, season, episode, languages)
        how = "name"

    picked = choose(results)
    if picked is None:
        raise SubtitleError(
            "No subtitle found by fingerprint or by name."
            if how == "name" else "No subtitle found."
        )
    path = client.download(picked, dest_dir, base_name)
    return path, how, picked
