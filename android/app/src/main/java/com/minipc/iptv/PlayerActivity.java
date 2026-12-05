package com.minipc.iptv;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PlayerActivity extends Activity {

    private ExoPlayer player;
    private TextView subtitleView;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private List<SrtParser.Cue> cues;
    private String lastCue = "";
    private String title;
    private String currentUrl;
    private String seriesId;
    private Source client;
    private PlayerView playerView;
    private String episodeLabel;
    private final java.util.List<Map<String, String>> subtitleChoices = new java.util.ArrayList<>();

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (cues != null && player != null) {
                long pos = player.getCurrentPosition();
                String text = "";
                for (SrtParser.Cue cue : cues) {
                    if (pos >= cue.startMs && pos <= cue.endMs) {
                        text = cue.text;
                        break;
                    }
                }
                if (!text.equals(lastCue)) {
                    lastCue = text;
                    subtitleView.setText(text);
                }
            }
            main.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String url = getIntent().getStringExtra("url");
        currentUrl = url;
        String name = getIntent().getStringExtra("name");
        title = name;
        seriesId = getIntent().getStringExtra("series_id");
        android.content.SharedPreferences p = getSharedPreferences("iptv", MODE_PRIVATE);
        client = SourceFactory.create(this);
        episodeLabel = getIntent().getStringExtra("episode");
        String kind = getIntent().getStringExtra("kind");
        ((TextView) findViewById(R.id.title)).setText(name == null ? "" : name);
        subtitleView = findViewById(R.id.subtitles);
        findViewById(R.id.btnSubs).setOnClickListener(v -> showSubtitleMenu());

        if (url == null || url.isEmpty()) {
            Toast.makeText(this, "No stream URL", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        DefaultHttpDataSource.Factory http =
                new DefaultHttpDataSource.Factory()
                        .setUserAgent("IPTVPlayer/1.0")
                        .setConnectTimeoutMs(15000)
                        .setReadTimeoutMs(20000)
                        .setAllowCrossProtocolRedirects(true);

        androidx.media3.datasource.DefaultDataSource.Factory anySource =
                new androidx.media3.datasource.DefaultDataSource.Factory(this, http);
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(anySource))
                .build();

        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            Log.i("PLAYER", "pip_supported="
                    + getPackageManager().hasSystemFeature(
                    android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE));
        }
        PlayerView view = findViewById(R.id.playerView);
        playerView = view;
        findViewById(R.id.btnPlayback).setOnClickListener(v -> showPlaybackMenu());
        findViewById(R.id.btnBack10).setOnClickListener(v -> seekBy(-10000));
        findViewById(R.id.btnFwd10).setOnClickListener(v -> seekBy(10000));
        if (getIntent() != null && getIntent().getBooleanExtra("pip", false)) {
            main.postDelayed(this::enterPip, 2500);
        }
        view.setPlayer(player);

        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                Toast.makeText(PlayerActivity.this,
                        "Playback error: " + error.getErrorCodeName(), Toast.LENGTH_LONG).show();
            }
        });

        player.setMediaItem(MediaItem.fromUri(Uri.parse(url)));
        player.setPlayWhenReady(true);
        player.prepare();
        main.post(ticker);

        if (name != null && !name.isEmpty()
                && !XtreamClient.KIND_LIVE.equals(kind)) {
            loadSubtitles(name);
        }
    }

    /**
     * VLSub lookup, attached as a real subtitle track so it shows up in the
     * player's own audio/subtitle menu instead of a bespoke dialog.
     */
    /** Desktop parity: when an episode ends, offer the next one. */
    private void offerNextEpisode() {
        Log.i("NEXT", "offer called series=" + seriesId + " label=" + episodeLabel);
        if (seriesId == null || episodeLabel == null) return;
        pool.execute(() -> {
            try {
                org.json.JSONObject info = client.seriesInfo(seriesId);
                org.json.JSONObject eps = info == null ? null : info.optJSONObject("episodes");
                if (eps == null) return;
                final java.util.List<String> labels = new java.util.ArrayList<>();
                final java.util.List<String> urls = new java.util.ArrayList<>();
                org.json.JSONArray seasons = eps.names();
                for (int i = 0; i < seasons.length(); i++) {
                    String season = seasons.getString(i);
                    org.json.JSONArray list = eps.optJSONArray(season);
                    if (list == null) continue;
                    for (int j = 0; j < list.length(); j++) {
                        org.json.JSONObject ep = list.getJSONObject(j);
                        labels.add("S" + season + "E" + ep.optString("episode_num") + " · "
                                + ep.optString("title"));
                        urls.add(client.episodeUrl(ep.optString("id"),
                                ep.optString("container_extension", "mkv")));
                    }
                }
                String[] next = EpisodeCatalog.nextAfter(eps, episodeLabel);
                if (next == null) return;
                final String nextUrl = client.episodeUrl(next[1], next[2]);
                final String nextLabel = next[0];
                Log.i("NEXT", "current=" + episodeLabel + " -> next=" + nextLabel);
                main.post(() -> new android.app.AlertDialog.Builder(this)
                        .setTitle("Up next")
                        .setMessage(nextLabel)
                        .setPositiveButton("Play", (d, w) -> {
                            android.content.Intent i = new android.content.Intent(this,
                                    PlayerActivity.class);
                            i.putExtra("url", nextUrl);
                            i.putExtra("name", title);
                            i.putExtra("kind", XtreamClient.KIND_SERIES);
                            i.putExtra("series_id", seriesId);
                            i.putExtra("episode", nextLabel);
                            startActivity(i);
                            finish();
                        })
                        .setNegativeButton("Cancel", null)
                        .show());
            } catch (Exception ignored) {
            }
        });
    }

    private void loadSubtitles(String title) {
        pool.execute(() -> {
            try {
                VlsubClient client = new VlsubClient();
                List<Map<String, String>> results = client.search(title);
                for (Map<String, String> row : results) {
                    String format = row.get("SubFormat");
                    String link = row.get("SubDownloadLink");
                    if (link == null) continue;
                    if (format != null && !format.equalsIgnoreCase("srt")) continue;
                    String text = client.fetch(link);
                    if (text == null || text.trim().isEmpty()) continue;

                    java.io.File dir = new java.io.File(getCacheDir(), "subs");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File file = new java.io.File(dir, "subtitle.srt");
                    try (java.io.FileWriter w = new java.io.FileWriter(file)) {
                        w.write(text);
                    }

                    final String lang = row.get("SubLanguageID");
                    main.post(() -> attachSubtitleTrack(file, lang));
                    return;
                }
            } catch (Exception e) {
                Log.e("IPTVSUB", "subtitle failed", e);
            }
        });
    }

    /** Speed, aspect and PiP — VLC's "advanced controls" equivalent. */
    private void showPlaybackMenu() {
        final String[] items = {"Speed · 0.75×", "Speed · 1×", "Speed · 1.25×", "Speed · 1.5×",
                "Speed · 2×", "Aspect · Fit", "Aspect · Fill", "Aspect · Zoom",
                "Picture in picture"};
        new android.app.AlertDialog.Builder(this)
                .setTitle("Playback")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: setSpeed(0.75f); break;
                        case 1: setSpeed(1f); break;
                        case 2: setSpeed(1.25f); break;
                        case 3: setSpeed(1.5f); break;
                        case 4: setSpeed(2f); break;
                        case 5: setAspect(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT); break;
                        case 6: setAspect(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL); break;
                        case 7: setAspect(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM); break;
                        case 8: enterPip(); break;
                    }
                })
                .show();
    }

    private void seekBy(long deltaMs) {
        if (player == null) return;
        long pos = Math.max(0, player.getCurrentPosition() + deltaMs);
        player.seekTo(pos);
        Log.i("PLAYER", "seek " + deltaMs + " -> " + pos + "/" + player.getDuration());
        Toast.makeText(this, (deltaMs > 0 ? "+" : "") + (deltaMs / 1000) + "s",
                Toast.LENGTH_SHORT).show();
    }

    private void setSpeed(float speed) {
        if (player == null) return;
        player.setPlaybackSpeed(speed);
        Log.i("PLAYER", "speed=" + speed);
        Toast.makeText(this, "Speed " + speed + "×", Toast.LENGTH_SHORT).show();
    }

    private void setAspect(int mode) {
        if (playerView == null) return;
        playerView.setResizeMode(mode);
        Log.i("PLAYER", "resize=" + mode);
        Toast.makeText(this, "Aspect mode " + mode, Toast.LENGTH_SHORT).show();
    }

    private void enterPip() {
        if (android.os.Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "PiP needs Android 8+", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!getPackageManager().hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, "This device has no PiP support", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder().build());
            Log.i("PLAYER", "pip_entered");
        } catch (Exception e) {
            Toast.makeText(this, "PiP failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** Subtitle language picker: Off + VLSub results, applied by re-preparing. */
    private void showSubtitleMenu() {
        final java.util.List<String> labels = new java.util.ArrayList<>();
        final java.util.List<Runnable> actions = new java.util.ArrayList<>();

        labels.add("Off");
        actions.add(this::clearSubtitleTrack);

        if (title == null || title.trim().isEmpty()) {
            showMenu(labels, actions);
            return;
        }
        Toast.makeText(this, "Looking for subtitles…", Toast.LENGTH_SHORT).show();
        pool.execute(() -> {
            try {
                java.util.List<Map<String, String>> results = new VlsubClient().search(title);
                final java.util.List<Map<String, String>> top = new java.util.ArrayList<>();
                for (Map<String, String> r : results) {
                    if (r.get("SubDownloadLink") != null) top.add(r);
                    if (top.size() >= 12) break;
                }
                main.post(() -> {
                    for (Map<String, String> r : top) {
                        String lang = r.get("SubLanguageID");
                        String file = r.get("SubFileName");
                        labels.add((lang == null ? "?" : lang) + " · "
                                + (file == null ? "subtitle" : file));
                        final Map<String, String> chosen = r;
                        actions.add(() -> switchSubtitle(chosen));
                    }
                    showMenu(labels, actions);
                });
            } catch (Exception e) {
                main.post(() -> showMenu(labels, actions));
            }
        });
    }

    private void showMenu(java.util.List<String> labels, java.util.List<Runnable> actions) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Subtitles")
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .show();
    }

    private void switchSubtitle(Map<String, String> row) {
        pool.execute(() -> {
            try {
                String text = new VlsubClient().fetch(row.get("SubDownloadLink"));
                if (text == null || text.trim().isEmpty()) return;
                java.io.File dir = new java.io.File(getCacheDir(), "subs");
                if (!dir.exists()) dir.mkdirs();
                java.io.File file = new java.io.File(dir, "subtitle.srt");
                try (java.io.FileWriter w = new java.io.FileWriter(file)) {
                    w.write(text);
                }
                final String lang = row.get("SubLanguageID");
                main.post(() -> attachSubtitleTrack(file, lang));
            } catch (Exception e) {
                main.post(() -> Toast.makeText(this, "Subtitle download failed",
                        Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void clearSubtitleTrack() {
        if (player == null || currentUrl == null) return;
        long pos = player.getCurrentPosition();
        player.setMediaItem(new MediaItem.Builder().setUri(currentUrl).build(), pos);
        player.prepare();
        player.setPlayWhenReady(true);
        Toast.makeText(this, "Subtitles off", Toast.LENGTH_SHORT).show();
    }

    /** Re-prepares the same URL with the subtitle attached, keeping the position. */
    private void attachSubtitleTrack(java.io.File file, String lang) {
        if (player == null) return;
        long pos = player.getCurrentPosition();
        MediaItem.SubtitleConfiguration sub =
                new MediaItem.SubtitleConfiguration.Builder(android.net.Uri.fromFile(file))
                        .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage(lang == null ? "en" : lang)
                        .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                        .build();
        MediaItem item = new MediaItem.Builder()
                .setUri(currentUrl)
                .setSubtitleConfigurations(java.util.Collections.singletonList(sub))
                .build();
        player.setMediaItem(item, pos);
        player.prepare();
        player.setPlayWhenReady(true);
        Toast.makeText(this, "Subtitle track added · " + (lang == null ? "en" : lang),
                Toast.LENGTH_SHORT).show();
        main.postDelayed(() -> {
            if (player == null) return;
            StringBuilder sb = new StringBuilder();
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                sb.append("type=").append(g.getType()).append(" n=").append(g.length).append(" [");
                for (int i = 0; i < g.length; i++) {
                    sb.append(g.getTrackFormat(i).language).append(",");
                }
                sb.append("] ");
            }
            Log.i("IPTVSUB", "tracks: " + sb);
        }, 3000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(ticker);
        if (player != null) {
            player.release();
            player = null;
        }
        pool.shutdownNow();
    }
}
