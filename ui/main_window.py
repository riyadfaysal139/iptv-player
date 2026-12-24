"""Main window: categories | items | video, with TV/Movies/Series tabs.

The video pane is not there at first. Browsing is what the window is for until
you double-click something, so the catalog opens across the whole width and the
player slides in beside it on play, then folds away again when playback stops.
"""

from __future__ import annotations

import os
import json
import subprocess
import sys
import time
from pathlib import Path

from PySide6.QtCore import (
    QEvent, QObject, QPoint, QRect, QSize, Qt, QThread, QTimer, Signal,
)
from PySide6.QtGui import QAction, QCursor, QKeySequence, QShortcut, QWindow
from PySide6.QtWidgets import (
    QAbstractSpinBox, QApplication, QComboBox, QDialog, QFrame, QHBoxLayout,
    QInputDialog, QLabel, QLineEdit, QListView, QMainWindow, QMenu, QMessageBox,
    QPlainTextEdit, QProgressBar, QPushButton, QSplitter, QStackedWidget,
    QTabBar, QTextEdit, QVBoxLayout, QWidget,
)

from core import playlists as playlists_mod
from core import sync as sync_mod
from core import vlc_setup
from core.db import Database, fold
from core.downloads import DownloadManager, STATUS_DONE
from core.playlists import PlaylistStore, TYPE_XTREAM, scheduled_sync_due
from ui.autosub import AutoSubtitle
from ui import icons
from ui.category_tree import CategoryTree, build_groups
from ui.downloads_panel import DownloadsPanel
from ui.effects_dialog import EffectsDialog, load_saved_effects
from ui.home_page import (
    MAX_TOTAL_RAILS, PAGE_SIZE, HomePage, home_sections, is_pinned,
    more_sections, pin_keys, pin_rail, save_order, unpin_rail,
)
from ui.models import (
    ROLE_ITEM, ROLE_KIND, CatalogModel, ChannelDelegate, ImageCache, PosterDelegate,
)
from ui.player_widget import PlayerWidget
from ui.playlist_dialog import PlaylistEditor, PlaylistManager
from ui.search_page import SearchPage, search_catalog
from ui.series_page import SeriesPage, episode_caption, next_episode
from ui.subtitle_dialog import SubtitleDialog
from ui.fullscreen_drawer import FullscreenDrawer
from ui.edge_strips import EdgeStrips
from core.db import app_dir
from core.streamcache import DEFAULT_LIMIT_GB, StreamCache

TABS = [("live", "TV"), ("movie", "Movies"), ("series", "Series")]
EXPIRY_WARN_DAYS = 7
EPG_CACHE_SECONDS = 300        # now/next only moves every half hour
RESOLVED_TTL_SECONDS = 45      # CDN tokens verified good at 25 s; stay well inside
PREFETCH_DELAY_MS = 180        # let arrow-key scrolling settle before resolving
SEEK_STEP_SECONDS = 10         # VLC's short jump, on the left/right arrows
VOLUME_STEP = 5                # matches the wheel step over the volume slider
FULLSCREEN_BAR_OPACITY = 0.74  # the floating bar lets the picture show through
PIP_WIDTH = 560                # the main row of the bar needs ~490px to fit
PIP_MARGIN = 24
# What the splitter opens the video pane at. The docked transport bar's minimum
# is 522px and it lives in this pane, so anything below that is silently widened
# by Qt — measured, which is why this is not the 510 the layout used to ask for.
PLAYER_PANE_WIDTH = 540
MIN_MIDDLE_WIDTH = 260         # a poster column plus its scrollbar
MIN_LEFT_WIDTH = 180           # enough for a category name
SIDEBAR_WIDTH = 330            # what the category pane opens at
PLAYER_HIDE_DELAY_MS = 400     # past SWITCH_DEBOUNCE_MS, so a queued switch wins
UP_NEXT_SECONDS = 10           # Netflix's countdown, near enough


def pip_rect(screen, width: int = PIP_WIDTH, margin: int = PIP_MARGIN):
    """Bottom-right 16:9 box inside `screen`, as (x, y, w, h).

    `screen` is (x, y, w, h) of the available desktop area. Kept pure and free
    of Qt so the corner arithmetic can be tested without a display, the same
    way `clamp_seek` is.
    """
    sx, sy, sw, sh = (int(v) for v in screen)
    width = max(160, min(int(width), sw))
    height = int(round(width * 9 / 16))
    if height > sh:                       # a very short screen wins over 16:9
        height = sh
        width = min(width, int(round(height * 16 / 9))) or width
    margin = max(0, int(margin))
    # Shrink the margin rather than push the window off the screen edge.
    margin_x = min(margin, max(0, sw - width))
    margin_y = min(margin, max(0, sh - height))
    return (sx + sw - width - margin_x, sy + sh - height - margin_y, width, height)


def reveal_sizes(current, want: int = PLAYER_PANE_WIDTH,
                 min_middle: int = MIN_MIDDLE_WIDTH,
                 min_left: int = MIN_LEFT_WIDTH):
    """Splitter widths for [categories, items, video] when the video comes back.

    Hiding a splitter child is not symmetric: its width goes to the items pane
    and does not return on its own. `current` is what the splitter reports while
    the video is collapsed, so its total is all the width there is — the video's
    share is taken out of the items pane, the one that absorbed it, and only out
    of the categories pane once items has given all it can spare.

    Pure and free of Qt so the arithmetic can be tested without a display, the
    same way `pip_rect` is.
    """
    left, middle = (max(0, int(v)) for v in current[:2])
    want = max(0, int(want))
    from_middle = min(want, max(0, middle - min_middle))
    from_left = min(want - from_middle, max(0, left - min_left))
    # A window with nothing to spare gets whatever is left rather than a clamp
    # failure: every width stays >= 0 and the total is preserved.
    return [left - from_left, middle - from_middle, from_middle + from_left]


class SyncWorker(QObject):
    progress = Signal(str, int)
    finished = Signal(object)

    def __init__(self, db_path, playlist):
        super().__init__()
        self.db_path = db_path
        self.playlist = playlist
        self._cancel = False

    def cancel(self):
        self._cancel = True

    def run(self):
        # A worker thread needs its own connection.
        db = Database(self.db_path)
        syncer = sync_mod.Syncer(
            db,
            progress=lambda m, p: self.progress.emit(m, p),
            should_cancel=lambda: self._cancel,
        )
        result = syncer.run(self.playlist)
        db.close()
        self.finished.emit(result)


class EpisodeWorker(QObject):
    finished = Signal(object, str)

    def __init__(self, db_path, playlist, series_id):
        super().__init__()
        self.db_path = db_path
        self.playlist = playlist
        self.series_id = series_id

    def run(self):
        db = Database(self.db_path)
        try:
            sync_mod.fetch_episodes(db, self.playlist, self.series_id)
            self.finished.emit(self.series_id, "")
        except Exception as exc:
            self.finished.emit(self.series_id, str(exc))
        finally:
            db.close()


class _BackgroundJob(QObject):
    """Runs one callable on a worker thread and emits the result.

    Used for the two things that used to block the GUI on a channel click: the
    EPG fetch (measured at 525 ms) and the portal redirect resolve (~700 ms).
    """

    done = Signal(object, object)   # (token, result) - result is None on failure

    def __init__(self, token, fn):
        super().__init__()
        self.token = token
        self._fn = fn

    def run(self):
        try:
            result = self._fn()
        except Exception:
            result = None
        self.done.emit(self.token, result)


class ThreadedTask:
    """Owns a QThread + worker pair and keeps them alive until finished.

    Without holding these references Python garbage-collects the QThread
    mid-flight and Qt aborts the process.
    """

    _live: set = set()

    @classmethod
    def run(cls, parent, token, fn, on_done):
        thread = QThread(parent)
        worker = _BackgroundJob(token, fn)
        worker.moveToThread(thread)
        holder = (thread, worker)
        cls._live.add(holder)
        thread.started.connect(worker.run)
        worker.done.connect(on_done)
        worker.done.connect(thread.quit)
        thread.finished.connect(lambda: cls._live.discard(holder))
        thread.start()
        return holder

    @classmethod
    def drain(cls, timeout_ms: int = 1500):
        """Let in-flight jobs finish before the app tears down.

        Qt aborts on a QThread destroyed while still running. Prev/Next can
        leave several EPG and redirect-resolve jobs in the air at once, which
        made that abort easy to hit on quit.
        """
        for thread, _worker in list(cls._live):
            try:
                thread.quit()
                thread.wait(timeout_ms)
            except RuntimeError:
                pass
        cls._live.clear()


class _BarOverlay(QWidget):
    """The floating fullscreen control bar's window.

    Reports wheel notches that none of the bar's own widgets took (the volume
    slider keeps its own), so the bar can double as the drawer's handle.
    """

    wheeled = Signal(int)

    def __init__(self):
        super().__init__(None, Qt.Tool | Qt.FramelessWindowHint
                         | Qt.WindowStaysOnTopHint | Qt.WindowDoesNotAcceptFocus)

    def paintEvent(self, event):
        # A QWidget *subclass* gets no stylesheet background for free — Qt only
        # paints it for a plain QWidget. Without this the glass tint (and the
        # old opaque panel) silently vanish and the bar floats on nothing.
        from PySide6.QtGui import QPainter
        from PySide6.QtWidgets import QStyle, QStyleOption

        option = QStyleOption()
        option.initFrom(self)
        painter = QPainter(self)
        self.style().drawPrimitive(QStyle.PE_Widget, option, painter, self)

    def wheelEvent(self, event):
        delta = event.angleDelta().y()
        if delta:
            self.wheeled.emit(delta)
        event.accept()


