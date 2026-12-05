"""Runs the automatic subtitle lookup off the UI thread.

The network work itself lives in `core.autosub`, which knows nothing about Qt;
this is only the `QThread` wrapper, matching the shape `ui.subtitle_dialog`
already uses for its searches and downloads.
"""

from __future__ import annotations

from PySide6.QtCore import QObject, QThread, Signal

from core import autosub
from core.subtitles import SubtitleError


class _FetchWorker(QObject):
    """One lookup: fingerprint, then name, then download the first hit."""

    done = Signal(str, str, str)     # path, how, error

    def __init__(self, client, *, url: str, query: str, season: int, episode: int,
                 languages, dest_dir, base_name: str):
        super().__init__()
        self.client = client
        self.url = url
        self.query = query
        self.season = season
        self.episode = episode
        self.languages = languages
        self.dest_dir = dest_dir
        self.base_name = base_name

    def run(self):
        try:
            path, how, _result = autosub.fetch(
                self.client, url=self.url, query=self.query, season=self.season,
                episode=self.episode, languages=self.languages,
                dest_dir=self.dest_dir, base_name=self.base_name,
            )
            self.done.emit(str(path), how, "")
        except SubtitleError as exc:
            self.done.emit("", "", str(exc))
        except Exception as exc:
            self.done.emit("", "", f"{type(exc).__name__}: {exc}")


class AutoSubtitle(QObject):
    """Fetches a subtitle once per title when a stream arrives without one.

    Kept deliberately quiet. It never opens a dialog and never blocks: the
    worst case is a subtitle that has to be swapped out from the SUBS menu,
    which the user asked to be able to do anyway.
    """

    fetched = Signal(str, str)       # path, how
    failed = Signal(str)             # reason, for the status bar

    def __init__(self, parent, db, dest_dir):
        super().__init__(parent)
        self.db = db
        self.dest_dir = dest_dir
        self._thread = None
        self._worker = None
        self._tried = set()          # titles already attempted, so no repeats
        self._current = None

    # ----------------------------------------------------------- lifecycle

    def reset(self):
        """Forget what has been tried - a new session starts clean."""
        self._tried.clear()

    def attempt(self, title: str, *, url: str = "", has_subtitles: bool = False,
                season: int = 0, episode: int = 0, live: bool = False) -> bool:
        """Look for a subtitle for `title`, unless there is a reason not to.

        Returns True when a lookup was started, so callers (and tests) can tell
        "declined" from "in progress".
        """
        if not autosub.enabled(self.db):
            return False
        if live or has_subtitles:
            return False
        query = autosub.show_title(title)
        if not query:
            return False

        key = (query.lower(), int(season or 0), int(episode or 0))
        if key in self._tried:
            return False
        if self._thread is not None and self._thread.isRunning():
            return False
        self._tried.add(key)

        from ui.subtitle_dialog import make_client   # late: pulls in Qt widgets

        base_name = f"{query} S{season:02d}E{episode:02d}" if season or episode else query
        safe = "".join(c for c in base_name if c not in '\\/:*?"<>|').strip() or "subtitle"

        self._thread = QThread(self)
        self._worker = _FetchWorker(
            make_client(self.db), url=url, query=query,
            season=int(season or 0), episode=int(episode or 0),
            languages=autosub.languages_for(self.db),
            dest_dir=self.dest_dir, base_name=safe,
        )
        self._worker.moveToThread(self._thread)
        self._thread.started.connect(self._worker.run)
        self._worker.done.connect(self._done)
        self._worker.done.connect(self._thread.quit)
        self._thread.start()
        return True

    def _done(self, path: str, how: str, error: str):
        if error or not path:
            self.failed.emit(error or "no subtitle found")
            return
        self.fetched.emit(path, how)

    def shutdown(self):
        if self._thread is not None and self._thread.isRunning():
            self._thread.quit()
            self._thread.wait(3000)