class MainWindow(QMainWindow):
    def __init__(self, db: Database):
        super().__init__()
        self.db = db
        self.store = PlaylistStore(db)

        # Where credentials live: the OS keychain by default, or an obfuscated
        # table in this database when the keychain's unlock prompt is unwanted.
        # Applied before anything reads a password.
        pref = self.db.get_setting("credential_store", "")
        if pref == "local" or (not pref and not playlists_mod._KEYRING_OK):
            playlists_mod.use_local_store(self.db)

        self.playlist = self.store.active()
        self.kind = "live"
        self.images = ImageCache(self)
        # Every poster's heart asks this: (kind, stream_id) in the favourites
        # table, cached and refreshed on each toggle and playlist change.
        self._favourite_keys = set()
        CatalogModel.favourite_lookup = staticmethod(
            lambda kind, stream_id: (kind, stream_id) in self._favourite_keys)
        # The play-through disk cache. Its HTTP server only starts on first use.
        self.stream_cache = StreamCache(
            app_dir() / "stream-cache",
            self.db.get_int("stream_cache_limit_gb", DEFAULT_LIMIT_GB) * 1024 ** 3)
        self._sync_thread = None
        self._episode_thread = None
        # Series currently being refreshed in the background (cached episode
        # list shown while the new one is fetched). Kept separate from
        # _episode_thread so a stale reply can be recognised and ignored.
        self._refresh_series = set()
        self._current_item = None
        self._current_series = None
        self._counts_cache = {}
        self._client_cache = None
        self._epg_cache = {}
        self._epg_token = None
        self._resolved = {}
        self._fs_state = None
        self._fs_idle_ms = 0
        self._fs_last_cursor = None
        self._cursor_hidden = False
        self._effects_dialog = None
        self._browser_sizes = None
        self._sidebar_width = SIDEBAR_WIDTH   # what it opens back at
        self._player_width = PLAYER_PANE_WIDTH
        self._fs_overlay = None
        self._fs_drawer = None
        self._fs_chevron = None
        self._drawer_season = None      # the season the sheet is showing, if a show
        self._pip_state = None
        self._pip_hold_ms = 0
        self._current_episode = None
        # The episode list the current episode was played from, captured at
        # play time: the series page may since have been pointed at another
        # show, and next/previous must follow what is playing, not what is
        # being browsed.
        self._episode_queue = []
        self._playing_series = None      # the show the current episode is from
        self._playing_kind = None        # the kind of what is playing, not of the tab
        self._up_next = None
        self._up_next_url = ""

        # VLC-style on-screen display for volume/seek, drawn over the video.
        # Built before the UI, which connects playbackStopped to _hide_osd.
        self._osd = None
        self._osd_timer = QTimer(self)
        self._osd_timer.setSingleShot(True)
        self._osd_timer.timeout.connect(lambda: self._osd and self._osd.hide())

        self.downloads = DownloadManager(db)
        self.downloads.start()

        # Owned by the window rather than a bare QTimer.singleShot: it must die
        # with the window, since a stop arrives during close as well. Built
        # before the UI, which connects the player's stop signal to it.
        self._idle_timer = QTimer(self)
        self._idle_timer.setSingleShot(True)
        self._idle_timer.setInterval(PLAYER_HIDE_DELAY_MS)
        self._idle_timer.timeout.connect(self._hide_player_if_idle)

        self.setWindowTitle("IPTV Player")
        self.resize(1500, 880)
        self._build_ui()
        self._build_menu()

        self.images.loaded.connect(lambda _: self.list_view.viewport().update())
        self.images.loaded.connect(self._up_next_image)

        if self.playlist is None:
            QTimer.singleShot(200, self.first_run)
        else:
            self.reload_catalog()
            # The front door. After reload_catalog, because building the tab
            # puts the channel list in the pane first.
            self.open_home()
            QTimer.singleShot(600, self.maybe_auto_sync)

        self._schedule_timer = QTimer(self)
        self._schedule_timer.setInterval(60_000)
        self._schedule_timer.timeout.connect(self._check_schedule)
        self._schedule_timer.start()
        self._last_scheduled_day = None

        # Resolving the portal redirect ahead of the click is what makes
        # playback start fast; debounced so arrow-key scrolling doesn't spam it.
        self._prefetch_timer = QTimer(self)
        self._prefetch_timer.setSingleShot(True)
        self._prefetch_timer.setInterval(PREFETCH_DELAY_MS)
        self._prefetch_timer.timeout.connect(self._prefetch_selected)
        sel = self.list_view.selectionModel()
        if sel is not None:
            sel.currentChanged.connect(lambda *_: self._prefetch_timer.start())

        # Polls the pointer while fullscreen so the controls can auto-hide.
        # The title bar's maximize button is read as "give me the whole
        # screen": the window goes properly fullscreen (no frame, no panel).
        # F11 / Esc / the View menu bring it back. Programmatic maximize
        # calls (restoring after video fullscreen or PiP) mute the hook.
        self._app_fullscreen = False
        self._state_hook_muted = False
        self._shown_at = time.monotonic()
        # Screen-edge helpers for app fullscreen: window buttons at the top,
        # the way to the taskbar at the bottom. Polled like the video bar is.
        self._edges = None
        self._edge_pos = None       # last pointer position seen in a mouse event
        self._edge_timer = QTimer(self)
        self._edge_timer.setInterval(120)
        self._edge_timer.timeout.connect(self._edge_tick)
        self._fs_timer = QTimer(self)
        self._fs_timer.setInterval(400)
        self._fs_timer.timeout.connect(self._fs_tick)

        # Player keys are filtered at the application level so a focused list,
        # tree or search box cannot swallow them first. See eventFilter().
        QApplication.instance().installEventFilter(self)

        # Straight to a section: Ctrl+1 Home, Ctrl+2 TV, Ctrl+3 Movies, Ctrl+4 Series.
        for combo, action in (("Ctrl+1", self.open_home), ("Ctrl+2", lambda: self._go_tab(0)),
                              ("Ctrl+3", lambda: self._go_tab(1)), ("Ctrl+4", lambda: self._go_tab(2))):
            shortcut = QShortcut(QKeySequence(combo), self)
            shortcut.setContext(Qt.ApplicationShortcut)
            shortcut.activated.connect(action)

        # Tell the phone remote where we are, so its buttons can follow the screen.
        self._reported_state = None
        self._state_timer = QTimer(self)
        self._state_timer.timeout.connect(self._report_state)
        self._state_timer.start(400)
        self._seek_seen = -1
        self._seek_timer = QTimer(self)
        self._seek_timer.timeout.connect(self._phone_seek)
        self._seek_timer.start(150)

    SEEK_FILE = "/tmp/iptv-player-seek.json"

    def _phone_seek(self):
        """The phone remote dragged its progress bar: jump there."""
        try:
            with open(self.SEEK_FILE) as f:
                cmd = json.load(f)
            if cmd["n"] == self._seek_seen:
                return
            self._seek_seen = cmd["n"]
            if time.time() - os.path.getmtime(self.SEEK_FILE) < 5 and self.player.available and self.player.has_media:
                self.player.seek_fraction(float(cmd["f"]))
                self.player.refresh_now()
        except Exception:
            pass

    STATE_FILE = "/tmp/iptv-player-state.json"

    def _report_state(self):
        """Write {"playing", "section"} for the remote whenever either changes (and as a heartbeat)."""
        try:
            playing = bool(self.player.available and self.player.has_media)
            if self.home_open:
                section = "home"
            elif self.search_open:
                section = "search"
            elif self.series_open:
                section = "series"
            else:
                section = {"live": "tv", "movie": "movies", "series": "series"}.get(self.kind, "tv")
            state = {"playing": playing, "section": section}
            if playing:
                length = self.player.duration_secs()
                state.update(pos=self.player.position_secs(), len=length, title=self.player.current_title or "",
                             seekable=bool(getattr(self.player, "_seekable", False)) and length > 0)
            self._state_beat = getattr(self, "_state_beat", 0) + 1
            if state == self._reported_state and self._state_beat % 5:
                return
            self._reported_state = state
            tmp = self.STATE_FILE + ".tmp"
            with open(tmp, "w") as f:
                json.dump(state, f)
            os.replace(tmp, self.STATE_FILE)
        except Exception:
            pass

    # ------------------------------------------------------------------ ui

    def _build_ui(self):
        # The series page and the master search render into the items pane
        # rather than over the whole window, so the video can sit beside them
        # and stay there. A sibling in the splitter never covers libVLC's native
        # view; only something painting *over* it does, which is still why the
        # fullscreen control bar is a window of its own.
        central = QWidget()
        self.setCentralWidget(central)
        outer = QVBoxLayout(central)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        # top bar: playlist switcher + tabs
        top = QWidget()
        self._top_bar = top
        top_layout = QHBoxLayout(top)
        top_layout.setContentsMargins(10, 6, 10, 0)
        self.playlist_button = QPushButton("No playlist")
        self.playlist_button.clicked.connect(self.open_playlists)
        self.playlist_button.setFlat(True)
        top_layout.addWidget(self.playlist_button)

        self.account_label = QLabel("")
        self.account_label.setObjectName("statusNote")
        top_layout.addWidget(self.account_label)
        top_layout.addStretch(1)

        # The navigation sits in the middle of the bar as a row of pills, the
        # one you are on filled white: search, Home, TV, Movies, Series.
        nav = QWidget()
        nav.setObjectName("navBar")
        nav_layout = QHBoxLayout(nav)
        nav_layout.setContentsMargins(6, 3, 6, 3)
        nav_layout.setSpacing(4)

        self.search_button = QPushButton()
        self.search_button.setObjectName("masterSearchButton")
        self.search_button.setIcon(icons.icon("search", 19))
        self.search_button.setIconSize(QSize(19, 19))
        self.search_button.setFixedSize(36, 32)
        self.search_button.setCursor(Qt.PointingHandCursor)
        self.search_button.setFocusPolicy(Qt.NoFocus)
        self.search_button.setToolTip("Search everything  (Ctrl+F)")
        self.search_button.clicked.connect(self.open_search)
        nav_layout.addWidget(self.search_button)

        self.home_button = QPushButton("Home")
        self.home_button.setObjectName("navPill")
        self.home_button.setCursor(Qt.PointingHandCursor)
        self.home_button.setFocusPolicy(Qt.NoFocus)
        self.home_button.setToolTip("Home")
        self.home_button.clicked.connect(self.open_home)
        nav_layout.addWidget(self.home_button)

        self.tab_bar = QTabBar()
        self.tab_bar.setObjectName("navTabs")
        self.tab_bar.setDrawBase(False)
        self.tab_bar.setExpanding(False)
        for _, label in TABS:
            self.tab_bar.addTab(label)
        self.tab_bar.currentChanged.connect(self._tab_changed)
        # currentChanged does not fire for a click on the tab already selected,
        # which used to be harmless — you were looking at that list anyway. Now
        # the homepage can be in the pane with the tab dimmed to say so, and
        # clicking it has to take you there.
        self.tab_bar.tabBarClicked.connect(self._tab_clicked)
        nav_layout.addWidget(self.tab_bar)
        top_layout.addWidget(nav)
        top_layout.addStretch(1)
        outer.addWidget(top)

        # Remote-control navigation: arrows can reach the pills above (see
        # _nav_*). The ring is a child of the nav bar so it follows the layout.
        self._nav_widget = nav
        self._nav_index = None
        self._nav_ring = QFrame(nav)
        self._nav_ring.setStyleSheet(
            "border: 2px solid #ffffff; border-radius: 9px; background: transparent;")
        self._nav_ring.setAttribute(Qt.WA_TransparentForMouseEvents)
        self._nav_ring.hide()

        splitter = QSplitter(Qt.Horizontal)
        self._splitter = splitter
        outer.addWidget(splitter, 1)

        # ---- left: categories
        left = QWidget()
        self._left_pane = left
        left_layout = QVBoxLayout(left)
        left_layout.setContentsMargins(0, 6, 0, 0)
        left_layout.setSpacing(0)
        self.category_search = QLineEdit()
        self.category_search.setPlaceholderText("Search Category")
        self.category_search.setClearButtonEnabled(True)
        self.category_search.textChanged.connect(self._category_filter)
        left_layout.addWidget(self.category_search)
        self.tree = CategoryTree()
        self.tree.nodeSelected.connect(self.on_node_selected)
        self.tree.pinToggled.connect(self.toggle_home_pin)
        self.tree.menuRequested.connect(self._category_menu)
        left_layout.addWidget(self.tree, 1)
        splitter.addWidget(left)

        # ---- middle: items (stacked with downloads + episodes)
        middle = QWidget()
        self._middle_pane = middle
        middle_layout = QVBoxLayout(middle)
        middle_layout.setContentsMargins(0, 6, 0, 0)
        middle_layout.setSpacing(0)
        self.item_search = QLineEdit()
        self.item_search.setPlaceholderText("Search Channels")
        self.item_search.setClearButtonEnabled(True)
        self.item_search.textChanged.connect(self._schedule_item_filter)
        middle_layout.addWidget(self.item_search)

        self.stack = QStackedWidget()
        self.model = CatalogModel(self)
        self.list_view = QListView()
        self.list_view.setModel(self.model)
        self.list_view.setUniformItemSizes(True)
        self.list_view.setVerticalScrollMode(QListView.ScrollPerPixel)
        self.list_view.setMouseTracking(True)
        self.list_view.setContextMenuPolicy(Qt.CustomContextMenu)
        self.list_view.customContextMenuRequested.connect(self._item_menu)
        self.list_view.doubleClicked.connect(self._activate_index)
        self.list_view.clicked.connect(self._clicked_index)
        self.channel_delegate = ChannelDelegate(self.images, lambda: self.model, self)
        self.poster_delegate = PosterDelegate(self.images, lambda: self.model, self)
        self.poster_delegate.favouriteToggled.connect(self.toggle_favourite)
        self.list_view.setItemDelegate(self.channel_delegate)
        self.stack.addWidget(self.list_view)

        self.downloads_panel = DownloadsPanel(self.downloads)
        self.downloads_panel.playRequested.connect(self.play_local)
        self.stack.addWidget(self.downloads_panel)

        middle_layout.addWidget(self.stack, 1)
        splitter.addWidget(middle)

        # ---- right: player + EPG
        right = QWidget()
        self._right_pane = right
        right_layout = QVBoxLayout(right)
        right_layout.setContentsMargins(0, 0, 0, 0)
        right_layout.setSpacing(0)

        self.player = PlayerWidget()
        self.autosub = AutoSubtitle(self, self.db, app_dir() / "subtitles")
        self.autosub.fetched.connect(self._subtitle_downloaded)
        self.autosub.failed.connect(self._subtitle_failed)
        self.player.errorOccurred.connect(self._on_player_error)
        self.player.playbackStarted.connect(lambda: self.downloads.set_playback_active(True))
        self.player.playbackStarted.connect(self._maybe_autosubtitle)
        self.player.playbackStopped.connect(lambda: self.downloads.set_playback_active(False))
        self.player.playbackStopped.connect(self._idle_timer.start)
        self.player.playbackStopped.connect(self._hide_osd)
        self.player.playbackStopped.connect(self.stream_cache.release)
        self.player.before_stop = self.stream_cache.release
        self.player.endReached.connect(self._on_end_reached)
        self.player.subtitlePreferenceChanged.connect(
            lambda name: self.db.set_setting("subtitle_track", name or ""))
        remembered = self.db.get_setting("subtitle_track", None)
        if remembered is not None:
            self.player.set_preferred_subtitle(remembered)
        self.player.positionChanged.connect(self._remember_position)
        self.player.fullscreenToggled.connect(self.toggle_fullscreen)
        self.player.videoClicked.connect(self._video_clicked)
        self.player.videoDoubleClicked.connect(self._video_double_clicked)
        # A click is only acted on once it is clear no second one is coming:
        # reverting a pause or a seek after the fact is unreliable, since
        # libVLC applies both asynchronously and the second toggle can read
        # the state from before the first.
        self._click_timer = QTimer(self)
        self._click_timer.setSingleShot(True)
        self._click_timer.setInterval(QApplication.doubleClickInterval())
        self._click_timer.timeout.connect(self._single_click_settled)
        self._click_x = 0.5
        self.player.surface.wheelScrolled.connect(self._on_video_wheel)
        self.player.upNextRequested.connect(self._play_up_next)
        self.player.upNextDismissed.connect(self._dismiss_up_next)
        self._connect_transport(self.player.bar)
        right_layout.addWidget(self.player, 3)

        info = QWidget()
        self._info_panel = info
        info_layout = QVBoxLayout(info)
        info_layout.setContentsMargins(12, 10, 12, 10)
        badge_row = QHBoxLayout()
        self.live_badge = QLabel("LIVE TV")
        self.live_badge.setObjectName("liveBadge")
        self.live_badge.hide()
        self.now_title = QLabel("")
        self.now_title.setObjectName("nowPlayingTitle")
        self.now_title.setWordWrap(True)
        badge_row.addWidget(self.live_badge)
        badge_row.addWidget(self.now_title, 1)
        info_layout.addLayout(badge_row)

        buttons = QHBoxLayout()
        self.subs_button = QPushButton("Subtitles…")
        self.subs_button.clicked.connect(self.open_subtitles)
        self.download_button = QPushButton("⤓ Download")
        self.download_button.clicked.connect(self.download_current)
        self.vlc_button = QPushButton("Open in VLC")
        self.vlc_button.clicked.connect(self.open_in_vlc)
        self.vlc_button.setToolTip(
            "Open this stream in the full VLC application, where the original "
            "VLSub extension is available."
        )
        self.mpv_button = QPushButton("Open in mpv")
        self.mpv_button.clicked.connect(self.open_in_mpv)
        self.mpv_button.setToolTip(
            "Open this stream in mpv, which tone-maps HDR video correctly on "
            "an SDR screen."
        )
        for button in (
            self.subs_button, self.download_button, self.vlc_button, self.mpv_button,
        ):
            buttons.addWidget(button)
        buttons.addStretch(1)
        info_layout.addLayout(buttons)
        self._build_series_page()
        self._build_search_page()
        self._build_home_page()

        self.epg_box = QVBoxLayout()
        info_layout.addLayout(self.epg_box)
        info_layout.addStretch(1)
        self._right_layout = right_layout
        right_layout.addWidget(info, 2)
        splitter.addWidget(right)

        splitter.setSizes([SIDEBAR_WIDTH, 660, PLAYER_PANE_WIDTH])
        splitter.setStretchFactor(1, 1)
        # Nothing is playing yet, so the catalog gets the whole window. Hidden
        # after setSizes so the splitter still knows the width to open it at.
        right.hide()

        self.status_progress = QProgressBar()
        self.status_progress.setMaximumWidth(180)
        self.status_progress.hide()
        self.statusBar().addPermanentWidget(self.status_progress)
        self.statusBar().showMessage("Ready")

        self._filter_timer = QTimer(self)
        self._filter_timer.setSingleShot(True)
        self._filter_timer.setInterval(250)
        self._filter_timer.timeout.connect(self.apply_item_filter)

    def _connect_transport(self, bar):
        """Hook up the parts of the control bar the application owns.

        Everything libVLC-shaped the bar does itself; what arrives here is the
        handful of actions that need to know about the catalog, the panes or
        the download queue.
        """
        bar.previousRequested.connect(lambda: self.step_item(-1))
        bar.nextRequested.connect(lambda: self.step_item(1))
        bar.recordRequested.connect(self.download_current)
        bar.playlistToggled.connect(self.toggle_browser)
        bar.pipRequested.connect(self.toggle_pip)
        bar.effectsRequested.connect(self.open_effects)
        bar.subtitleSearchRequested.connect(self.open_subtitles)
        bar.subtitleFileRequested.connect(self.open_subtitle_file)
        bar.message.connect(lambda text: self.statusBar().showMessage(text, 5000))
        # These run after the bar's own handlers, so the state is already
        # cycled by the time the value is read back for storing.
        bar.btn_loop.clicked.connect(
            lambda: self.db.set_setting("loop_mode", bar.loop_mode))
        bar.btn_shuffle.clicked.connect(
            lambda: self.db.set_setting("shuffle", "1" if bar.shuffle else "0"))
        bar.volume.sliderReleased.connect(
            lambda: self.db.set_setting("volume", str(bar.volume.value())))

    def _restore_player_state(self):
        """Bar state and saved effects, applied once the engine exists."""
        self.player.bar.restore(
            loop_mode=self.db.get_setting("loop_mode", "off") or "off",
            shuffle=self.db.get_bool("shuffle", False),
            advanced=self.db.get_bool("advanced_controls", True),
            volume=int(self.db.get_setting("volume", "85") or 85),
        )
        self.player.snapshot_dir = str(Path(self.downloads.root_dir()) / "Snapshots")
        if self.player.available:
            load_saved_effects(self.db, self.player)

    def _build_menu(self):
        bar = self.menuBar()

        playlist_menu = bar.addMenu("&Playlist")
        playlist_menu.addAction("Playlists…", self.open_playlists)
        playlist_menu.addAction("Add playlist…", self.add_playlist)
        playlist_menu.addSeparator()
        refresh = QAction("Refresh now", self)
        refresh.setShortcut(QKeySequence("Ctrl+R"))
        refresh.triggered.connect(lambda: self.start_sync(self.playlist))
        playlist_menu.addAction(refresh)
        playlist_menu.addSeparator()
        playlist_menu.addAction("Quit", self.close)

        view_menu = bar.addMenu("&View")
        self.flat_action = QAction("Flat category list", self, checkable=True)
        self.flat_action.setChecked(self.db.get_bool("flat_categories", False))
        self.flat_action.toggled.connect(self._toggle_flat)
        view_menu.addAction(self.flat_action)
        view_menu.addAction("Downloads",
                            lambda: self._show_middle(self.downloads_panel))
        view_menu.addSeparator()

        # VLC hides the record/snapshot/A-B row behind the same menu item.
        self.advanced_action = QAction("Advanced controls", self, checkable=True)
        self.advanced_action.setChecked(self.db.get_bool("advanced_controls", True))
        self.advanced_action.toggled.connect(self._toggle_advanced)
        view_menu.addAction(self.advanced_action)

        self.app_fullscreen_action = QAction("Full screen window", self, checkable=True)
        self.app_fullscreen_action.setShortcut(QKeySequence("F11"))
        self.app_fullscreen_action.setToolTip(
            "The whole app over the whole screen. The title bar's maximize\n"
            "button does the same; Esc or F11 brings the frame back.")
        self.app_fullscreen_action.triggered.connect(
            lambda on: self.enter_app_fullscreen() if on else self.exit_app_fullscreen())
        view_menu.addAction(self.app_fullscreen_action)
        self.start_fullscreen_action = QAction("Start in full screen", self, checkable=True)
        self.start_fullscreen_action.setChecked(self.db.get_bool("start_fullscreen", True))
        self.start_fullscreen_action.toggled.connect(
            lambda on: self.db.set_setting("start_fullscreen", "1" if on else "0"))
        view_menu.addAction(self.start_fullscreen_action)

        browser = QAction("Show browser", self, checkable=True)
        browser.setChecked(True)
        browser.setShortcut(QKeySequence("Ctrl+L"))
        browser.toggled.connect(self.set_browser_visible)
        self.browser_action = browser
        view_menu.addAction(browser)

        # Off until something plays: the catalog owns the window while you are
        # browsing, which is what it is for most of the time.
        player_pane = QAction("Video pane", self, checkable=True)
        player_pane.setChecked(self._right_pane.isVisible())
        player_pane.setShortcut(QKeySequence("Ctrl+Shift+V"))
        player_pane.toggled.connect(self.set_player_visible)
        self.player_action = player_pane
        view_menu.addAction(player_pane)

        effects = QAction("Adjustments and effects…", self)
        effects.triggered.connect(self.open_effects)
        view_menu.addAction(effects)

        search = QAction("Search everything…", self)
        search.setShortcut(QKeySequence.Find)
        search.triggered.connect(self.open_search)
        view_menu.addAction(search)

        fullscreen = QAction("Fullscreen video", self)
        fullscreen.setShortcut(QKeySequence("F"))
        fullscreen.triggered.connect(self.toggle_fullscreen)
        view_menu.addAction(fullscreen)

        pip = QAction("Picture-in-Picture", self)
        pip.setShortcut(QKeySequence("P"))
        pip.triggered.connect(self.toggle_pip)
        view_menu.addAction(pip)

        settings_menu = bar.addMenu("&Settings")
        self.hw_action = QAction("Hardware decoding", self, checkable=True)
        self.hw_action.setChecked(self.db.get_bool("hardware_decoding", True))
        self.hw_action.toggled.connect(self._toggle_hw)
        settings_menu.addAction(self.hw_action)

        self.dl_action = QAction("Allow downloads while playing", self, checkable=True)
        self.dl_action.setChecked(self.db.get_bool("download_while_playing", False))
        self.dl_action.setToolTip(
            "Your account allows one connection; downloading while watching "
            "usually fails."
        )
        self.dl_action.toggled.connect(self.downloads.set_allow_while_playing)
        settings_menu.addAction(self.dl_action)

        self.autoplay_action = QAction("Autoplay next episode", self, checkable=True)
        self.autoplay_action.setChecked(self.db.get_bool("autoplay_next", True))
        self.autoplay_action.setToolTip(
            "When an episode ends, count down and play the next one. Off, the "
            "card still appears — it just waits for you."
        )
        self.autoplay_action.toggled.connect(
            lambda on: self.db.set_setting("autoplay_next", "1" if on else "0"))
        settings_menu.addAction(self.autoplay_action)

        self.cache_action = QAction("Cache streams to disk while playing", self, checkable=True)
        self.cache_action.setChecked(self.db.get_bool("cache_streams", True))
        self.cache_action.setToolTip(
            "Films and episodes play at once but are also saved to a temporary\n"
            "cache, so a dropped connection is patched over and replays are free.")
        self.cache_action.toggled.connect(
            lambda on: self.db.set_setting("cache_streams", "1" if on else "0"))
        settings_menu.addAction(self.cache_action)
        settings_menu.addAction("Stream cache size…", self.choose_cache_size)
        settings_menu.addAction("Clear stream cache", self.clear_stream_cache)

        self.autosync_action = QAction("Update catalog daily", self, checkable=True)
        self.autosync_action.setChecked(True)
        self.autosync_action.toggled.connect(self._toggle_autosync)
        settings_menu.addAction(self.autosync_action)

        self.keychain_action = QAction("Store passwords in the system keychain",
                                      self, checkable=True)
        self.keychain_action.setChecked(not playlists_mod.local_store_active())
        self.keychain_action.setEnabled(playlists_mod._KEYRING_OK)
        self.keychain_action.setToolTip(
            "Off: keep them in this app's database instead, so the keychain's "
            "unlock prompt never appears."
        )
        self.keychain_action.toggled.connect(self._set_keychain_credentials)
        settings_menu.addAction(self.keychain_action)

        settings_menu.addAction("Download folder…", self.choose_download_dir)
        settings_menu.addAction("Subtitles…", self.open_subtitles)

        help_menu = bar.addMenu("&Help")
        help_menu.addAction("About", self.show_about)

        self.player.set_hardware_decoding(self.db.get_bool("hardware_decoding", True))
        self._restore_player_state()

    # ------------------------------------------------------- playlist setup

    def first_run(self):
        QMessageBox.information(
            self, "Welcome",
            "Add your IPTV provider to get started.\n\n"
            "You can paste a portal address or a full M3U link — the details "
            "fill in automatically.",
        )
        self.add_playlist()

    def add_playlist(self):
        editor = PlaylistEditor(self)
        if editor.exec() != QDialog.Accepted:
            return
        values = editor.values()
        playlist = self.store.add(
            values["name"], values["type"], values["server_url"], values["username"],
            values["password"], values["epg_url"], values["file_path"], values["account"],
        )
        self.store.update(playlist.id, auto_sync=1 if values["auto_sync"] else 0)
        self.playlist = self.store.active()
        self.reload_catalog()
        self.start_sync(self.playlist)

    def open_playlists(self):
        dialog = PlaylistManager(self.store, self)
        dialog.changed.connect(self._playlists_changed)
        dialog.exec()

    def _playlists_changed(self):
        self.invalidate_counts()
        self.invalidate_client()
        self.playlist = self.store.active()
        self.reload_catalog()

    # ------------------------------------------------------------- syncing

    def maybe_auto_sync(self):
        if self.playlist and self.store.due_for_sync(self.playlist):
            self.start_sync(self.playlist)
        else:
            self._warn_if_expiring()

    def _check_schedule(self):
        """Fire the daily refresh once the configured time has passed.

        Matching the clock minute exactly was too strict: a machine asleep at
        04:00 missed the whole day, and a window left open for days never
        looked again. Any tick at or after the target catches up, at most once
        a day, and only when the catalog is actually due.
        """
        if not self.playlist or not self.playlist.auto_sync:
            return
        now = time.localtime()
        if not scheduled_sync_due(self.playlist, now, self._last_scheduled_day):
            return
        if not self.store.due_for_sync(self.playlist):
            return
        self._last_scheduled_day = (now.tm_year, now.tm_yday)
        self.start_sync(self.playlist)

    def start_sync(self, playlist):
        if playlist is None:
            return
        if self._sync_thread and self._sync_thread.isRunning():
            self.statusBar().showMessage("An update is already running…", 4000)
            return
        if playlist.type == TYPE_XTREAM and not playlist.password:
            QMessageBox.warning(
                self, "Missing password",
                f"No stored password for “{playlist.name}”. Edit the playlist to set it.",
            )
            return
        self.status_progress.show()
        self.status_progress.setValue(0)
        self.statusBar().showMessage("Updating catalog…")

        self._sync_thread = QThread(self)
        self._sync_worker = SyncWorker(self.db.path, playlist)
        self._sync_worker.moveToThread(self._sync_thread)
        self._sync_thread.started.connect(self._sync_worker.run)
        self._sync_worker.progress.connect(self._sync_progress)
        self._sync_worker.finished.connect(self._sync_finished)
        self._sync_worker.finished.connect(self._sync_thread.quit)
        self._sync_thread.start()

    def _sync_progress(self, message, percent):
        self.statusBar().showMessage(message)
        if percent >= 0:
            self.status_progress.setValue(percent)

    def _sync_finished(self, result):
        self.invalidate_counts()
        self.invalidate_client()
        self.status_progress.hide()
        self.playlist = self.store.get(self.playlist.id) if self.playlist else None
        self.reload_catalog()
        # After reload_catalog: it reports the live count, which used to wipe
        # the "what actually changed" summary the user pressed Refresh for.
        if result.error:
            # A background refresh should not throw dialogs at the user.
            self.statusBar().showMessage(f"Update failed — {result.error}", 12000)
        else:
            self.statusBar().showMessage(result.summary(), 12000)
        self._warn_if_expiring()
        # A catalog refresh is often what brings a new season. Refresh the show
        # the user is looking at, without making them close and reopen it.
        if (not result.error and self.series_open and self._current_series
                and not (self._episode_thread and self._episode_thread.isRunning())):
            series_id = str(self._current_series[0])
            self._refresh_series.add(series_id)
            self._start_episode_fetch(series_id)

    def _warn_if_expiring(self):
        if not self.playlist or not self.playlist.exp_date:
            return
        days = (self.playlist.exp_date - time.time()) / 86400
        if 0 < days <= EXPIRY_WARN_DAYS:
            self.account_label.setText(
                f"⚠ Subscription expires in {int(days)} day(s)"
            )
            self.account_label.setObjectName("warningNote")
        elif days <= 0:
            self.account_label.setText("⚠ Subscription expired")
            self.account_label.setObjectName("warningNote")
        self.account_label.style().unpolish(self.account_label)
        self.account_label.style().polish(self.account_label)

    # ------------------------------------------------------------ catalogue

    def reload_catalog(self):
        if self.playlist is None:
            self.playlist_button.setText("Add a playlist…")
            self.tree.load([], {})
            self.model.set_rows([], self.kind)
            return

        self.playlist_button.setText(f"▾ {self.playlist.name}")
        if self.playlist.last_sync_at:
            stamp = time.strftime("%d %b %H:%M", time.localtime(self.playlist.last_sync_at))
            self.account_label.setText(f"updated {stamp}")
        else:
            self.account_label.setText("never updated")
        self.autosync_action.setChecked(self.playlist.auto_sync)

        rows = self.db.query(
            "SELECT category_id, name, group_name, sub_name, item_count FROM categories "
            "WHERE playlist_id=? AND kind=? ORDER BY group_name, sub_name",
            (self.playlist.id, self.kind),
        )
        groups = build_groups(rows)

        totals = self._sidebar_counts()
        orphans = totals.pop("_orphans", 0)
        if orphans:
            groups.append(("Uncategorized", orphans, [("__orphans__", "Uncategorized", orphans)]))

        self.tree.set_flat(self.db.get_bool("flat_categories", False))
        # Before load(), which is what rebuilds the rows carrying the glyph.
        self.tree.set_home_pins(pin_keys(self.db, self.playlist.id), self.kind,
                                rebuild=False)
        self.tree.load(groups, totals)
        self.tree.select_first()

    def _sidebar_counts(self) -> dict:
        """Pinned-row counts, cached per (playlist, kind).

        These were six separate aggregate queries costing ~88 ms on every tab
        switch, for numbers that only move when the catalog syncs or the user
        favourites/downloads something. `invalidate_counts()` clears them.
        """
        key = (self.playlist.id, self.kind)
        cached = self._counts_cache.get(key)
        if cached is not None:
            return dict(cached)

        pid, kind = key
        cutoff = int(time.time()) - 14 * 86400
        totals = {
            "all": self.db.scalar(
                "SELECT COUNT(*) FROM streams WHERE playlist_id=? AND kind=? AND available=1",
                (pid, kind), 0),
            "favourites": self.db.scalar(
                "SELECT COUNT(*) FROM favourites WHERE playlist_id=? AND kind=?",
                (pid, kind), 0),
            # Counted the way the list is built, so the badge cannot disagree
            # with what you can see: one row per show (history holds a row per
            # *episode*), and only shows still in the catalog — a watched title
            # the provider has since dropped is not shown, so it is not counted.
            "continue": self.db.scalar(
                "SELECT COUNT(*) FROM (SELECT DISTINCT h.stream_id FROM history h "
                "JOIN streams s ON s.playlist_id=h.playlist_id AND s.kind=h.kind "
                "AND s.stream_id=h.stream_id AND s.available=1 AND s.name <> '' "
                "WHERE h.playlist_id=? AND h.kind=?)",
                (pid, kind), 0),
            "recent": self.db.scalar(
                "SELECT COUNT(*) FROM streams WHERE playlist_id=? AND kind=? "
                "AND available=1 AND added > ?", (pid, kind, cutoff), 0),
            "downloads": self.db.scalar(
                "SELECT COUNT(*) FROM downloads WHERE playlist_id=? AND status='done'",
                (pid,), 0),
            # Items whose category is missing from the provider's own category
            # list; they must stay reachable via an Uncategorized node.
            "_orphans": self.db.scalar(
                "SELECT COUNT(*) FROM streams s WHERE s.playlist_id=? AND s.kind=? "
                "AND s.available=1 AND NOT EXISTS(SELECT 1 FROM categories c "
                "WHERE c.playlist_id=s.playlist_id AND c.kind=s.kind "
                "AND c.category_id=s.category_id)", (pid, kind), 0),
        }
        self._counts_cache[key] = dict(totals)
        return totals

    def invalidate_counts(self):
        self._counts_cache.clear()

    def client(self):
        """Cached Xtream client for the active playlist.

        Building one reads the password from the OS keychain, which costs
        ~12 ms; it was being rebuilt on every EPG load, prefetch and play.
        Cleared whenever the active playlist changes.
        """
        if self._client_cache is None and self.playlist is not None:
            self._client_cache = self.playlist.client()
        return self._client_cache

    def invalidate_client(self):
        self._client_cache = None

    def _tab_clicked(self, index):
        if self.tab_bar.currentIndex() == index:
            self._tab_changed(index)

    def _tab_changed(self, index):
        self.kind = TABS[index][0]
        self.item_search.setPlaceholderText(
            "Search Channels" if self.kind == "live" else "Search Titles"
        )
        self.list_view.setItemDelegate(
            self.channel_delegate if self.kind == "live" else self.poster_delegate
        )
        self.list_view.setViewMode(
            QListView.ListMode if self.kind == "live" else QListView.IconMode
        )
        self.list_view.setObjectName("" if self.kind == "live" else "posterGrid")
        if self.kind != "live":
            self.list_view.setResizeMode(QListView.Adjust)
            self.list_view.setSpacing(4)
        else:
            self.list_view.setSpacing(0)
        # Changing tab leaves the series page or the search results behind, the
        # same way picking a category does.
        self._show_middle(self.list_view)
        self.reload_catalog()

    def _category_filter(self, text):
        self.tree.set_filter(text)

    def _toggle_flat(self, flat):
        self.db.set_setting("flat_categories", "1" if flat else "0")
        self.tree.set_flat(flat)

    def on_node_selected(self, node_type, payload):
        if self.playlist is None:
            return
        if node_type == "downloads":
            self._show_middle(self.downloads_panel)
            self.downloads_panel.refresh()
            return
        self._show_middle(self.list_view)
        self._current_filter = (node_type, payload)
        self.apply_item_filter()

    def _show_middle(self, widget):
        """Swap what the items pane shows.

        Four things live in that pane now — the catalog list, the downloads, the
        series page and the master search. The last two bring their own header
        (a back arrow, and the search field itself), so the pane's own filter box
        is hidden for them rather than sitting above a page it cannot filter.
        """
        self.stack.setCurrentWidget(widget)
        self.item_search.setVisible(
            widget not in (self.series_page, self.search_page, self.home_page))
        self._sync_chrome()

    def _sync_chrome(self):
        """Make the top bar and the sidebar agree with what the pane is showing.

        The homepage and the master search do not belong to a tab, so nothing
        should be lit but the button for the page you are actually on — and the
        category sidebar, which lists one tab's catalog, has nothing to say
        about the homepage at all.
        """
        on_home = self.home_open
        on_search = self.search_open
        self._light(self.home_button, on_home)
        self._light(self.search_button, on_search, glyph="search")
        self._light(self.tab_bar, not (on_home or on_search), name="lit")
        self._sync_sidebar()

    @staticmethod
    def _light(widget, on: bool, name: str = "on", glyph: str = ""):
        """Flip a style property and repolish, since Qt does not re-read it.

        A stylesheet cannot recolour a pixmap, so an icon button is handed the
        accent artwork here rather than in the theme.
        """
        if widget.property(name) == bool(on):
            return
        widget.setProperty(name, bool(on))
        if glyph:
            # Lit pills are white, so the icon on one goes dark.
            widget.setIcon(icons.icon(glyph, 19, "#141414" if on else icons.FG))
        widget.style().unpolish(widget)
        widget.style().polish(widget)

    def _sync_sidebar(self):
        """The sidebar steps aside for the homepage, and comes back after it.

        Only the left/items split is touched on the way back. Restoring the
        whole saved triple instead would collapse the video pane to nothing
        whenever something started playing while the homepage was up.
        """
        if self._fs_state or self._pip_state:
            return              # those two own pane visibility
        wanted = self.browser_action.isChecked() and not self.home_open
        # isVisibleTo, not isVisible: during construction the window has not
        # been shown, so isVisible() is False for every child and this would
        # "restore" the panes against a splitter that has no geometry yet -
        # which left the sidebar at its 60px minimum instead of 330.
        if wanted == self._left_pane.isVisibleTo(self._splitter):
            return
        if not wanted:
            # Only trust a width the user could plausibly have dragged to.
            # Before the window is shown the splitter normalises every pane to
            # its minimum, and harvesting that 60px once made the sidebar
            # reopen at its minimum from then on.
            measured = self._splitter.sizes()[0]
            if measured >= MIN_LEFT_WIDTH:
                self._sidebar_width = measured
        self._left_pane.setVisible(wanted)
        if wanted:
            current = self._splitter.sizes()
            width = min(self._sidebar_width,
                        max(0, current[1] - MIN_MIDDLE_WIDTH))
            # Deliver the pending LayoutRequest before setting sizes: a child
            # that has only just been shown still measures 0, and the splitter
            # recomputes over the top of anything set before it has caught up.
            QApplication.sendPostedEvents(None, QEvent.LayoutRequest)
            self._splitter.setSizes([width, current[1] - width, current[2]])

    def _schedule_item_filter(self):
        self._filter_timer.start()

    def apply_item_filter(self):
        if self.playlist is None:
            return
        node_type, payload = getattr(self, "_current_filter", ("all", None))
        # fold(), not lower(): name_folded strips accents as well as case, so a
        # merely lowercased term misses every accented title - lower('café')
        # matched nothing at all.
        search = fold(self.item_search.text().strip())
        params = [self.playlist.id, self.kind]
        where = ["s.playlist_id=?", "s.kind=?"]
        joins = ""
        order = "s.name_folded"

        if node_type == "category":
            if payload == "__orphans__":
                where.append(
                    "NOT EXISTS(SELECT 1 FROM categories c WHERE c.playlist_id=s.playlist_id "
                    "AND c.kind=s.kind AND c.category_id=s.category_id)"
                )
            else:
                where.append("s.category_id=?")
                params.append(payload)
        elif node_type == "group":
            where.append(
                "s.category_id IN (SELECT category_id FROM categories WHERE "
                "playlist_id=? AND kind=? AND group_name=?)"
            )
            params.extend([self.playlist.id, self.kind, payload])
        elif node_type == "favourites":
            joins = ("JOIN favourites f ON f.playlist_id=s.playlist_id "
                     "AND f.kind=s.kind AND f.stream_id=s.stream_id")
        elif node_type == "continue":
            # Grouped, not a plain join: history is keyed per *episode*, so a
            # series with eight watched episodes joined straight through and
            # appeared eight times in the list.
            joins = ("JOIN (SELECT playlist_id, kind, stream_id,"
                     " MAX(watched_at) AS watched_at FROM history"
                     " GROUP BY playlist_id, kind, stream_id) h"
                     " ON h.playlist_id=s.playlist_id AND h.kind=s.kind"
                     " AND h.stream_id=s.stream_id")
            order = "h.watched_at DESC"
        elif node_type == "recent":
            where.append("s.added > ?")
            params.append(int(time.time()) - 14 * 86400)
            order = "s.added DESC"

        if node_type not in ("favourites",):
            where.append("s.available=1")
        # The provider ships a few nameless records; they render as blank cells.
        where.append("s.name <> ''")
        if search:
            where.append("s.name_folded LIKE ?")
            params.append(f"%{search}%")

        # Live channels have a provider-assigned running order; keep it.
        if self.kind == "live" and order == "s.name_folded":
            order = "s.num, s.name_folded"

        columns = ("s.stream_id, s.name, s.icon, s.rating, s.container_extension, "
                   "s.num, s.available, s.epg_channel_id, s.added")
        base = f"SELECT {columns} FROM streams s {joins} WHERE {' AND '.join(where)}"

        # In aggregate views the same title appears once per category it belongs
        # to (55,724 movie entries cover only 33,916 distinct titles), so show
        # one representative — the best-rated. Category views need no dedupe.
        if node_type in ("all", "recent") or (search and node_type not in ("category", "group")):
            # dup_rank is computed once per sync (see core/sync.py), so this is
            # an ordered index scan instead of a ROW_NUMBER() over 55k rows.
            where.append("s.dup_rank=1")
            sql = (
                f"SELECT {columns} FROM streams s {joins} "
                f"WHERE {' AND '.join(where)} ORDER BY {order} LIMIT 60000"
            )
        else:
            sql = f"{base} ORDER BY {order} LIMIT 60000"
        rows = [tuple(r) for r in self.db.query(sql, tuple(params))]
        favourites = {
            r["stream_id"] for r in self.db.query(
                "SELECT stream_id FROM favourites WHERE playlist_id=? AND kind=?",
                (self.playlist.id, self.kind),
            )
        }
        self.model.set_rows(rows, self.kind, favourites)
        self._load_favourite_keys()
        self.statusBar().showMessage(f"{len(rows):,} items")

    # ------------------------------------------------------------ playback

    def _clicked_index(self, index):
        # Toggle favourite when the heart is hit; otherwise select.
        if self.kind != "live":
            return
        rect = self.list_view.visualRect(index)
        position = self.list_view.viewport().mapFromGlobal(self.cursor().pos())
        if ChannelDelegate.heart_rect(rect).contains(position):
            self.toggle_favourite(index)

    def _activate_index(self, index):
        row = index.data(ROLE_ITEM)
        if row is None:
            return
        if self.kind == "series":
            self.open_series(row)
        else:
            self.play_item(row)

    def play_item(self, row, kind: str | None = None):
        """`kind` is passed in when the row did not come from the open tab.

        The homepage mixes all three, so reading self.kind there would request a
        film as a live stream and file it under whatever tab happened to be
        selected. Everywhere else the open tab *is* the kind, and the default
        keeps that unchanged.
        """
        if not self.playlist or not self.playlist.is_xtream:
            QMessageBox.information(
                self, "Playback",
                "This playlist type does not provide direct stream URLs.",
            )
            return
        self._idle_timer.stop()
        self.set_player_visible(True)
        kind = kind or self.kind
        self._current_item = row
        self._current_episode = None
        self._playing_series = None
        self._playing_kind = kind
        client = self.client()
        stream_id, name, _, _, ext = row[0], row[1], row[2], row[3], row[4]
        is_live = kind == "live"
        url = client.url_for("live" if is_live else "movie", stream_id, ext or None)

        resume = 0
        if not is_live:
            record = self.db.one(
                "SELECT position_secs, duration_secs FROM history WHERE playlist_id=? "
                "AND kind=? AND stream_id=? AND episode_id=''",
                (self.playlist.id, kind, stream_id),
            )
            if record and record["position_secs"] > 60:
                minutes = record["position_secs"] // 60
                answer = QMessageBox.question(
                    self, "Resume?",
                    f"Continue “{name}” from {minutes} min?",
                    QMessageBox.Yes | QMessageBox.No, QMessageBox.Yes,
                )
                if answer == QMessageBox.Yes:
                    resume = record["position_secs"]

        self.now_title.setText(name)
        self.live_badge.setVisible(is_live)
        self._play_original_url = url
        # Start the stream first; the guide fills in asynchronously behind it.
        self.player.play(self._cached_url(self._playable_url(url), ext, is_live),
                         name, is_live=is_live, resume_secs=resume, immediate=True)
        self._load_epg(row, kind)
        self._go_fullscreen()

    def play_local(self, path: str, title: str):
        """Downloaded files play from disk and use no connection."""
        self._idle_timer.stop()
        self.set_player_visible(True)
        self._current_item = None
        self._current_episode = None
        self._playing_series = None
        self._playing_kind = None
        self.now_title.setText(title)
        self.live_badge.hide()
        self.player.play(Path(path).absolute().as_uri(), title, is_live=False)
        self._clear_epg()
        self._go_fullscreen()

    def _on_player_error(self, message):
        # If the cache proxy is what failed (an upstream with no length, say),
        # fall back to the provider URL directly rather than just giving up.
        current = self.player.current_url
        direct = getattr(self, "_play_original_url", "")
        if direct and self.stream_cache.is_local(current):
            self.stream_cache.release()
            self.statusBar().showMessage("Cache proxy failed — playing direct", 6000)
            self.player.play(self._playable_url(direct), self.player.current_title,
                             self.player.is_live)
            return
        self.statusBar().showMessage(message, 8000)

    def _maybe_autosubtitle(self):
        """Look for a subtitle when a title starts without one.

        `playbackStarted` is emitted immediately after `play()`, before libVLC
        has parsed the container, so the tracks are checked a moment later. A
        title that has moved on in the meantime is left alone.
        """
        if self.playlist is None or not self.playlist.is_xtream:
            return
        episode = self._current_episode
        if episode is None and getattr(self, "_playing_kind", None) != "movie":
            return                      # live, a local file, or nothing playing
        season = episode_number = 0
        title = self.now_title.text()
        if episode:
            season = int(episode.get("season") or 0)
            episode_number = int(episode.get("episode") or 0)
            show = self._playing_series[1] if self._playing_series else ""
            if show:
                title = f"{show} — S{season:02d}E{episode_number:02d}"
        url = getattr(self, "_play_original_url", "") or self.player.current_url
        if not url:
            return
        QTimer.singleShot(
            2500, lambda: self._autosubtitle_ready(title, season, episode_number, url))

    def _autosubtitle_ready(self, title, season, episode, url):
        if self.player.current_url != url:
            return                      # moved on before the tracks settled
        if any(tid >= 0 for tid, _name in self.player.subtitle_tracks()):
            return                      # the stream brought its own
        self.autosub.attempt(title, url=url, season=season, episode=episode)

    def _subtitle_downloaded(self, path, how):
        if self.player.add_subtitle_file(path):
            source = "exact match" if how == "fingerprint" else "by name"
            self.statusBar().showMessage(f"Subtitle added ({source})", 6000)
        else:
            self.statusBar().showMessage(
                "Subtitle downloaded, but the player could not load it", 8000)

    def _subtitle_failed(self, reason):
        self.statusBar().showMessage(f"Subtitle: {reason}", 5000)

    def _on_end_reached(self):
        """Honour the bar's loop and random settings, as VLC does."""
        bar = self.player.bar
        # endReached arrives from a libVLC thread through a queued signal, and
        # libVLC must not be re-entered from its own callback — the extra
        # event-loop hop guarantees it is well clear.
        if self.player.ended_early():
            # The socket died, not the episode: pick it back up where it was.
            self.statusBar().showMessage("Stream dropped — reconnecting…", 8000)
            QTimer.singleShot(0, self.player.resume_after_drop)
        elif bar.loop_mode == "one":
            QTimer.singleShot(0, self.replay_current)
        elif bar.loop_mode == "all" or bar.shuffle:
            QTimer.singleShot(0, lambda: self.step_item(1))
        elif self._current_episode is not None:
            QTimer.singleShot(0, self._episode_ended)
        else:
            self.player.stop()

    def _episode_ended(self):
        """Offer the next episode instead of just stopping.

        Order matters twice over. The player is stopped first, because the
        account allows one connection and the finished stream should not hold
        it while a card sits on screen; and the idle timer is stopped *after*,
        because stop() is what emits playbackStopped and starts it.
        """
        episode = self._current_episode
        following = next_episode(self._episode_queue, episode["episode_id"])
        # The show being *watched*, which is not necessarily the one on screen.
        series = self._playing_series
        show = series[1] if series else ""
        episode_series = series[0] if series else ""

        self.player.stop()
        self._idle_timer.stop()         # the pane stays: there is something to see

        if following is None:
            # The show's own cover, which is also what the episode cards fall
            # back to — the provider ships no per-episode stills.
            self._up_next_url = self._series_info(episode_series).get("cover") or ""
            self.player.show_finished(show or "this show",
                                      self.images.get(self._up_next_url))
            return

        self._up_next = following
        title, subtitle = episode_caption(following, show)
        seconds = UP_NEXT_SECONDS if self.db.get_bool("autoplay_next", True) else 0
        self._up_next_url = following.get("image_url") or ""
        self.player.show_up_next(
            title, subtitle, self.images.get(self._up_next_url), seconds)

    def _play_up_next(self):
        """The card was taken: Space, the play button, a click, or the clock."""
        episode = self._up_next
        self._up_next = None
        if episode is not None:
            self._play_episode(episode)

    def _dismiss_up_next(self):
        """The end-of-show card's way out: back to the page, pane folded away."""
        self.player.hide_up_next()
        if self._playing_series is not None:
            self.open_series(self._playing_series)
        self.set_player_visible(False)

    def _up_next_image(self, url: str):
        """The thumbnail arriving after the card was already drawn."""
        if url and url == self._up_next_url and self.player.up_next_showing:
            self.player.up_next.set_still(self.images.get(url))

    def replay_current(self):
        # The episode first: open_series() leaves _current_item pointing at the
        # *series* row, so replaying that would ask for a VOD URL built from a
        # series id and get nothing back.
        if self._current_episode is not None:
            self._play_episode(self._current_episode)
        elif self._current_item is not None:
            # With the kind it was played as: a film started from the homepage
            # while the TV tab was open would otherwise repeat as a live stream.
            self.play_item(self._current_item, kind=self._playing_kind)
        elif self.player.current_url:
            self.player.play(self.player.current_url, self.player.current_title,
                             self.player.is_live)

    # --------------------------------------------------------- prev / next

    def step_item(self, delta: int):
        """The bar's ⏮ / ⏭, over whatever is playing.

        Keyed off the episode rather than off what the items pane happens to be
        showing: "next" means the next episode for as long as an episode is what
        you are watching, whether or not you have since walked back to the list.
        """
        if self._current_episode is not None:
            self._step_episode(delta)
            return
        count = self.model.rowCount()
        if not count:
            return
        current = self.list_view.currentIndex()
        row = current.row() if current.isValid() else -1
        if self.player.bar.shuffle and count > 1:
            import random

            choice = row
            while choice == row:
                choice = random.randrange(count)
            row = choice
        else:
            row = (row + delta) % count

        index = self.model.index(row, 0)
        self.list_view.setCurrentIndex(index)
        self.list_view.scrollTo(index, QListView.PositionAtCenter)
        item = index.data(ROLE_ITEM)
        if item is None:
            return
        if self.kind == "series":
            self.open_series(item)
        else:
            self.play_item(item)

    def _step_episode(self, delta: int):
        """Within a series, step across season boundaries rather than stopping.

        The list holds every episode of the show in order, so crossing from the
        last episode of one season into the first of the next needs no special
        case - it is just the next entry. Unlike the up-next card, ⏭ wraps: it
        is a deliberate press, not something that happens on its own.

        The list is the one captured when the episode started, not whatever the
        page is showing now — open a second show while watching a first and the
        two disagree.
        """
        episodes = self._episode_queue
        if not episodes:
            return
        current = getattr(self, "_current_episode", None)
        position = -1
        if current is not None:
            for index, episode in enumerate(episodes):
                if str(episode["episode_id"]) == str(current["episode_id"]):
                    position = index
                    break
        if self.player.bar.shuffle and len(episodes) > 1:
            import random

            choice = position
            while choice == position:
                choice = random.randrange(len(episodes))
            position = choice
        else:
            position = (position + delta) % len(episodes)
        self._play_episode(episodes[position])

    # ------------------------------------------------------------- browser

    def toggle_browser(self):
        self.browser_action.setChecked(not self.browser_action.isChecked())

    def set_browser_visible(self, visible: bool):
        """The bar's ☰ button — VLC's "show playlist"."""
        if self._fs_state or self._pip_state:
            return          # fullscreen and PiP own pane visibility
        if not visible and not self.player_visible:
            # Hiding the browser with no video pane leaves an empty window.
            self.browser_action.setChecked(True)
            self.statusBar().showMessage("Nothing is playing", 4000)
            return
        if not visible and self._left_pane.isVisible():
            self._browser_sizes = self._splitter.sizes()
        # The sidebar answers to the homepage rule as well as to this toggle.
        self._left_pane.setVisible(visible and not self.home_open)
        self._middle_pane.setVisible(visible)
        if visible and self._browser_sizes:
            self._splitter.setSizes(self._browser_sizes)

    def _reveal_browser(self):
        """Make sure the items pane is actually on screen before rendering into it.

        The series page and the master search live in that pane now, so three
        states hide it from underneath them: fullscreen, Picture-in-Picture, and
        Ctrl+L. Opening either page has to undo whichever is in force, or the
        page renders somewhere nobody can see.
        """
        if self._fs_state:
            self.exit_fullscreen()
        if self._pip_state:
            self.exit_pip()
        if not self._middle_pane.isVisible():
            self.browser_action.setChecked(True)    # drives set_browser_visible

    # -------------------------------------------------------- video pane

    @property
    def player_visible(self) -> bool:
        return self._right_pane.isVisible()

    def set_player_visible(self, visible: bool):
        """Bring the video pane in, or fold it away again.

        Called on every play, on the View menu item, and 400ms after playback
        stops. Closing it by hand does not stop the stream — the audio carries
        on, the way it does when a video window is minimised.
        """
        if self._fs_state or self._pip_state:
            # Fullscreen and PiP own pane visibility; put the tick back where
            # the panes actually are rather than where the menu was clicked.
            self.player_action.setChecked(self.player_visible)
            return
        if visible == self.player_visible:
            self.player_action.setChecked(visible)
            return
        if not visible:
            # Remember the width it was actually dragged to, not the default.
            self._player_width = self._splitter.sizes()[2] or self._player_width
        held_keyboard = self._player_holds_keyboard()
        self._right_pane.setVisible(visible)
        if visible:
            self._splitter.setSizes(
                reveal_sizes(self._splitter.sizes(), self._player_width))
            # Give the surface real geometry *before* libVLC draws into it: a
            # layout applies its sizes on a posted LayoutRequest, which would
            # otherwise not be delivered until after play() has started.
            QApplication.sendPostedEvents(None, QEvent.LayoutRequest)
        elif held_keyboard:
            # The pane just folded away with the keyboard inside it. Qt leaves
            # focus on the hidden surface, or drops it on whichever button comes
            # next, and the arrows do nothing either way — measured on the
            # homepage after playback stops.
            self._return_focus()
        self.player_action.setChecked(visible)

    def _player_holds_keyboard(self) -> bool:
        """Is the keyboard somewhere inside the video pane right now?

        self.focusWidget(), not QApplication's: an inactive window has no
        application focus widget at all, and the answer here is about this
        window, not about which window the desktop has on top.
        """
        focused = self.focusWidget()
        return focused is not None and (focused is self.player.surface
                                        or self.player.isAncestorOf(focused))

    def _return_focus(self):
        """Hand the keyboard back to whatever is actually on screen.

        The video surface is the right owner while it is showing — it is what
        the arrow keys act on. With the pane closed it is hidden, and focusing a
        hidden widget leaves the window with no focus widget at all: the list
        then ignores the arrows entirely, which is exactly what happened after
        closing the search page in a browse-only window.

        The list is only the right fallback when the list is what the pane is
        showing. With the homepage or a show's page up it is hidden too, and the
        same dead keyboard follows — reachable by leaving fullscreen on the
        wall, or by playback stopping while you are on it.
        """
        showing = self.stack.currentWidget()
        if self.player_visible:
            target = self.player.surface
        elif showing in (self.home_page, self.series_page):
            target = showing
        else:
            target = self.list_view
        target.setFocus(Qt.OtherFocusReason)

    def _hide_player_if_idle(self):
        """Fold the pane away once playback really has stopped.

        Delayed because restart_after_error() stops and immediately replays,
        and a queued switch waits out the player's own debounce — neither is
        "nothing is playing", and blinking the pane away for them looks broken.
        """
        if self.player.current_url or self.player.pending:
            return
        if self.player.up_next_showing:
            return          # the episode ended, but there is an offer on screen
        self.set_player_visible(False)

    def _toggle_advanced(self, enabled: bool):
        self.db.set_setting("advanced_controls", "1" if enabled else "0")
        self.player.bar.set_advanced_visible(enabled)

    def open_effects(self):
        if not self.player.available:
            self.statusBar().showMessage("VLC is not available", 4000)
            return
        if self._effects_dialog is None:
            self._effects_dialog = EffectsDialog(self, self.db, self.player)
        self._effects_dialog.show()
        self._effects_dialog.raise_()
        self._effects_dialog.activateWindow()

    def _remember_position(self, fraction, position, duration):
        if not self.playlist or duration <= 0 or position <= 0:
            return
        target = self._history_target()
        if target is None:
            return
        kind, stream_id, episode_id = target
        self.db.execute(
            "INSERT INTO history(playlist_id, kind, stream_id, episode_id, position_secs,"
            " duration_secs, watched_at) VALUES(?,?,?,?,?,?,?) "
            "ON CONFLICT(playlist_id, kind, stream_id, episode_id) DO UPDATE SET "
            "position_secs=excluded.position_secs, duration_secs=excluded.duration_secs,"
            " watched_at=excluded.watched_at",
            (self.playlist.id, kind, stream_id, episode_id,
             int(position), int(duration), int(time.time())),
        )

    def _history_target(self):
        """(kind, stream_id, episode_id) the position belongs to, or None.

        Taken from what is *playing*, never from the tab that is open or the
        show being browsed: switch to Movies mid-episode, or open a second show
        while a first one plays, and both of those have moved on while the
        resume position still belongs where it started.
        """
        if self._current_episode is not None:
            if not self._playing_series:
                return None
            return ("series", str(self._playing_series[0]),
                    str(self._current_episode["episode_id"]))
        kind = self._playing_kind or self.kind
        if not self._current_item or kind == "live":
            return None         # live has nothing to resume
        return (kind, str(self._current_item[0]), "")

    # ------------------------------------------------- fullscreen and PiP

    def _save_chrome(self) -> dict:
        """Everything a window mode has to put back when it ends."""
        return {
            "sizes": self._splitter.sizes(),
            "left": self._left_pane.isVisible(),
            "middle": self._middle_pane.isVisible(),
            "right": self._right_pane.isVisible(),
            "info": self._info_panel.isVisible(),
            "top": self._top_bar.isVisible(),
            # On macOS the menu bar is native (not a child widget), so it has
            # no visibility to toggle; the OS hides it in fullscreen itself.
            "menubar": None if self.menuBar().isNativeMenuBar()
                       else self.menuBar().isVisible(),
            "statusbar": self.statusBar().isVisible(),
            "maximized": self.isMaximized(),
            "app_fullscreen": self._app_fullscreen,
            "geometry": self.saveGeometry(),
            "advanced": self.player.bar.advanced_row.isVisible(),
        }

    def _hide_chrome(self):
        for widget in (self._left_pane, self._middle_pane, self._info_panel,
                       self._top_bar):
            widget.hide()
        if not self.menuBar().isNativeMenuBar():
            self.menuBar().setVisible(False)
        self.statusBar().setVisible(False)

    def _restore_chrome(self, state: dict):
        self._left_pane.setVisible(state["left"])
        self._middle_pane.setVisible(state["middle"])
        # Leaving fullscreen with nothing playing goes back to a browse-only
        # window, not to an idle black pane.
        self._right_pane.setVisible(state["right"])
        self.player_action.setChecked(state["right"])
        self._info_panel.setVisible(state["info"])
        self._top_bar.setVisible(state["top"])
        if state["menubar"] is not None:
            self.menuBar().setVisible(state["menubar"])
        self.statusBar().setVisible(state["statusbar"])
        self.player.bar.set_advanced_visible(state["advanced"])

    def toggle_fullscreen(self):
        if self._fs_state:
            self.exit_fullscreen()
        else:
            self.enter_fullscreen()

    # --------------------------------------------------- app fullscreen

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() != QEvent.WindowStateChange or self._state_hook_muted:
            return
        if self._fs_state or self._pip_state or self._app_fullscreen:
            return
        was = event.oldState()
        # Not during start-up: a window manager that remembers the window as
        # maximized would otherwise launch the app straight into fullscreen.
        if time.monotonic() - self._shown_at < 2.0:
            return
        if self.isMaximized() and not (was & Qt.WindowMaximized):
            # Let the window manager finish its own transition first.
            QTimer.singleShot(0, self.enter_app_fullscreen)

    @property
    def app_fullscreen(self) -> bool:
        return self._app_fullscreen

    def toggle_app_fullscreen(self):
        if self._app_fullscreen:
            self.exit_app_fullscreen()
        else:
            self.enter_app_fullscreen()

    def enter_app_fullscreen(self):
        """The whole application over the whole screen, frame and panel gone."""
        if self._app_fullscreen or self._fs_state or self._pip_state:
            return
        self._app_fullscreen = True
        self._state_hook_muted = True
        self.showFullScreen()
        self._state_hook_muted = False
        if hasattr(self, "app_fullscreen_action"):
            self.app_fullscreen_action.setChecked(True)
        self._edge_timer.start()

    def exit_app_fullscreen(self, maximized: bool = False):
        if not self._app_fullscreen:
            return
        self._edge_timer.stop()
        if self._edges is not None:
            self._edges.hide()
        self._app_fullscreen = False
        self._state_hook_muted = True
        if maximized:
            self.showMaximized()
        else:
            self.showNormal()
        self._state_hook_muted = False
        if hasattr(self, "app_fullscreen_action"):
            self.app_fullscreen_action.setChecked(False)

    def _edge_tick(self):
        """The pointer at the very top or bottom of a fullscreen app."""
        if not self._app_fullscreen or self._fs_state or self._pip_state:
            if self._edges is not None:
                self._edges.hide()
            return
        if QApplication.activeModalWidget() is not None:
            return
        if self._edges is None:
            self._edges = EdgeStrips(self)
            self._edges.top.minimizeRequested.connect(self._minimize_from_fullscreen)
            self._edges.top.restoreRequested.connect(self.exit_app_fullscreen)
            self._edges.top.closeRequested.connect(self.close)
            self._edges.bottom.taskbarRequested.connect(
                lambda: self.exit_app_fullscreen(maximized=True))
        # Fed from mouse events rather than QCursor.pos(): under XWayland the
        # global pointer query is not reliable (measured: it can sit at 0,0
        # while the mouse is anywhere), so the edges never triggered.
        if self._edge_pos is None:
            return
        screen = self.screen() or QApplication.primaryScreen()
        area = screen.geometry() if screen else self.geometry()
        available = screen.availableGeometry() if screen else area
        self._edges.poll(self._edge_pos, area, available)

    def _minimize_from_fullscreen(self):
        """Minimise stays fullscreen underneath: restoring brings it straight back."""
        if self._edges is not None:
            self._edges.hide()
        self._state_hook_muted = True
        self.showMinimized()
        self._state_hook_muted = False

    def _restore_window_state(self, state: dict):
        """Put the window back the way video fullscreen / PiP found it."""
        self._state_hook_muted = True
        try:
            if state.get("app_fullscreen"):
                # Straight back to the app's own fullscreen; the geometry
                # saved on the way in was that same fullscreen rectangle.
                self._app_fullscreen = True
                self.showFullScreen()
                if hasattr(self, "app_fullscreen_action"):
                    self.app_fullscreen_action.setChecked(True)
                self._edge_timer.start()
                return
            self.showNormal()
            self.restoreGeometry(state["geometry"])
            if state["maximized"]:
                self.showMaximized()
        finally:
            self._state_hook_muted = False

    def _go_fullscreen(self):
        """Whatever starts playing takes the whole screen."""
        if not self._fs_state:
            QTimer.singleShot(0, self.enter_fullscreen)

    def enter_fullscreen(self):
        """Give the whole screen to the video.

        The video surface is deliberately NOT reparented into a new window:
        libVLC is bound to this widget's native handle, and moving it mid-
        playback loses the drawable and leaves a black screen. Instead the
        surrounding chrome is hidden and the window goes fullscreen, so the
        surface keeps its handle and simply grows to fill the display.
        """
        if self._fs_state or not self.player.available:
            return
        if self._pip_state:
            self.exit_pip()
        # The series page and the search are inside the items pane, which
        # _hide_chrome hides wholesale — leaving fullscreen puts you back on
        # whichever of them you were reading.
        self._fs_state = self._save_chrome()
        self._fs_state["flags"] = self.windowFlags()
        self._right_pane.show()     # the video lives in it; saved state puts it back
        self._hide_chrome()
        # Stay-on-top is what actually keeps the taskbar underneath: the shell
        # keeps it in its own topmost band, so a window merely *sized* to the
        # monitor still gets the taskbar drawn over its bottom edge. Set the
        # same way PiP does, including the re-attach guard — Qt restacks the
        # native window in place rather than recreating it, but if a platform
        # does recreate it, libVLC's drawable has to be re-bound.
        handle = int(self.player.surface.winId())
        # Toggling a window *flag* makes Qt recreate the native window; on
        # X11/Wayland that tears down the video surface's drawable and libVLC
        # 3.x cannot move a running vout to the new handle, so the screen goes
        # black. Window *state* changes (showFullScreen) don't recreate it, so
        # the surface keeps its handle. The flag is only needed on Windows to
        # hold the taskbar under the window; KWin/most WMs already raise a
        # fullscreen window above panels.
        if sys.platform.startswith("win"):
            self.setWindowFlag(Qt.WindowStaysOnTopHint, True)
        self.showFullScreen()
        if int(self.player.surface.winId()) != handle:
            self.player.reattach_surface()
        self._set_native_chrome(True)
        self._fill_screen()
        self._float_bar(with_drawer=True)
        # The window's screen is only final once the transition has run; the
        # bar is re-placed on the next event-loop turn and again after the
        # macOS fullscreen animation, so it cannot be left on the old monitor.
        QTimer.singleShot(0, self._settle_bar_on_video)
        QTimer.singleShot(400, self._settle_bar_on_video)
        # The overlay is a separate top-level and takes activation with it, so
        # claim it back and put focus on the video — otherwise nothing holds
        # focus at all and the keyboard has no obvious owner.
        self.activateWindow()
        self.raise_()
        self.player.surface.setFocus(Qt.OtherFocusReason)

        self._fs_idle_ms = 0
        self._fs_last_cursor = QCursor.pos()
        self._fs_timer.start()

    def _fill_screen(self):
        """Assert the window geometry against the real monitor rectangle.

        showFullScreen() alone can still land the window short of the actual
        monitor bounds on one or two edges — even with the PassThrough DPI
        rounding policy set in main.py. Qt's geometry API works in device-
        independent pixels, and round-tripping a fractional scale factor
        (125%, 150%...) through that layer doesn't always land back on a
        whole physical pixel, so the window ends up a hair short of the
        monitor on the edges where the rounding goes the wrong way. Windows
        then doesn't treat the window as truly covering the screen and keeps
        the taskbar (or a sliver of desktop) visible through the gap.
        Reasserting the geometry closes it; doing so again after the event
        loop turns (QTimer.singleShot(0)) covers Qt re-issuing its own
        resize once the fullscreen transition and per-monitor DPI settle.
        """
        self._snap_to_monitor()
        QTimer.singleShot(0, self._snap_to_monitor_if_fullscreen)

    def _snap_to_monitor_if_fullscreen(self):
        if self._fs_state:
            self._snap_to_monitor()

    def _set_native_chrome(self, fullscreen: bool):
        """Turn off Windows 11's rounded corners and DWM border for fullscreen.

        DWM draws both *outside* the window's own content, so a window that is
        exactly monitor-sized still gets the desktop showing through its four
        rounded corners and a light hairline along its edges. That is the white
        line at the bottom of the screen, and no geometry or z-order fix can
        remove it — the window is already the right size and already on top;
        the compositor is simply painting over it. Media players (VLC included)
        switch both off for the duration of fullscreen and restore them after.

        No-ops on Windows 10 and earlier, where DWM rejects both attributes.
        """
        if not sys.platform.startswith("win"):
            return
        import ctypes

        DWMWA_WINDOW_CORNER_PREFERENCE = 33
        DWMWA_BORDER_COLOR = 34
        DWMWCP_DEFAULT, DWMWCP_DONOTROUND = 0, 1
        DWMWA_COLOR_DEFAULT, DWMWA_COLOR_NONE = 0xFFFFFFFF, 0xFFFFFFFE

        settings = (
            (DWMWA_WINDOW_CORNER_PREFERENCE,
             DWMWCP_DONOTROUND if fullscreen else DWMWCP_DEFAULT),
            (DWMWA_BORDER_COLOR,
             DWMWA_COLOR_NONE if fullscreen else DWMWA_COLOR_DEFAULT),
        )
        try:
            hwnd = int(self.winId())
            for attribute, value in settings:
                held = ctypes.c_uint(value)
                ctypes.windll.dwmapi.DwmSetWindowAttribute(
                    hwnd, attribute, ctypes.byref(held), ctypes.sizeof(held))
        except OSError:
            pass

    def _snap_to_monitor(self):
        # The Win32 path commands the native HWND straight to the monitor's
        # physical pixel rectangle, sidestepping Qt's DIP rounding entirely;
        # it's tried first because that rounding is the actual source of the
        # gap. Anything else falls back to the ordinary Qt-level call.
        if sys.platform.startswith("win") and self._snap_to_monitor_win32():
            return
        screen = self.screen() or QApplication.primaryScreen()
        if screen is not None:
            self.setGeometry(screen.geometry())

    def _snap_to_monitor_win32(self) -> bool:
        """Resize this window's HWND to exactly fill its monitor via Win32.

        Geometry only — z-order is left alone (SWP_NOZORDER) because the
        stay-on-top flag set in `enter_fullscreen()` owns that. Asserting
        HWND_TOPMOST here as well does not survive: the `raise_()` at the end
        of `enter_fullscreen()` re-stacks with HWND_TOP, which clears topmost
        again, so the two mechanisms fight and the taskbar wins.

        Returns False on any lookup failure so the caller falls back to the
        Qt-level geometry call — a missing monitor handle should degrade the
        fullscreen transition, not crash it.
        """
        import ctypes
        from ctypes import wintypes

        class RECT(ctypes.Structure):
            _fields_ = [("left", wintypes.LONG), ("top", wintypes.LONG),
                        ("right", wintypes.LONG), ("bottom", wintypes.LONG)]

        class MONITORINFO(ctypes.Structure):
            _fields_ = [("cbSize", wintypes.DWORD), ("rcMonitor", RECT),
                        ("rcWork", RECT), ("dwFlags", wintypes.DWORD)]

        MONITOR_DEFAULTTONEAREST = 2
        SWP_NOZORDER = 0x0004
        SWP_NOACTIVATE = 0x0010
        SWP_FRAMECHANGED = 0x0020

        try:
            hwnd = int(self.winId())
            user32 = ctypes.windll.user32
            hmonitor = user32.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST)
            info = MONITORINFO()
            info.cbSize = ctypes.sizeof(MONITORINFO)
            if not user32.GetMonitorInfoW(hmonitor, ctypes.byref(info)):
                return False
            rect = info.rcMonitor
            return bool(user32.SetWindowPos(
                hwnd, 0, rect.left, rect.top,
                rect.right - rect.left, rect.bottom - rect.top,
                SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED))
        except OSError:
            return False

    def _float_bar(self, area=None, inset: int = 80, gap: int = 28,
                   max_width: int = 1100, with_drawer: bool = False):
        """Put the controls over the video, the way VLC's fullscreen does.

        A separate top-level window is the only thing that reliably draws above
        libVLC's native video view — a sibling widget in the same window does
        not, because the video is a native child window. Safe to do because the
        bar owns no video handle. Set `fullscreen_floating_bar` to 0 to keep the
        old docked behaviour if a window manager will not honour stay-on-top.

        `area` is the rectangle to sit at the bottom of: the whole screen for
        fullscreen, the mini window's frame for Picture-in-Picture.
        """
        if not self.db.get_bool("fullscreen_floating_bar", True):
            return
        if area is None:
            area = self._video_area() if self._fs_state else None
        if area is None:
            screen = self.screen() or QApplication.primaryScreen()
            if screen is None:
                return
            area = screen.geometry()

        # Kept so the bar can be put back over the video once a fullscreen
        # transition has finished and the screen is finally known.
        self._fs_bar_inset, self._fs_bar_gap = inset, gap

        width = max(200, min(max_width, area.width() - inset))
        left = area.x() + (area.width() - width) // 2

        overlay = _BarOverlay()
        overlay.setObjectName("fullscreenBar")
        overlay.setAttribute(Qt.WA_ShowWithoutActivating, True)
        # Fullscreen proper is a see-through panel (Netflix / Prime style);
        # the PiP mini window keeps its near-opaque bar. Whole-window opacity
        # rather than per-pixel alpha, deliberately: the transport bar is a
        # *native* child (Qt makes every sibling of the native video surface
        # native), and a native child inside an ARGB window either paints
        # black or, once re-created, routes clicks by stale positions.
        overlay.setWindowOpacity(FULLSCREEN_BAR_OPACITY if with_drawer else 0.96)
        # Geometry before children: adding the bar first lets the layout size
        # the window to the bar's current (fullscreen-wide) hint, and Qt then
        # creates the native window off-screen on a multi-monitor desktop.
        overlay.setGeometry(left, area.y() + area.height() - 140, width, 112)

        layout = QVBoxLayout(overlay)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        bar = self.player.detach_bar()
        layout.addWidget(bar)
        if with_drawer:
            # YouTube's pull-up handle: the row of other episodes (or similar
            # films) lives behind it. The wheel over the bar does the same.
            chevron = QPushButton("⌄")
            chevron.setObjectName("drawerChevron")
            chevron.setToolTip("More episodes / similar titles  (scroll down)")
            chevron.setCursor(Qt.PointingHandCursor)
            chevron.setFocusPolicy(Qt.NoFocus)
            chevron.clicked.connect(self._toggle_drawer)
            chevron.setFixedHeight(14)
            layout.addWidget(chevron, 0, Qt.AlignHCenter)
            layout.setContentsMargins(0, 0, 0, 2)
            self._fs_chevron = chevron
            overlay.wheeled.connect(self._bar_wheeled)
        overlay.setFixedWidth(width)

        overlay.show()
        overlay.adjustSize()
        overlay.move(left, area.y() + area.height() - overlay.height() - gap)
        self._fs_overlay = overlay
        self._fs_bar_home = overlay.pos()

    def _dock_bar(self):
        self._close_drawer()
        self._fs_chevron = None
        if self._fs_overlay is None:
            return
        self._fs_overlay.layout().removeWidget(self.player.bar)
        self.player.attach_bar()
        self._fs_overlay.close()
        self._fs_overlay.deleteLater()
        self._fs_overlay = None

    def _set_controls_visible(self, visible: bool):
        if self._fs_overlay is not None:
            self._fs_overlay.setVisible(visible)
        else:
            self.player.set_chrome_visible(visible)

    # ------------------------------------------------- fullscreen drawer

    @property
    def drawer_open(self) -> bool:
        return self._fs_drawer is not None and self._fs_drawer.isVisible()

    def _bar_wheeled(self, delta: int):
        """Wheel over the control bar: down opens the drawer, up closes it.

        Only the bar and its chevron. Over the picture above the bar the
        wheel is still the volume, and the bar's own volume slider still
        takes its wheel before it ever reaches here.
        """
        self._bottom_zone_wheel(delta)

    def _bottom_zone_wheel(self, delta: int):
        """The wheel anywhere across the bottom of a fullscreen picture.

        Closed: rolling down pulls the sheet up. Open: the wheel walks the
        row of episodes (or films) - it never touches the volume down here -
        and rolling up once the row is back at its start puts the sheet away.
        """
        if self.drawer_open:
            self._fs_drawer.wheel(delta)
        elif delta < 0:
            self._open_drawer()

    def _in_bottom_zone(self, global_pos) -> bool:
        """The band the bar and the sheet live in: the bottom quarter."""
        if not self._fs_state:
            return False
        screen = self.screen() or QApplication.primaryScreen()
        area = screen.geometry() if screen else self.geometry()
        return global_pos.y() >= area.y() + int(area.height() * 0.72)

    def _toggle_drawer(self):
        if self.drawer_open:
            self._close_drawer()
        else:
            self._open_drawer()

    def _open_drawer(self, season=None):
        if not self._fs_state or self._fs_overlay is None:
            return
        self._drawer_season = season
        title, items, portrait, seasons, season = self._drawer_items(season)
        if not items:
            self._key_feedback("Nothing else to show here")
            return
        if self._fs_drawer is None:
            self._fs_drawer = FullscreenDrawer(self.images)
            self._fs_drawer.itemChosen.connect(self._drawer_chosen)
            self._fs_drawer.seasonChosen.connect(self._open_drawer)
            self._fs_drawer.closeRequested.connect(self._close_drawer)
        self._fs_drawer.set_seasons(seasons, season)
        screen = self.screen() or QApplication.primaryScreen()
        # The *available* rectangle: a window manager keeps a stay-on-top tool
        # window clear of its panel even over a fullscreen app, and would shove
        # the sheet up after the bar had already been placed against it.
        area = screen.availableGeometry() if screen else self.geometry()
        self._fs_drawer.set_items(title, items, portrait)
        self._fs_drawer.place(area)
        self._fs_drawer.show()
        # The bar rises to sit on the sheet rather than being buried under it -
        # now, and again once the window manager has had its say.
        self._settle_bar_on_drawer()
        QTimer.singleShot(0, self._settle_bar_on_drawer)
        if self._fs_chevron is not None:
            self._fs_chevron.setText("⌃")
        self._fs_idle_ms = 0
        self._restore_cursor()

    def _settle_bar_on_video(self):
        """Put the floating bar back over the video once the screen is known.

        The bar is created against the window's geometry as it stands, but a
        fullscreen transition finishes asynchronously - macOS in particular
        moves the window to its own Space - so the coordinates used a moment
        ago can belong to the monitor the window came from. Recomputing here,
        on the next event-loop turn and again once the animation has had time
        to finish, is what actually keeps the bar with the picture.
        """
        overlay = self._fs_overlay
        if overlay is None or not self._fs_state or self.drawer_open:
            return
        area = self._video_area()
        if area is None:
            return
        inset = getattr(self, "_fs_bar_inset", 80)
        gap = getattr(self, "_fs_bar_gap", 28)
        # A parentless Tool window is placed by the window server on whatever
        # screen it considers current, and macOS in particular keeps windows
        # near the menu bar rather than following a move() to another monitor.
        # Naming the screen first is what lets the bar cross displays at all.
        target = QApplication.screenAt(area.center())
        handle = overlay.windowHandle()
        if target is not None and handle is not None and handle.screen() is not target:
            try:
                handle.setScreen(target)
            except (AttributeError, TypeError):
                pass
        width = max(200, min(overlay.width() or 1100, area.width() - inset))
        left = area.x() + (area.width() - width) // 2
        if width != overlay.width():
            overlay.setFixedWidth(width)
        overlay.move(left, area.y() + area.height() - overlay.height() - gap)
        self._fs_bar_home = overlay.pos()
        overlay.show()
        overlay.raise_()

    def _settle_bar_on_drawer(self):
        overlay = self._fs_overlay
        if overlay is None or not self.drawer_open:
            return
        top = self._fs_drawer.frameGeometry().top()
        overlay.move(overlay.x(), top - overlay.height() - 8)
        overlay.show()
        overlay.raise_()

    def _close_drawer(self):
        if self._fs_drawer is not None:
            self._fs_drawer.hide()
        if self._fs_overlay is not None and getattr(self, "_fs_bar_home", None) is not None:
            self._fs_overlay.move(self._fs_bar_home)
        if self._fs_chevron is not None:
            self._fs_chevron.setText("⌄")

    def _drawer_chosen(self, payload):
        self._close_drawer()
        self._drawer_season = None
        kind, item = payload
        if kind == "episode":
            self._play_episode(item)
        else:
            self.play_item(item, kind=kind)

    def _drawer_items(self, season=None):
        """What the sheet lists for whatever is playing.

        An episode: one season of the show - the one playing unless a chip
        picked another - current episode marked. A film: the other films in
        its category, best rated first. A channel: its category's other
        channels. Returns (title, items, portrait, seasons, season).
        """
        if self._current_episode is not None and self._episode_queue:
            show = self._playing_series[1] if self._playing_series else ""
            current_id = str(self._current_episode["episode_id"])
            seasons = sorted({int(e.get("season") or 0) for e in self._episode_queue})
            if season is None or season not in seasons:
                season = int(self._current_episode.get("season") or 0)
            items = []
            for episode in self._episode_queue:
                if int(episode.get("season") or 0) != season:
                    continue
                label, _ = episode_caption(episode, show)
                items.append({
                    "payload": ("episode", episode),
                    "label": label,
                    "image_url": episode.get("image_url") or "",
                    "current": str(episode["episode_id"]) == current_id,
                })
            return (show or "Episodes", items, False, seasons, season)

        row = self._current_item
        kind = self._playing_kind
        if row is None or not self.playlist or kind not in ("movie", "live"):
            return ("", [], False, [], None)
        stream_id = str(row[0])
        category = self.db.scalar(
            "SELECT category_id FROM streams WHERE playlist_id=? AND kind=? "
            "AND stream_id=? LIMIT 1", (self.playlist.id, kind, stream_id))
        if not category:
            return ("", [], False, [], None)
        order = "s.rating DESC, s.name_folded" if kind == "movie" else "s.num, s.name_folded"
        rows = self.db.query(
            "SELECT s.stream_id, s.name, s.icon, s.rating, s.container_extension, "
            "s.num, s.available, s.epg_channel_id, s.added FROM streams s "
            "WHERE s.playlist_id=? AND s.kind=? AND s.category_id=? "
            "AND s.stream_id<>? AND s.available=1 AND s.name<>'' "
            f"ORDER BY {order} LIMIT 60",
            (self.playlist.id, kind, category, stream_id))
        items = [{"payload": (kind, r), "label": r["name"], "image_url": r["icon"] or ""}
                 for r in rows]
        name = self.db.scalar(
            "SELECT name FROM categories WHERE playlist_id=? AND kind=? AND category_id=?",
            (self.playlist.id, kind, category)) or ""
        title = f"More like this · {name}" if kind == "movie" else f"Channels · {name}"
        return (title, items, kind == "movie", [], None)

    def exit_fullscreen(self):
        state = self._fs_state
        if not state:
            return
        self._fs_timer.stop()
        self._restore_cursor()
        self._dock_bar()
        self.player.set_chrome_visible(True)
        self._restore_chrome(state)

        # Drop stay-on-top again, or the window stays pinned over other apps.
        # Only Windows set a flag on the way in; restoring flags elsewhere would
        # needlessly recreate the native window and black out the video on exit.
        self._set_native_chrome(False)
        if sys.platform.startswith("win"):
            self.setWindowFlags(state["flags"])
        self.show()
        self._restore_window_state(state)
        self._splitter.setSizes(state["sizes"])
        self._fs_state = None
        self.activateWindow()
        self._return_focus()

    # ------------------------------------------------ picture-in-picture

    def _video_clicked(self, x_fraction: float):
        """A single click on the picture.

        Windowed it plays/pauses. Fullscreen, the left and right thirds jump
        ten seconds back and forward (YouTube's tap zones) and the middle
        plays/pauses. Deferred by the double-click interval so that a
        double-click is only ever fullscreen, never a pause plus fullscreen.
        """
        if not self.player.has_media:
            return
        self._click_x = x_fraction
        self._click_timer.start()

    def _single_click_settled(self):
        if not self.player.has_media:
            return
        x_fraction = self._click_x
        if self._fs_state and x_fraction < 1 / 3:
            self._seek_feedback(-SEEK_STEP_SECONDS)
        elif self._fs_state and x_fraction > 2 / 3:
            self._seek_feedback(SEEK_STEP_SECONDS)
        else:
            self.player.toggle_pause()
            self._key_feedback("Pause" if not self.player.is_playing() else "Play")

    def _video_double_clicked(self, x_fraction: float = 0.5):
        """Fullscreen on and off; in PiP it means "give me the window back"."""
        self._click_timer.stop()          # the first click of the pair
        if self._pip_state:
            self.exit_pip()
        else:
            self.toggle_fullscreen()

    def _seek_feedback(self, step: int) -> bool:
        if self.player.seek_relative(step):
            self._key_feedback(f"Seek {step:+d}s")
            return True
        self._key_feedback("Live stream — cannot seek")
        return False

    def toggle_pip(self):
        if self._pip_state:
            self.exit_pip()
        else:
            self.enter_pip()

    def enter_pip(self):
        """Shrink the window to a small player that floats over other apps.

        Built the same way as fullscreen, in reverse, and for the same reason:
        the video surface is never reparented, so libVLC keeps its drawable.
        The one structural change is the stay-on-top flag — Qt restacks the
        native window in place rather than recreating it, which was measured
        before this was written (the handle and the picture both survive). The
        re-attach below is insurance for platforms where that is not true.
        """
        if self._pip_state or not self.player.available:
            return
        if self._fs_state:
            self.exit_fullscreen()
        # As in fullscreen: the pages live in the items pane, which _hide_chrome
        # takes away and _restore_chrome gives back exactly as it was.

        state = self._save_chrome()
        state["flags"] = self.windowFlags()
        state["handle"] = int(self.player.surface.winId())
        self._pip_state = state

        self._right_pane.show()     # the video lives in it; saved state puts it back
        self._hide_chrome()
        self.player.bar.set_advanced_visible(False)

        rect = pip_rect(self._screen_area(), self._pip_width())
        # The bar must come out of the layout *before* the window is resized:
        # docked, its 522px minimum width is the window's minimum too, and the
        # resize is silently clamped to it. Measured, not guessed.
        self._float_bar(QRect(*rect), inset=0, gap=6, max_width=rect[2])
        self._set_controls_visible(False)
        self._relayout()

        if self.isMaximized() or self.isFullScreen():
            self._state_hook_muted = True
            self.showNormal()
            self._state_hook_muted = False
        self._set_stay_on_top(True)
        self.setGeometry(*rect)
        self.show()
        if int(self.player.surface.winId()) != state["handle"]:
            self.player.reattach_surface()

        self._reposition_pip_bar()
        self.player.bar.set_pip(True)

        self._pip_hold_ms = 0
        self._fs_timer.start()
        self.activateWindow()
        self.raise_()
        self.player.surface.setFocus(Qt.OtherFocusReason)

    def _set_stay_on_top(self, on: bool):
        """Pin (or unpin) the window without rebuilding it.

        QWidget.setWindowFlag(s) reparents, which destroys and re-creates the
        native window. The video surface keeps its handle through that, but
        libVLC's video output does not survive the unmap underneath it: the
        picture goes black and a later stop() can wait forever on the output
        thread (measured: 2 in 3 attempts). The QWindow behind the widget
        applies the same flag in place - _NET_WM_STATE_ABOVE on X11, a
        topmost SetWindowPos on Windows - and nothing is torn down.
        """
        handle = self.windowHandle()
        if handle is not None:
            handle.setFlag(Qt.WindowStaysOnTopHint, bool(on))
        else:
            self.setWindowFlag(Qt.WindowStaysOnTopHint, bool(on))

    def exit_pip(self):
        state = self._pip_state
        if not state:
            return
        self._fs_timer.stop()
        self._pip_state = None          # before _dock_bar, so the tick is inert
        self.db.set_setting("pip_width", str(self.width()))

        self._dock_bar()
        self.player.set_chrome_visible(True)
        self._restore_chrome(state)

        self._set_stay_on_top(False)
        self.show()
        self._restore_window_state(state)
        self._splitter.setSizes(state["sizes"])
        self.player.bar.set_pip(False)
        self.activateWindow()
        self.raise_()
        self._return_focus()

    def _relayout(self):
        """Recompute the window's minimum size *now*, not on the next tick.

        A layout applies its minimum by calling setMinimumSize on the widget,
        and only recomputes when a posted LayoutRequest is delivered. Hiding the
        panes and detaching the bar therefore leaves the old, much larger
        minimum in place for the rest of the current call — which silently
        clamped the resize into PiP to the size the window had with the bar
        still docked (996x441 instead of 560x315).
        """
        for widget in (self.player, self._splitter, self.centralWidget(), self):
            if widget is None:
                continue
            layout = widget.layout()
            if layout is not None:
                layout.invalidate()
            widget.updateGeometry()
        # A QSplitter has no QLayout to invalidate — it recomputes when its
        # posted LayoutRequest is delivered, so deliver those now. Only that
        # event type, so no input or paint work happens here.
        QApplication.sendPostedEvents(None, QEvent.LayoutRequest)
        self.setMinimumSize(0, 0)
        layout = self.layout()
        if layout is not None:
            layout.activate()

    def _screen_area(self):
        screen = self.screen() or QApplication.primaryScreen()
        area = screen.availableGeometry() if screen is not None else self.geometry()
        return (area.x(), area.y(), area.width(), area.height())

    def _video_area(self):
        """The rectangle the video actually occupies, for placing the bar.

        `self.screen()` is not dependable at the moment the bar is placed. On
        macOS a fullscreen window gets its own Space and the transition is
        asynchronous, so Qt can still describe the window as it was before the
        switch - which puts the floating bar on the monitor the window came
        from while the video is on the other one.

        In fullscreen the window *is* the video, so its own geometry is the
        answer; the screen is only used to reject a stale or off-desktop
        rectangle. Falls back to the screen when there is nothing to trust.
        """
        frame = self.frameGeometry()
        if frame.isValid() and frame.width() > 0 and frame.height() > 0:
            if QApplication.screenAt(frame.center()) is not None:
                return frame
        screen = self.screen() or QApplication.primaryScreen()
        return screen.geometry() if screen is not None else None

    def _pip_width(self) -> int:
        try:
            return int(self.db.get_setting("pip_width", str(PIP_WIDTH)) or PIP_WIDTH)
        except (TypeError, ValueError):
            return PIP_WIDTH

    def _pip_tick(self):
        """Controls follow the pointer: up while it is over the mini player.

        Deliberately not the fullscreen rule of "any mouse movement shows the
        bar" — in PiP you are working in another application, and the bar
        appearing every time the mouse twitched would be noise.
        """
        position = QCursor.pos()
        over = self.frameGeometry().contains(position)
        if not over and self._fs_overlay is not None:
            over = self._fs_overlay.geometry().contains(position)
        if self._pip_hold_ms > 0:
            self._pip_hold_ms -= self._fs_timer.interval()
            over = True
        self._set_controls_visible(over)

    def _reposition_pip_bar(self):
        """Keep the floating bar under the mini window as it is moved/resized."""
        if not self._pip_state or self._fs_overlay is None:
            return
        frame = self.frameGeometry()
        overlay = self._fs_overlay
        overlay.setFixedWidth(max(200, frame.width()))
        overlay.adjustSize()
        overlay.move(frame.x() + (frame.width() - overlay.width()) // 2,
                     frame.y() + frame.height() - overlay.height() - 6)

    def moveEvent(self, event):
        super().moveEvent(event)
        self._reposition_pip_bar()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._reposition_pip_bar()

    def _fs_tick(self):
        """Hide the controls and pointer once the mouse goes still.

        Cursor position is polled rather than tracked through mouse events:
        libVLC's own view sits on top of the surface and can swallow them, so
        an event-driven approach would leave the bar stuck hidden.
        """
        if self._pip_state:
            self._pip_tick()
            return
        if not self._fs_state:
            return
        position = QCursor.pos()
        if position != self._fs_last_cursor:
            self._fs_last_cursor = position
            self._fs_idle_ms = 0
            self._set_controls_visible(True)
            self._restore_cursor()
            return

        # Leave the bar up while the pointer is over it, or it vanishes under
        # the cursor mid-drag of the seek slider. Same while the drawer is
        # open: it is something being read, not chrome in the way.
        if self.drawer_open or (self._fs_overlay is not None and
                                self._fs_overlay.geometry().contains(position)):
            self._fs_idle_ms = 0
            return

        self._fs_idle_ms += self._fs_timer.interval()
        if self._fs_idle_ms >= 2500:
            self._set_controls_visible(False)
            if not self._cursor_hidden:
                QApplication.setOverrideCursor(Qt.BlankCursor)
                self._cursor_hidden = True

    def _restore_cursor(self):
        if self._cursor_hidden:
            QApplication.restoreOverrideCursor()
            self._cursor_hidden = False

    # ------------------------------------------------------------- keyboard

    def eventFilter(self, obj, event):
        """VLC's keys, applied before a focused list can swallow them.

        `keyPressEvent` on the window is not enough: it only runs once no child
        has consumed the event, and QListView, QTreeWidget and QLineEdit all
        consume Space. Filtering at the application level is what makes the
        shortcuts work no matter where focus happens to be.
        """
        if event.type() == QEvent.KeyPress and self._nav_key(event):
            return True
        if event.type() == QEvent.KeyPress and self._handle_player_key(event):
            return True
        if event.type() == QEvent.KeyPress:
            self._nav_watch_list_top(event)
        if event.type() == QEvent.MouseMove and isinstance(obj, QWindow) and self._app_fullscreen:
            # Every move reaches the window even when the widget under the
            # pointer has no mouse tracking; the edge strips read this.
            self._edge_pos = event.globalPosition().toPoint()
        if event.type() == QEvent.Wheel and self._handle_player_wheel(event, obj):
            return True
        return super().eventFilter(obj, event)

    # ----------------------------------------------- arrows reach the top row

    def _nav_targets(self):
        return [self.search_button, self.home_button, ("tab", 0), ("tab", 1), ("tab", 2)]

    def _go_tab(self, index):
        self._reveal_browser()
        if self.tab_bar.currentIndex() == index:
            self._tab_changed(index)
        else:
            self.tab_bar.setCurrentIndex(index)

    def _nav_enter(self, index=1):
        """Put the highlight on the top row (Search, Home, TV, Movies, Series)."""
        self._nav_index = index
        self._nav_paint()

    def _nav_leave(self, refocus=True):
        self._nav_index = None
        self._nav_ring.hide()
        if refocus:
            self._return_focus()

    def _nav_paint(self):
        target = self._nav_targets()[self._nav_index]
        if isinstance(target, tuple):
            rect = self.tab_bar.tabRect(target[1])
            top_left = self.tab_bar.mapTo(self._nav_widget, rect.topLeft())
            size = rect.size()
        else:
            top_left = target.mapTo(self._nav_widget, QPoint(0, 0))
            size = target.size()
        self._nav_ring.setGeometry(QRect(top_left, size).adjusted(-2, -2, 2, 2))
        self._nav_ring.show()
        self._nav_ring.raise_()

    def _nav_activate(self):
        index = self._nav_index
        self._nav_leave(refocus=False)
        if index == 0:
            self.open_search()
        elif index == 1:
            self.open_home()
        else:
            self._go_tab(index - 2)

    def _nav_key(self, event) -> bool:
        """While the top row holds the highlight: Left/Right move it, Enter opens
        it, Down or Escape hands the arrows back to the content."""
        if self._nav_index is None or event.modifiers() & (Qt.ControlModifier | Qt.AltModifier):
            return False
        key = event.key()
        count = len(self._nav_targets())
        if key == Qt.Key_Left:
            self._nav_index = max(0, self._nav_index - 1)
            self._nav_paint()
        elif key == Qt.Key_Right:
            self._nav_index = min(count - 1, self._nav_index + 1)
            self._nav_paint()
        elif key in (Qt.Key_Return, Qt.Key_Enter):
            self._nav_activate()
        elif key in (Qt.Key_Down, Qt.Key_Escape, Qt.Key_Back):
            self._nav_leave()
        elif key == Qt.Key_Up:
            pass                                  # already at the top
        else:
            return False
        return True

    def _nav_watch_list_top(self, event):
        """Up at the first item of a channel or poster list goes to the top row."""
        if (event.key() != Qt.Key_Up or event.modifiers()
                or self._nav_index is not None or not self.list_view.isVisible()):
            return
        focused = QApplication.focusWidget()
        if focused is not self.list_view and focused is not self.list_view.viewport():
            return
        before = self.list_view.currentIndex()
        QTimer.singleShot(0, lambda: self._nav_enter(2 + [t[0] for t in TABS].index(self.kind))
                          if self.list_view.currentIndex() == before else None)

    @staticmethod
    def _is_typing() -> bool:
        """True when a text field has focus, in which case typing wins.

        Space has to insert a space in the search box, and the arrows have to
        move the caret, so the player must keep its hands off entirely.
        """
        focused = QApplication.focusWidget()
        if isinstance(focused, (QLineEdit, QAbstractSpinBox, QTextEdit, QPlainTextEdit)):
            return True
        return isinstance(focused, QComboBox) and focused.isEditable()

    def _arrows_go_to_player(self) -> bool:
        """Who owns the arrow keys right now.

        Fullscreen and Picture-in-Picture have no channel list, so playback
        always wins there. Windowed, the video takes them only while it holds
        focus - which it is given the moment playback starts - leaving arrow
        channel-surfing intact whenever the list is what you are looking at.
        """
        if self._fs_state or self._pip_state:
            return True
        focused = QApplication.focusWidget()
        if focused is None:
            return False
        return focused is self.player.surface or self.player.isAncestorOf(focused)

    def _handle_player_wheel(self, event, obj) -> bool:
        """Scroll over the video to change the volume, VLC's own convention.

        Gated on the surface itself rather than on focus, unlike the arrow
        keys: a wheel event is delivered to whatever the pointer is over, and
        hovering the video is the obvious way to reach for it - there is no
        reason to click it first the way the keyboard does. Hovering the
        surface already covers fullscreen and Picture-in-Picture, since it is
        never reparented for either; it just grows to fill them.

        `VideoSurface.wheelEvent` handles the case where the event reaches the
        widget directly. This filter is the other half: on X11/XWayland libVLC's
        embedded child window is the real event target and Qt routes the wheel
        to a bare QWindow, never to the QWidget - so an identity check on the
        surface would miss it. Hit-test the pointer against the surface instead.

        Every event handled here is claimed, whatever its direction, including a
        stray horizontal one: the surface has nothing of its own to do with a
        wheel event, and an unaccepted one is exactly the input macOS reads as a
        swipe between full-screen Spaces (the same failure already fixed for the
        scroll areas in BoundedScrollArea) - now doubly likely here, since
        fullscreen video is the most natural place to keep scrolling.
        """
        if not self.player.available:
            return False
        if self._in_bottom_zone(event.globalPosition().toPoint()):
            # Fullscreen's bottom band belongs to the sheet, not the volume.
            delta = event.angleDelta().y()
            if delta:
                self._bottom_zone_wheel(delta)
            event.accept()
            return True
        surface = self.player.surface
        if obj is not surface:
            # Only take over for the QWindow case; a real child widget with its
            # own use for the wheel (a menu, a list) must keep it.
            if not isinstance(obj, QWindow) or not surface.isVisible():
                return False
            local = surface.mapFromGlobal(event.globalPosition().toPoint())
            if not surface.rect().contains(local):
                return False
        delta = event.angleDelta().y()
        if delta:
            self._apply_video_wheel(delta, bool(event.modifiers() & Qt.ShiftModifier))
        event.accept()
        return True

    def _on_video_wheel(self, delta: int, modifiers: int):
        """VideoSurface.wheelEvent, for the events Qt does deliver to the widget."""
        if self._in_bottom_zone(QCursor.pos()):
            self._bottom_zone_wheel(delta)
            return
        if delta and self.player.available:
            self._apply_video_wheel(delta, bool(modifiers & Qt.ShiftModifier.value))

    def _apply_video_wheel(self, delta: int, seek: bool):
        """A wheel notch over the video: volume, or a seek while Shift is held.

        Matches VLC, where the plain wheel is volume and the timeline is what
        scrubs - Shift is the shortcut for reaching that without the bar.
        """
        if seek:
            step = SEEK_STEP_SECONDS if delta > 0 else -SEEK_STEP_SECONDS
            if self.player.seek_relative(step):
                self._key_feedback(f"Seek {step:+d}s")
            else:
                self._key_feedback("Live stream — cannot seek")
            return
        step = VOLUME_STEP if delta > 0 else -VOLUME_STEP
        self._key_feedback(f"Volume {self.player.bar.nudge_volume(step)}%")
        self.db.set_setting("volume", str(self.player.bar.volume.value()))

    def _handle_player_key(self, event) -> bool:
        """Returns True when the key was consumed as a player command."""
        if event.isAutoRepeat() and event.key() in (Qt.Key_Space, Qt.Key_M):
            return False
        key = event.key()

        if key == Qt.Key_Back:
            # The phone remote's Back: it closes what sits on top, then stops playback.
            # While something plays it never leaves fullscreen; once it has stopped, it does.
            if self._fs_state and self.drawer_open:
                self._close_drawer()
            elif self.series_open:
                self.close_series()
            elif self.search_open:
                self.close_search()
            elif self.home_open:
                self.close_home()
            elif self.player.available and self.player.has_media:
                self.player.stop()
                self._key_feedback("Stopped")
                if self._fs_state:
                    self.exit_fullscreen()      # stopped: back to the screen it started from
            elif self._fs_state:
                self.exit_fullscreen()          # nothing playing, nothing to hold fullscreen for
            return True

        if key == Qt.Key_Escape and self._fs_state:
            if self.drawer_open:
                self._close_drawer()
            else:
                self.exit_fullscreen()
            return True
        if key == Qt.Key_Escape and self._pip_state:
            self.exit_pip()
            return True
        if key == Qt.Key_Escape and self.series_open:
            self.close_series()
            return True
        if key == Qt.Key_Escape and self.search_open:
            self.close_search()
            return True
        if key == Qt.Key_Escape and self.home_open:
            self.close_home()
            return True
        if key == Qt.Key_Escape and self._app_fullscreen:
            self.exit_app_fullscreen()
            return True
        if key == Qt.Key_F11 and not self._fs_state and not self._pip_state:
            self.toggle_app_fullscreen()
            return True
        # Dialogs (VLSub, Effects) keep their own keyboard entirely — but the
        # test is "does another window own the focus", not "is this window
        # active". Going fullscreen leaves focusWidget() None and the window
        # reporting inactive, because the floating control bar is a separate
        # top-level; an activeWindow() test silently swallowed every key there.
        focused = QApplication.focusWidget()
        if focused is not None:
            owner = focused.window()
            if owner is not self and owner is not self._fs_overlay:
                return False
        elif QApplication.activeModalWidget() is not None:
            return False
        if not self.player.available or self._is_typing():
            return False

        if key == Qt.Key_Escape and self.player.has_media:
            # Nothing left to close: Esc (the remote's Back) stops what is playing.
            self.player.stop()
            self._key_feedback("Stopped")
            return True

        if key == Qt.Key_Space:
            self.player.toggle_pause()
            self._key_feedback("Pause" if not self.player.is_playing() else "Play")
            return True
        if key == Qt.Key_M:
            muted = self.player.bar.toggle_mute()
            self._key_feedback("Muted" if muted else "Unmuted")
            return True
        if key in (Qt.Key_BracketRight, Qt.Key_BracketLeft, Qt.Key_Equal):
            self._step_rate(key)
            return True

        if key in (Qt.Key_Left, Qt.Key_Right, Qt.Key_Up, Qt.Key_Down):
            if not self._arrows_go_to_player():
                return False
            if key in (Qt.Key_Left, Qt.Key_Right):
                step = SEEK_STEP_SECONDS if key == Qt.Key_Right else -SEEK_STEP_SECONDS
                if self.player.seek_relative(step):
                    self._key_feedback(f"Seek {step:+d}s")
                else:
                    self._key_feedback("Live stream — cannot seek")
            else:
                step = VOLUME_STEP if key == Qt.Key_Up else -VOLUME_STEP
                self._key_feedback(f"Volume {self.player.bar.nudge_volume(step)}%")
                self.db.set_setting("volume", str(self.player.bar.volume.value()))
            return True
        return False

    def _step_rate(self, key):
        rates = [0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 3.0, 4.0]
        if key == Qt.Key_Equal:
            rate = 1.0
        else:
            current = min(range(len(rates)),
                          key=lambda i: abs(rates[i] - self.player.rate()))
            step = 1 if key == Qt.Key_BracketRight else -1
            rate = rates[max(0, min(len(rates) - 1, current + step))]
        self.player.bar.apply_rate(rate)
        self._key_feedback(f"Speed {rate:.2f}x")

    def _key_feedback(self, message: str):
        """Say what the key did — otherwise there is no telling it worked.

        The VLC-style OSD over the video carries it in every mode; the status
        bar still shows it too when the window has one, and in fullscreen / PiP
        the floating control bar is popped back up as well so its slider and
        clock catch up with the change.
        """
        self._show_osd(message)
        if self._pip_state:
            self._pip_hold_ms = 1600
            self._set_controls_visible(True)
        elif self._fs_state:
            self._fs_idle_ms = 0
            self._set_controls_visible(True)
            self._restore_cursor()
        else:
            self.statusBar().showMessage(message, 1500)

    def _show_osd(self, text: str, msecs: int = 1300):
        """A brief caption over the video, the way VLC shows volume and seeks.

        Its own top-level, not a child widget: Qt cannot paint over libVLC's
        native video window, but a separate window sits above it fine - the same
        trick the fullscreen control bar uses. Positioned from the video
        surface's current screen rectangle, so it lands in the right place
        windowed, fullscreen and in Picture-in-Picture without special-casing.
        """
        surface = self.player.surface
        if not surface.isVisible():
            return
        if self._osd is None:
            osd = QLabel(None, Qt.Tool | Qt.FramelessWindowHint
                         | Qt.WindowStaysOnTopHint | Qt.WindowDoesNotAcceptFocus)
            osd.setObjectName("videoOsd")
            osd.setAttribute(Qt.WA_ShowWithoutActivating, True)
            osd.setAttribute(Qt.WA_TransparentForMouseEvents, True)
            osd.setAlignment(Qt.AlignCenter)
            osd.setStyleSheet(
                "#videoOsd { background: rgba(0,0,0,180); color: #fff;"
                " border-radius: 6px; padding: 8px 16px;"
                " font-size: 15px; font-weight: 600; }")
            self._osd = osd
        self._osd.setText(text)
        self._osd.adjustSize()
        top_left = surface.mapToGlobal(surface.rect().topLeft())
        x = top_left.x() + (surface.width() - self._osd.width()) // 2
        y = top_left.y() + int(surface.height() * 0.72)
        self._osd.move(max(top_left.x() + 8, x), y)
        self._osd.show()
        self._osd.raise_()
        self._osd_timer.start(msecs)

    def _hide_osd(self):
        self._osd_timer.stop()
        if self._osd is not None:
            self._osd.hide()

    # -------------------------------------------------------------- series

    def _build_home_page(self):
        self.home_page = HomePage(self.images)
        self.home_page.meta_provider = self._continue_meta
        self.home_page.cursorChanged.connect(self._hero_cursor)
        # Details for the billboard are fetched once the cursor has rested
        # on a title for a moment, not for every poster the arrows fly past.
        self._hero_timer = QTimer(self)
        self._hero_timer.setSingleShot(True)
        self._hero_timer.setInterval(450)
        self._hero_timer.timeout.connect(self._hero_fetch)
        self._hero_target = None
        self.home_page.itemActivated.connect(self._activate_home)
        self.home_page.favouriteToggled.connect(self.toggle_favourite_item)
        self.home_page.menuRequested.connect(self._poster_menu)
        self.home_page.seeAllRequested.connect(self._see_all_rail)
        self.home_page.unpinRequested.connect(self._unpin_rail)
        self.home_page.moveRequested.connect(self.move_rail)
        self.home_page.moreRequested.connect(self._load_more_home)
        self.home_page.topReached.connect(lambda: self._nav_enter(1))
        self._home_offset = 0
        self.stack.addWidget(self.home_page)

    @property
    def home_open(self) -> bool:
        return self.stack.currentWidget() is self.home_page

    def open_home(self):
        """The house icon, and where the app lands.

        The wall takes the keyboard so the arrows move its cursor straight away
        — with nothing playing there is nothing else for them to do, and a wall
        with no visible cursor looks inert.
        """
        self._reveal_browser()
        self._show_middle(self.home_page)
        self.refresh_home()
        self.home_page.setFocus(Qt.OtherFocusReason)

    def refresh_home(self, keep_scroll: bool = False):
        """Rebuilt on every visit: Continue Watching moves as you watch.

        Back to the first page, too. The wall is rebuilt each time it is opened
        anyway, and a cheap, predictable open beats restoring a deep scroll.
        `keep_scroll` is for a change made in place — a row moved, a pin taken
        off — where jumping to the top would lose what you were looking at.
        """
        self._home_offset = 0
        if self.playlist is None:
            self.home_page.show_sections([])
            return
        self.home_page.show_sections(home_sections(self.db, self.playlist.id),
                                     keep_scroll=keep_scroll)

    def _load_more_home(self):
        """The next page of rows, once the bottom of the wall is in sight."""
        keys = self.home_page.rail_keys()
        # The ceiling is checked here as well as before the request, because a
        # page of four asked for at forty-seven would sail past it.
        count = min(PAGE_SIZE, MAX_TOTAL_RAILS - len(keys))
        if self.playlist is None or count <= 0:
            self.home_page.append_sections([])
            return
        sections, self._home_offset = more_sections(
            self.db, self.playlist.id, set(keys), count=count,
            offset=self._home_offset)
        self.home_page.append_sections(sections)

    def close_home(self):
        self._show_middle(self.list_view)
        self._return_focus()

    # ------------------------------------------------------- the billboard

    def _hero_cursor(self, kind: str, row):
        """The homepage cursor moved: show what is known, fetch what is not."""
        self._hero_target = (kind, str(row[0]), row)
        info, complete = self._hero_info(kind, row)
        self.home_page.hero.set_content(info)
        self._hero_timer.stop()
        if not complete and self.playlist and self.playlist.is_xtream:
            self._hero_timer.start()

    def _hero_info(self, kind: str, row):
        """(billboard dict, whether the provider has already been asked)."""
        stream_id = str(row[0])
        info = {"title": str(row[1]), "kind": kind, "poster": row[2] or "",
                "art": "", "rating": row[3]}
        if not self.playlist:
            return info, True
        if kind == "series":
            detail = self._series_info(stream_id)
            seasons = self.db.scalar(
                "SELECT COUNT(DISTINCT season) FROM series_episodes "
                "WHERE playlist_id=? AND series_id=?", (self.playlist.id, stream_id)) or 0
            info.update({
                "art": detail.get("backdrop") or "",
                "plot": detail.get("plot") or "",
                "genre": detail.get("genre") or "",
                "release_date": detail.get("release_date") or "",
                "rating": detail.get("rating") or row[3],
                "seasons": seasons,
                "hint": "Enter to open the show",
            })
            return info, bool(detail)
        if kind == "movie":
            detail = self.db.one(
                "SELECT backdrop, plot, genre, release_date, rating, duration "
                "FROM movie_info WHERE playlist_id=? AND stream_id=?",
                (self.playlist.id, stream_id))
            if detail is not None:
                info.update({
                    "art": detail["backdrop"] or "",
                    "plot": detail["plot"] or "",
                    "genre": detail["genre"] or "",
                    "release_date": detail["release_date"] or "",
                    "rating": detail["rating"] or row[3],
                    "duration": detail["duration"] or "",
                })
            info["hint"] = "Enter to play"
            return info, detail is not None
        category = self.db.scalar(
            "SELECT c.name FROM streams s JOIN categories c ON c.playlist_id=s.playlist_id "
            "AND c.kind=s.kind AND c.category_id=s.category_id "
            "WHERE s.playlist_id=? AND s.kind=? AND s.stream_id=? LIMIT 1",
            (self.playlist.id, kind, stream_id))
        info.update({"genre": category or "", "hint": "Enter to watch"})
        return info, True

    def _hero_fetch(self):
        target = self._hero_target
        if target is None or not self.playlist:
            return
        kind, stream_id, _row = target
        db_path, playlist = self.db.path, self.playlist

        def job():
            from core import sync as sync_mod

            db = Database(db_path)
            try:
                if kind == "series":
                    sync_mod.fetch_episodes(db, playlist, stream_id)
                else:
                    sync_mod.fetch_movie_info(db, playlist, stream_id)
            finally:
                db.close()
            return True

        ThreadedTask.run(self, (kind, stream_id), job, self._hero_fetched)

    def _hero_fetched(self, token, result):
        target = self._hero_target
        if not result or target is None or (target[0], target[1]) != token:
            return          # the cursor has moved on, or the provider said no
        info, _ = self._hero_info(target[0], target[2])
        self.home_page.hero.set_content(info)

    def _continue_meta(self, kind: str, row) -> dict:
        """What the Continue Watching card says about one title.

        Progress from the last history record; for a show, the episode that
        record points at (its label, its title, and its still for the big
        card - the provider's series poster is portrait, the episode stills
        are not).
        """
        from ui.continue_rail import minutes_left

        if not self.playlist:
            return {}
        record = self.db.one(
            "SELECT episode_id, position_secs, duration_secs FROM history "
            "WHERE playlist_id=? AND kind=? AND stream_id=? "
            "ORDER BY watched_at DESC LIMIT 1",
            (self.playlist.id, kind, str(row[0])))
        if record is None:
            return {}
        duration = int(record["duration_secs"] or 0)
        position = int(record["position_secs"] or 0)
        meta = {
            "fraction": min(1.0, position / duration) if duration > 0 else 0.0,
            "left": minutes_left(position, duration),
            "caption": "",
            "still": "",
        }
        if kind == "series" and record["episode_id"]:
            episode = self.db.one(
                "SELECT season, episode_num, title, image FROM series_episodes "
                "WHERE playlist_id=? AND series_id=? AND episode_id=?",
                (self.playlist.id, str(row[0]), str(record["episode_id"])))
            if episode is not None:
                label, _ = episode_caption({
                    "season": episode["season"], "episode": episode["episode_num"],
                    "title": episode["title"] or ""}, str(row[1]))
                # "S03E04 · Old Friends" -> "S3 E4 • Old Friends"
                code, _, name = label.partition(" · ")
                season, _, number = code[1:].partition("E")
                meta["caption"] = (f"S{int(season)} E{int(number)}"
                                   + (f"  •  {name}" if name else ""))
                meta["still"] = episode["image"] or ""
        elif kind == "movie":
            meta["caption"] = str(row[1])
        return meta

    def _activate_home(self, kind: str, row):
        """Play from the wall without being thrown off it.

        The tab is deliberately *not* switched, unlike a search result: the
        homepage is somewhere you stay. play_item() is told which kind this is
        instead of reading it off the open tab, which is the only reason that
        is safe - otherwise a film played from here would be requested as a
        live stream and remembered under the wrong kind.
        """
        if kind == "series":
            self._select_tab("series")
            self.open_series(row)
            return
        self.play_item(row, kind=kind)

    def toggle_home_pin(self, node_type: str, payload, title: str):
        """Put a sidebar group or category on the homepage, or take it off.

        The pin lives in three places at once — the table, the sidebar glyph and
        the wall — so every route in comes through here rather than each caller
        remembering to update the other two.
        """
        if self.playlist is None or node_type not in ("group", "category"):
            return
        pinned = is_pinned(self.db, self.playlist.id, self.kind, node_type, payload)
        if pinned:
            unpin_rail(self.db, self.playlist.id, self.kind, node_type, payload)
        else:
            pin_rail(self.db, self.playlist.id, self.kind, node_type, payload,
                     title or str(payload))
        self._refresh_home_pins()
        self.statusBar().showMessage(
            f"{'Removed' if pinned else 'Added'} “{title}” "
            f"{'from' if pinned else 'to'} the homepage", 4000)

    def move_rail(self, key: str, delta: int):
        """Swap a homepage row with its neighbour, and remember the result.

        The whole visible order is stored rather than one row's new index, so
        the rule is simply "what you see is what is saved" — and a row that
        turns up later still lands where the app would have put it.
        """
        if self.playlist is None or not self.home_page.move_row(key, delta):
            return              # nothing to move past at the ends of the wall
        save_order(self.db, self.playlist.id, self.home_page.rail_keys())
        self.statusBar().showMessage(
            f"Moved “{self.home_page.rail_title(key)}” "
            f"{'down' if delta > 0 else 'up'}", 3000)

    def _unpin_rail(self, target):
        """The ✕ on a pinned rail, which knows its own kind."""
        kind, node_type, payload = target
        if self.playlist is None:
            return
        unpin_rail(self.db, self.playlist.id, kind, node_type, payload)
        self._refresh_home_pins()

    def _refresh_home_pins(self):
        """Put the sidebar glyph and the wall back in step with the table."""
        if self.playlist is None:
            return
        self.tree.set_home_pins(pin_keys(self.db, self.playlist.id), self.kind)
        if self.home_open:
            self.refresh_home(keep_scroll=True)

    def _category_menu(self, node_type: str, payload, title: str, position):
        menu = QMenu(self)
        menu.addAction("Show", lambda: self.on_node_selected(node_type, payload))
        if node_type in ("group", "category") and self.playlist is not None:
            pinned = is_pinned(self.db, self.playlist.id, self.kind,
                               node_type, payload)
            menu.addSeparator()
            menu.addAction(
                "Remove from homepage" if pinned else "Add to homepage",
                lambda: self.toggle_home_pin(node_type, payload, title),
            )
        menu.exec(position)

    def _see_all_rail(self, target):
        """A rail's "See all", handed to the sidebar node it corresponds to.

        Every rail below the personal two is one kind and one existing node, so
        this reuses on_node_selected rather than growing a second filter path.
        """
        kind, node_type, payload = target
        self._select_tab(kind)
        self.on_node_selected(node_type, payload)

    def _build_search_page(self):
        self.search_page = SearchPage(self.images)
        self.search_page.backRequested.connect(self.close_search)
        self.search_page.resultActivated.connect(self._activate_result)
        self.search_page.favouriteToggled.connect(self.toggle_favourite_item)
        self.search_page.menuRequested.connect(self._poster_menu)
        self.search_page.seeAllRequested.connect(self._see_all)
        self.search_page.searchRequested.connect(self._schedule_master_search)
        self.stack.addWidget(self.search_page)

        self._master_timer = QTimer(self)
        self._master_timer.setSingleShot(True)
        self._master_timer.setInterval(250)
        self._master_timer.timeout.connect(self._run_master_search)

    @property
    def search_open(self) -> bool:
        return self.stack.currentWidget() is self.search_page

    def open_search(self):
        """The magnifier and Ctrl+F, from wherever you happen to be."""
        if self.search_open:
            self.search_page.focus_field()
            return
        self._reveal_browser()
        self._show_middle(self.search_page)
        self.search_page.focus_field()
        self._run_master_search()

    def close_search(self):
        self._master_timer.stop()
        self._show_middle(self.list_view)
        self._return_focus()

    def _schedule_master_search(self, _term=""):
        self._master_timer.start()

    def _run_master_search(self):
        if self.playlist is None:
            return
        term = self.search_page.term()
        results = search_catalog(self.db, self.playlist.id, term)
        self.search_page.show_results(results, term)

    def _activate_result(self, kind: str, row):
        """Play or open a result found in a section other than the current tab.

        The tab is switched FIRST and deliberately: play_item() builds its URL
        and its history record from self.kind, so a film opened while the TV tab
        was selected would be requested as a live stream and remembered under
        the wrong kind.
        """
        if kind != self.kind:
            self._select_tab(kind)
        if kind == "series":
            self.open_series(row)
        else:
            self.close_search()
            self.play_item(row)

    def _select_tab(self, kind: str):
        for index, (value, _label) in enumerate(TABS):
            if value != kind:
                continue
            if self.tab_bar.currentIndex() != index:
                self.tab_bar.setCurrentIndex(index)     # drives _tab_changed
            elif (self.kind != kind
                    or self.stack.currentWidget() is not self.list_view):
                # Already on the tab, but either self.kind disagrees — and that
                # is what playback builds its URL from — or a page is covering
                # the list, in which case "go to this tab" still has work to do.
                self._tab_changed(index)
            return

    def _see_all(self, kind: str, term: str):
        """Hand the term to the tab's own filter rather than duplicating it."""
        self._select_tab(kind)
        self.close_search()
        self.item_search.setText(term)
        self.apply_item_filter()

    def _build_series_page(self):
        self.series_page = SeriesPage(self.images)
        self.series_page.backRequested.connect(self.close_series)
        self.series_page.topReached.connect(lambda: self._nav_enter(4))
        self.series_page.episodeActivated.connect(self._play_episode)
        self.series_page.episodeMenuRequested.connect(self._episode_menu)
        self.stack.addWidget(self.series_page)

    @property
    def series_open(self) -> bool:
        return self.stack.currentWidget() is self.series_page

    def close_series(self):
        self._show_middle(self.list_view)
        self._return_focus()

    EPISODE_COLUMNS = ("season, episode_num, episode_id, title, "
                       "container_extension, image, duration_secs")

    def _episode_rows(self, series_id) -> list:
        rows = self.db.query(
            f"SELECT {self.EPISODE_COLUMNS} FROM series_episodes "
            "WHERE playlist_id=? AND series_id=? ORDER BY season, episode_num",
            (self.playlist.id, str(series_id)),
        )
        cover = self._series_info(series_id).get("cover") or ""
        out = []
        for row in rows:
            out.append({
                "episode_id": row["episode_id"],
                "ext": row["container_extension"] or "mp4",
                "title": row["title"] or f"Episode {row['episode_num']}",
                "season": row["season"],
                "episode": row["episode_num"],
                # Most providers ship no per-episode still; the series cover is
                # what the reference screenshot falls back to as well.
                "image_url": row["image"] or cover,
            })
        return out

    def _series_info(self, series_id) -> dict:
        row = self.db.one(
            "SELECT cover, backdrop, plot, cast_list, director, genre,"
            " release_date, rating FROM series_info WHERE playlist_id=? AND series_id=?",
            (self.playlist.id, str(series_id)),
        )
        return dict(row) if row else {}

    def _series_history(self, series_id) -> dict:
        rows = self.db.query(
            "SELECT episode_id, position_secs, duration_secs, watched_at FROM history"
            " WHERE playlist_id=? AND kind='series' AND stream_id=? AND episode_id <> ''",
            (self.playlist.id, str(series_id)),
        )
        return {str(r["episode_id"]): (r["position_secs"], r["duration_secs"],
                                       r["watched_at"]) for r in rows}

    def open_series(self, row):
        self._current_item = row
        self._current_series = row
        self._reveal_browser()
        self.series_page.set_loading(row[1])
        self._show_middle(self.series_page)
        self.now_title.setText(row[1])

        episodes = self._episode_rows(row[0])
        # Both halves must be present: databases written before the series page
        # existed have episodes cached but no info row, and would otherwise show
        # six blank metadata lines forever.
        complete = bool(episodes and self._series_info(row[0]))
        if complete and not self._episodes_stale(row[0]):
            self._show_series(row[0])
            return
        if complete:
            # The cache is old but still worth looking at. Show it now and
            # refresh behind the page, so a slow or failed provider never hides
            # a show that is already on disk.
            self._show_series(row[0])
            self._refresh_series.add(str(row[0]))
        self._start_episode_fetch(row[0])

    def _start_episode_fetch(self, series_id):
        self._episode_thread = QThread(self)
        self._episode_worker = EpisodeWorker(self.db.path, self.playlist, series_id)
        self._episode_worker.moveToThread(self._episode_thread)
        self._episode_thread.started.connect(self._episode_worker.run)
        self._episode_worker.finished.connect(self._episodes_ready)
        self._episode_worker.finished.connect(self._episode_thread.quit)
        self._episode_thread.start()

    def _episodes_stale(self, series_id) -> bool:
        """Whether the cached episode list has earned a fresh look.

        Providers add seasons to an existing series without changing its
        catalog row, so a cached list used to be trusted forever. A catalog
        refresh also counts: seasons that arrived with it are exactly what the
        user pressing Refresh now is waiting for.
        """
        newest = self.db.scalar(
            "SELECT MAX(fetched_at) FROM series_episodes"
            " WHERE playlist_id=? AND series_id=?",
            (self.playlist.id, str(series_id)),
        )
        if sync_mod.episodes_stale(newest):
            return True
        return bool(self.playlist.last_sync_at and newest
                    and int(self.playlist.last_sync_at) > int(newest))

    def _episodes_ready(self, series_id, error):
        refreshing = str(series_id) in self._refresh_series
        self._refresh_series.discard(str(series_id))
        # The user may have opened another show while the provider was busy;
        # its page must not be repainted with this one's episodes.
        if self._current_series is None or str(self._current_series[0]) != str(series_id):
            return
        if error:
            # Cached episodes beat an error page. The account allows a single
            # connection, so a refetch fails outright whenever something is
            # playing - and the episodes are usually already on disk, only the
            # metadata is missing.
            if self._episode_rows(series_id):
                self._show_series(series_id)
                if refreshing:
                    # The page already shows the cached list; a refresh that
                    # failed is a status-bar note, not an error page.
                    self.statusBar().showMessage(
                        f"Could not refresh episodes — {error}", 8000)
                else:
                    self.series_page.set_error(
                        f"Showing what was already saved — {error}")
            else:
                self.series_page.set_error(f"Could not load episodes: {error}")
            return
        self._show_series(series_id)

    def _show_series(self, series_id):
        show = self._current_series[1] if self._current_series else ""
        info = self._series_info(series_id)
        if not info.get("cover") and self._current_series is not None:
            # Fall back to the catalog row's icon when the provider sent no
            # per-series cover with get_series_info.
            info["cover"] = self._current_series[2] or ""
        self.series_page.set_series(show, info, self._episode_rows(series_id),
                                    self._series_history(series_id))
        # The episodes only just arrived, so this is where the page becomes
        # worth pointing a keyboard at — not in open_series, which is often a
        # loading screen while the provider is asked.
        if not self.player_visible and self.series_open:
            self.series_page.setFocus(Qt.OtherFocusReason)

    def _play_episode(self, episode, resume_secs: int = 0):
        if not episode:
            return
        client = self.client()
        url = client.episode_url(episode["episode_id"], episode["ext"])
        self._current_episode = episode
        # Adopt the page's show and episode list only when the episode actually
        # came from that page. _current_series is whatever is being *browsed*,
        # and browsing a second show while a first one plays must not rename
        # what is playing, file its resume position under the wrong id, or swap
        # the queue out from under it.
        showing = self.series_page.episodes()
        if any(str(item["episode_id"]) == str(episode["episode_id"])
               for item in showing):
            self._episode_queue = showing
            self._playing_series = self._current_series
        show = self._playing_series[1] if self._playing_series else ""
        title = f"{show} — S{episode['season']:02d}E{episode['episode']:02d}"
        self.series_page.note_played(episode)
        self.now_title.setText(title)
        self.live_badge.hide()
        # The page stays. The video docks beside it, so playing episode four no
        # longer throws you back to the grid of every show you own.
        self._idle_timer.stop()
        self.set_player_visible(True)
        self._play_original_url = url
        self.player.play(self._cached_url(url, episode["ext"], False), title,
                         is_live=False, resume_secs=int(resume_secs or 0))
        self._go_fullscreen()

    def _episode_menu(self, episode, position):
        menu = QMenu(self)
        menu.addAction("Play", lambda: self._play_episode(episode))
        menu.addAction("⤓ Download episode", lambda: self._download_episode(episode))
        season = episode["season"]
        menu.addAction(
            "⤓ Download all episodes in season",
            lambda: [self._download_episode(item)
                     for item in self.series_page.episodes()
                     if item["season"] == season],
        )
        menu.exec(position)

    def _download_episode(self, episode, series=None):
        if not episode:
            return
        series = series or self._current_series or self._playing_series
        client = self.client()
        url = client.episode_url(episode["episode_id"], episode["ext"])
        self.downloads.enqueue(
            self.playlist.id, "series", series[0] if series else "",
            episode["title"], url,
            episode_id=str(episode["episode_id"]),
            show=series[1] if series else (episode.get("title") or "Series"),
            season=episode["season"], episode=episode["episode"], ext=episode["ext"],
        )
        self.statusBar().showMessage(f"Queued {episode['title']}", 4000)

    # ------------------------------------------------------------------ EPG

    def _clear_epg(self):
        while self.epg_box.count():
            widget = self.epg_box.takeAt(0).widget()
            if widget:
                widget.deleteLater()

    def _load_epg(self, row, kind: str | None = None):
        """Fetch the now/next listing without blocking the GUI.

        This used to be a synchronous request. Because `player.play()` only
        arms a timer, a blocking call here delayed the stream by its own
        duration: measured 525 ms of EPG before a single frame could start.
        """
        self._clear_epg()
        kind = kind or self.kind
        if kind != "live" or not self.playlist or not self.playlist.is_xtream:
            return
        stream_id = str(row[0])
        self._epg_token = stream_id

        cached = self._epg_cache.get(stream_id)
        if cached and (time.time() - cached[0]) < EPG_CACHE_SECONDS:
            self._render_epg(stream_id, cached[1])
            return

        label = QLabel("Loading guide…")
        label.setObjectName("epgEmpty")
        self.epg_box.addWidget(label)

        client = self.client()
        ThreadedTask.run(
            self, stream_id,
            lambda: client.short_epg(stream_id, limit=5),
            self._epg_ready,
        )

    def _epg_ready(self, token, listings):
        # The user may have moved on while this was in flight.
        if token != getattr(self, "_epg_token", None):
            return
        self._epg_cache[token] = (time.time(), listings or [])
        self._render_epg(token, listings or [])

    def _render_epg(self, token, listings):
        self._clear_epg()
        if not listings:
            label = QLabel("NO EPG FOUND")
            label.setObjectName("epgEmpty")
            self.epg_box.addWidget(label)
            return
        for entry in listings:
            start = (entry.get("start") or "")[11:16]
            end = (entry.get("end") or "")[11:16]
            label = QLabel(f"{start} – {end}   {entry['title']}")
            label.setWordWrap(True)
            self.epg_box.addWidget(label)

    # ------------------------------------------------- redirect prefetching

    def _prefetch_selected(self):
        index = self.list_view.currentIndex()
        if index.isValid():
            row = index.data(ROLE_ITEM)
            if row:
                self._prefetch_url(row)

    def _prefetch_url(self, row):
        """Resolve the portal's 302 while the user is still deciding.

        Doing it at play time gains nothing (the resolve itself costs ~700 ms);
        doing it on selection means VLC gets the CDN URL directly and starts in
        0.92 s instead of 1.75 s. Verified not to consume the account's single
        connection.
        """
        if not self.playlist or not self.playlist.is_xtream or self.kind == "series":
            return
        try:
            url = self.client().url_for(self.kind, row[0], row[4] or None)
        except Exception:
            return
        hit = self._resolved.get(url)
        if hit and (time.time() - hit[0]) < RESOLVED_TTL_SECONDS:
            return
        client = self.client()
        ThreadedTask.run(
            self, url,
            lambda: client.resolve_stream_url(url),
            self._prefetch_ready,
        )

    def _prefetch_ready(self, url, resolved):
        if resolved:
            self._resolved[url] = (time.time(), resolved)

    def _cached_url(self, url: str, ext: str, is_live: bool) -> str:
        """Route a VOD stream through the play-through disk cache.

        Playback still starts at once - the proxy serves bytes as they land -
        but the whole file accumulates on disk, so a dropped connection is
        patched invisibly and replays cost nothing. Live has no end to cache.
        """
        if is_live or not self.db.get_bool("cache_streams", True):
            return url
        try:
            return self.stream_cache.open(url, ext)
        except OSError as exc:
            self.statusBar().showMessage(f"Stream cache unavailable: {exc}", 6000)
            return url

    def _playable_url(self, url: str) -> str:
        """Use a freshly resolved CDN URL when we have one."""
        hit = self._resolved.get(url)
        if hit and (time.time() - hit[0]) < RESOLVED_TTL_SECONDS:
            return hit[1]
        return url

    # -------------------------------------------------------------- actions

    def toggle_favourite(self, index):
        row = index.data(ROLE_ITEM)
        if row is not None:
            self.toggle_favourite_item(index.data(ROLE_KIND) or self.kind, row)

    def toggle_favourite_item(self, kind: str, row):
        """The heart on any poster, wherever it was drawn."""
        if row is None or not self.playlist:
            return
        stream_id = str(row[0])
        if (kind, stream_id) in self._favourite_keys:
            self.db.execute(
                "DELETE FROM favourites WHERE playlist_id=? AND kind=? AND stream_id=?",
                (self.playlist.id, kind, stream_id),
            )
            self.statusBar().showMessage(f"Removed from favourites: {row[1]}", 3000)
        else:
            self.db.execute(
                "INSERT OR REPLACE INTO favourites(playlist_id, kind, stream_id, added_at)"
                " VALUES(?,?,?,?)",
                (self.playlist.id, kind, stream_id, int(time.time())),
            )
            self.statusBar().showMessage(f"Added to favourites: {row[1]}", 3000)
        self._load_favourite_keys()
        if kind == self.kind:
            self.model.set_favourites({sid for k, sid in self._favourite_keys if k == kind})
        self.invalidate_counts()
        # Everything showing a heart repaints; the home wall is rebuilt on
        # its next visit, so its Favourites row catches up then.
        self.list_view.viewport().update()
        if getattr(self, "home_page", None) is not None:
            self.home_page.repaint_rails()
        if getattr(self, "search_page", None) is not None:
            for section in self.search_page.findChildren(QWidget, "resultSection"):
                if hasattr(section, "repaint"):
                    section.repaint()

    def _poster_menu(self, kind: str, row, position):
        """Right-click on a poster anywhere outside the catalog grid."""
        if row is None:
            return
        menu = QMenu(self)
        if kind == "series":
            menu.addAction("Open show", lambda: self.open_series(row))
        else:
            menu.addAction("Play", lambda: self.play_item(row, kind=kind))
        favourite = (kind, str(row[0])) in self._favourite_keys
        menu.addAction("♥  Remove from favourites" if favourite else "♡  Add to favourites",
                       lambda: self.toggle_favourite_item(kind, row))
        menu.exec(position)

    def _load_favourite_keys(self):
        if not self.playlist:
            self._favourite_keys = set()
            return
        self._favourite_keys = {
            (r["kind"], str(r["stream_id"])) for r in self.db.query(
                "SELECT kind, stream_id FROM favourites WHERE playlist_id=?",
                (self.playlist.id,))
        }

    def _item_menu(self, point):
        index = self.list_view.indexAt(point)
        if not index.isValid():
            return
        row = index.data(ROLE_ITEM)
        menu = QMenu(self)
        if self.kind == "series":
            menu.addAction("Open episodes", lambda: self.open_series(row))
        else:
            menu.addAction("Play", lambda: self.play_item(row))
        menu.addAction(
            "Remove from favourites" if self.model.is_favourite(row[0])
            else "Add to favourites",
            lambda: self.toggle_favourite(index),
        )
        if self.kind == "movie":
            menu.addAction("⤓ Download", lambda: self.download_row(row))
        if self.kind == "live":
            menu.addAction("● Record…", lambda: self.record_row(row))
        menu.exec(self.list_view.viewport().mapToGlobal(point))

    def download_current(self):
        # While an episode is playing, _current_item is the series row; its id
        # is a series id and /movie/<series id> is refused by the portal. The
        # Download button means the episode in that case.
        if self._current_episode is not None:
            self._download_episode(
                self._current_episode,
                series=self._playing_series or self._current_series)
            return
        if self._current_item is None:
            self.statusBar().showMessage("Select something to download first", 4000)
            return
        if self.kind == "live":
            self.record_row(self._current_item)
        elif self.kind == "series":
            self.statusBar().showMessage(
                "Open the show and pick an episode to download", 4000)
        else:
            self.download_row(self._current_item)

    def download_row(self, row):
        if not self.playlist or not self.playlist.is_xtream:
            return
        # A series row has a series id, not a movie id. Queueing it as a movie
        # used to produce /movie/<series id>.mp4 and fail with 405/406/451.
        is_movie = self.db.scalar(
            "SELECT 1 FROM streams WHERE playlist_id=? AND kind='movie'"
            " AND stream_id=?",
            (self.playlist.id, str(row[0])),
        )
        if not is_movie:
            self.statusBar().showMessage(
                "That is a series — open it and pick an episode to download", 5000)
            return
        client = self.client()
        ext = row[4] or "mp4"
        url = client.movie_url(row[0], ext)
        self.downloads.enqueue(
            self.playlist.id, "movie", row[0], row[1], url, ext=ext
        )
        note = ""
        if self.downloads.blocked_by_playback:
            note = " — will start when playback stops (one connection)"
        self.statusBar().showMessage(f"Queued {row[1]}{note}", 6000)

    def record_row(self, row):
        minutes, ok = QInputDialog.getInt(
            self, "Record live channel",
            "A live channel has no end, so recording is time-limited.\n\nMinutes:",
            60, 1, 720,
        )
        if not ok:
            return
        client = self.client()
        url = client.live_url(row[0], "ts")
        self.downloads.record_live(
            self.playlist.id, row[0], row[1], url, minutes * 60, ext="ts"
        )
        self.statusBar().showMessage(f"Recording {row[1]} for {minutes} min", 6000)

    def choose_cache_size(self):
        from PySide6.QtWidgets import QInputDialog

        current = self.db.get_int("stream_cache_limit_gb", DEFAULT_LIMIT_GB)
        value, ok = QInputDialog.getInt(
            self, "Stream cache size", "Keep at most this many GB of cached streams:",
            current, 1, 500)
        if ok:
            self.db.set_setting("stream_cache_limit_gb", str(value))
            self.stream_cache.limit_bytes = value * 1024 ** 3

    def clear_stream_cache(self):
        freed = self.stream_cache.clear()
        self.statusBar().showMessage(f"Stream cache cleared ({freed // 1024 ** 2} MB freed)", 6000)

    def open_subtitles(self):
        title = self.now_title.text() or ""
        # The resolved CDN URL is what is actually playing, so it is the one
        # worth fingerprinting.
        url = self.player.current_url
        season = episode = 0
        playing = getattr(self, "_current_episode", None)
        if playing:
            season, episode = playing["season"], playing["episode"]
        dialog = SubtitleDialog(self, self.db, title, url, season, episode)
        dialog.subtitleChosen.connect(self._apply_subtitle)
        dialog.exec()

    def open_subtitle_file(self):
        from PySide6.QtWidgets import QFileDialog

        path, _ = QFileDialog.getOpenFileName(
            self, "Choose a subtitle file", "",
            "Subtitles (*.srt *.ass *.ssa *.sub *.vtt);;All files (*)",
        )
        if path:
            self._apply_subtitle(path)

    def _apply_subtitle(self, path):
        if self.player.add_subtitle_file(path):
            self.statusBar().showMessage(f"Subtitle applied: {Path(path).name}", 5000)
        else:
            self.statusBar().showMessage("Could not apply that subtitle", 5000)

    def open_in_vlc(self):
        url = self.player.current_url
        if not url:
            self.statusBar().showMessage("Nothing is playing", 4000)
            return
        binary = vlc_setup.vlc_app_binary()
        if binary is None:
            QMessageBox.information(
                self, "VLC not found",
                "The full VLC application was not found on this computer.",
            )
            return
        try:
            subprocess.Popen([str(binary), url])
            self.statusBar().showMessage("Opened in VLC", 4000)
        except Exception as exc:
            self.statusBar().showMessage(f"Could not launch VLC: {exc}", 6000)

    def open_in_mpv(self):
        url = self.player.current_url
        if not url:
            self.statusBar().showMessage("Nothing is playing", 4000)
            return
        binary = vlc_setup.mpv_app_binary()
        if binary is None:
            QMessageBox.information(
                self, "mpv not found",
                "mpv was not found on this computer. Install it (for example "
                "`sudo apt install mpv`) and try again.",
            )
            return
        try:
            subprocess.Popen([str(binary), url])
            self.statusBar().showMessage("Opened in mpv", 4000)
        except Exception as exc:
            self.statusBar().showMessage(f"Could not launch mpv: {exc}", 6000)

    def choose_download_dir(self):
        from PySide6.QtWidgets import QFileDialog

        current = str(self.downloads.root_dir())
        path = QFileDialog.getExistingDirectory(self, "Download folder", current)
        if path:
            self.db.set_setting("download_dir", path)
            self.player.snapshot_dir = str(Path(path) / "Snapshots")
            self.statusBar().showMessage(f"Downloads will go to {path}", 5000)

    def _toggle_hw(self, enabled):
        self.db.set_setting("hardware_decoding", "1" if enabled else "0")
        self.player.set_hardware_decoding(enabled)
        self.statusBar().showMessage(
            "Hardware decoding " + ("enabled" if enabled else "disabled"), 4000
        )

    def _toggle_autosync(self, enabled):
        if self.playlist:
            self.store.update(self.playlist.id, auto_sync=1 if enabled else 0)
            self.playlist = self.store.get(self.playlist.id)

    def _set_keychain_credentials(self, use_keychain: bool):
        from ui.subtitle_dialog import SECRET_PASSWORD, SECRET_USER

        self.db.set_setting("credential_store", "keyring" if use_keychain else "local")
        ids = [p.id for p in self.store.all()]
        playlists_mod.switch_store(
            self.db, to_local=not use_keychain,
            playlist_ids=ids, secret_names=(SECRET_USER, SECRET_PASSWORD))
        where = ("the system keychain" if use_keychain
                 else "this app's database (obfuscated, not encrypted)")
        QMessageBox.information(
            self, "Password storage",
            f"Passwords are now kept in {where}.\n\n"
            "Anything that couldn't be moved across just now — a locked "
            "keychain, say — will need re-entering in Playlists ▸ edit.")

    def show_about(self):
        QMessageBox.about(
            self, "About IPTV Player",
            "<b>IPTV Player</b><br><br>"
            "Xtream Codes and M3U client with embedded VLC playback.<br><br>"
            f"libVLC: {'found' if self.player.available else 'not found'}<br>"
            "Subtitles come from OpenSubtitles over the same keyless protocol "
            "VLSub uses — no API key needed.<br><br>"
            "Video playback is powered by VLC (VideoLAN).",
        )

    # ------------------------------------------------------------- shutdown

    def closeEvent(self, event):
        # Order matters: stop background producers before the objects they
        # signal into are destroyed.
        app = QApplication.instance()
        if app is not None:
            app.removeEventFilter(self)
        self._edge_timer.stop()
        if self._edges is not None:
            self._edges.close()
            self._edges = None
        self._osd_timer.stop()
        if self._osd is not None:
            self._osd.close()
            self._osd.deleteLater()
            self._osd = None
        if self._fs_state:
            self.exit_fullscreen()
        if self._pip_state:
            self.exit_pip()
        if self.search_open:
            self.close_search()
        if self._effects_dialog is not None:
            self._effects_dialog.close()
        ThreadedTask.drain()
        try:
            self.images.shutdown()
        except Exception:
            pass
        try:
            self.autosub.shutdown()
        except Exception:
            pass
        try:
            self.player.shutdown()
        except Exception:
            pass
        try:
            self.downloads.shutdown()
        except Exception:
            pass
        try:
            self.stream_cache.shutdown()
        except Exception:
            pass
        if self._sync_thread and self._sync_thread.isRunning():
            self._sync_worker.cancel()
            self._sync_thread.quit()
            self._sync_thread.wait(3000)
        super().closeEvent(event)
