package com.minipc.iptv;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Desktop-style search: category sidebar on the left, results grouped into
 * TV / MOVIES / SERIES sections as compact rows with a favourite marker.
 */
public class SearchActivity extends Activity {

    static final String EXTRA_KIND = "kind";
    static final String KIND_ALL = "all";

    private static final int MAX_RESULTS = 400;

    static final class Section {
        final String label;
        final String kind;

        Section(String label, String kind) {
            this.label = label;
            this.kind = kind;
        }
    }

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ImageLoader images = new ImageLoader();

    private final List<Channel> live = new ArrayList<>();
    private final List<Channel> vod = new ArrayList<>();
    private final List<Channel> series = new ArrayList<>();

    private String mode = "all";
    private volatile int filterGen = 0;

    private XtreamClient client;
    private EditText input;
    private LinearLayout resultsRails;
    private RecyclerView filters;
    private ProgressBar progress;
    private TextView count;
    private TextView hint;
    private LinearLayout historyRow;
    private android.widget.HorizontalScrollView historyScroll;
    private FilterAdapter filterAdapter;

    private final List<Section> sections = new ArrayList<>();

    private static final String HISTORY_KEY = "search_history";
    private static final int HISTORY_MAX = 8;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_search);

        String initial = getIntent().getStringExtra(EXTRA_KIND);
        if (initial == null) initial = KIND_ALL;
        mode = initial;
        sections.add(new Section("TV", XtreamClient.KIND_LIVE));
        sections.add(new Section("MOVIES", XtreamClient.KIND_VOD));
        sections.add(new Section("SERIES", XtreamClient.KIND_SERIES));

        android.content.SharedPreferences p = getSharedPreferences("iptv", MODE_PRIVATE);
        client = new XtreamClient(p.getString("host", MainActivity.DEF_HOST),
                p.getString("user", MainActivity.DEF_USER),
                p.getString("pass", MainActivity.DEF_PASS));

        input = findViewById(R.id.searchInput);
        resultsRails = findViewById(R.id.resultsRails);
        filters = findViewById(R.id.filters);
        progress = findViewById(R.id.progress);
        count = findViewById(R.id.resultCount);
        hint = findViewById(R.id.hint);
        historyRow = findViewById(R.id.historyRow);
        historyScroll = findViewById(R.id.historyScroll);
        findViewById(R.id.back).setOnClickListener(v -> finish());

        filters.setLayoutManager(new LinearLayoutManager(this));
        filterAdapter = new FilterAdapter();
        filters.setAdapter(filterAdapter);

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                main.removeCallbacks(filterTask);
                main.postDelayed(filterTask, 180);
            }
        });

        buildHistory();
        load();
    }

    private static String labelOf(String kind) {
        if (XtreamClient.KIND_VOD.equals(kind)) return "MOVIES";
        if (XtreamClient.KIND_SERIES.equals(kind)) return "SERIES";
        return "TV";
    }

    private List<Channel> sourceForMode() {
        switch (mode) {
            case XtreamClient.KIND_LIVE: return live;
            case XtreamClient.KIND_VOD: return vod;
            case XtreamClient.KIND_SERIES: return series;
            case "fav": {
                List<Channel> out = new ArrayList<>();
                out.addAll(Store.favorites(this, XtreamClient.KIND_LIVE));
                out.addAll(Store.favorites(this, XtreamClient.KIND_VOD));
                out.addAll(Store.favorites(this, XtreamClient.KIND_SERIES));
                return out;
            }
            case "cont": {
                List<Channel> out = new ArrayList<>();
                for (String k : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                        XtreamClient.KIND_SERIES}) {
                    Channel c = Store.continueFor(this, k);
                    if (c != null) out.add(c);
                }
                return out;
            }
            default: {
                List<Channel> out = new ArrayList<>();
                out.addAll(live);
                out.addAll(vod);
                out.addAll(series);
                return out;
            }
        }
    }

    private void load() {
        progress.setVisibility(View.VISIBLE);
        hint.setVisibility(View.GONE);

        pool.execute(() -> {
            try {
                List<Channel> l = client.streams(XtreamClient.KIND_LIVE, null);
                main.post(() -> {
                    live.clear();
                    live.addAll(l);
                    progress.setVisibility(View.GONE);
                    updateCounts();
                    requestFilter();
                    input.requestFocus();
                });
            } catch (Exception e) {
                main.post(() -> fail(e));
            }
            try {
                List<Channel> s = client.streams(XtreamClient.KIND_SERIES, null);
                main.post(() -> {
                    series.clear();
                    series.addAll(s);
                    updateCounts();
                    requestFilter();
                });
            } catch (Exception ignored) {
            }
            try {
                List<Channel> v = client.streams(XtreamClient.KIND_VOD, null);
                main.post(() -> {
                    vod.clear();
                    vod.addAll(v);
                    updateCounts();
                    requestFilter();
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void fail(Exception e) {
        progress.setVisibility(View.GONE);
        hint.setVisibility(View.VISIBLE);
        hint.setText("Failed: " + e.getMessage());
    }

    private void updateCounts() {
        filterAdapter.notifyDataSetChanged();
    }

    private final Runnable filterTask = this::requestFilter;

    private void requestFilter() {
        final String q = input.getText().toString();
        final List<Channel> source = sourceForMode();
        final int gen = ++filterGen;

        pool.execute(() -> {
            List<Channel> l = new ArrayList<>(), v = new ArrayList<>(), sr = new ArrayList<>();
            for (Channel c : source) {
                if (!q.trim().isEmpty() && !SearchFilter.matches(c.name, q)) continue;
                if (XtreamClient.KIND_LIVE.equals(c.kind)) {
                    if (l.size() < 20) l.add(c);
                } else if (XtreamClient.KIND_VOD.equals(c.kind)) {
                    if (v.size() < 20) v.add(c);
                } else if (sr.size() < 20) {
                    sr.add(c);
                }
            }
            final List<Channel> fl = l, fv = v, fs = sr;
            main.post(() -> {
                if (gen != filterGen) return;
                render(fl, fv, fs);
                if (historyScroll != null) {
                    historyScroll.setVisibility(q.trim().isEmpty() ? View.VISIBLE : View.GONE);
                }
                int total = fl.size() + fv.size() + fs.size();
                boolean empty = total == 0;
                hint.setVisibility(empty ? View.VISIBLE : View.GONE);
                hint.setText(q.trim().isEmpty() ? "Type to search" : "No matches");
                count.setText(q.trim().isEmpty()
                        ? String.format(Locale.US, "%d titles · %s", source.size(), filterLabel(mode))
                        : String.format(Locale.US, "%d matches", total));
            });
        });
    }

    private void render(List<Channel> liveItems, List<Channel> movieItems,
                        List<Channel> seriesItems) {
        resultsRails.removeAllViews();
        addRail("TV", liveItems, false);
        addRail("MOVIES", movieItems, true);
        addRail("SERIES", seriesItems, true);
    }

    private void addRail(String title, List<Channel> items, boolean poster) {
        if (items.isEmpty()) return;
        View rail = LayoutInflater.from(this).inflate(R.layout.rail, resultsRails, false);
        ((TextView) rail.findViewById(R.id.railTitle)).setText(title);
        rail.findViewById(R.id.seeAll).setVisibility(View.GONE);
        rail.findViewById(R.id.railChevron).setVisibility(View.GONE);
        RecyclerView list = rail.findViewById(R.id.railList);
        list.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        list.setAdapter(new ItemAdapter(items, poster));
        resultsRails.addView(rail);
    }

    private String filterLabel(String m) {
        if ("fav".equals(m)) return "Favorites";
        if ("cont".equals(m)) return "Continue Watching";
        if (KIND_ALL.equals(m)) return "All";
        return labelOf(m);
    }

    // ---- history ----

    private java.util.List<String> readHistory() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(
                    getSharedPreferences("iptv", MODE_PRIVATE).getString(HISTORY_KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) out.add(arr.getString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private void recordHistory(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return;
        java.util.List<String> hist = readHistory();
        hist.remove(q);
        hist.add(0, q);
        while (hist.size() > HISTORY_MAX) hist.remove(hist.size() - 1);
        org.json.JSONArray arr = new org.json.JSONArray();
        for (String h : hist) arr.put(h);
        getSharedPreferences("iptv", MODE_PRIVATE).edit()
                .putString(HISTORY_KEY, arr.toString()).apply();
        buildHistory();
    }

    private void buildHistory() {
        if (historyRow == null) return;
        historyRow.removeAllViews();
        java.util.List<String> hist = readHistory();
        if (hist.isEmpty()) {
            historyScroll.setVisibility(View.GONE);
            return;
        }
        for (String h : hist) {
            TextView chip = new TextView(this);
            chip.setText(h);
            chip.setTextColor(0xFFE5E5E5);
            chip.setTextSize(13);
            chip.setPadding(28, 12, 28, 12);
            chip.setBackgroundResource(R.drawable.chip_bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = 10;
            chip.setLayoutParams(lp);
            chip.setFocusable(true);
            chip.setClickable(true);
            chip.setOnClickListener(v -> {
                input.setText(h);
                input.setSelection(h.length());
                requestFilter();
            });
            historyRow.addView(chip);
        }
        historyScroll.setVisibility(View.VISIBLE);
    }

    // ---- playback ----

    private void play(Channel ch) {
        if (XtreamClient.KIND_SERIES.equals(ch.kind)) {
            Toast.makeText(this, "Loading episodes…", Toast.LENGTH_SHORT).show();
            pool.execute(() -> {
                try {
                    String url = client.firstEpisodeUrl(ch.id);
                    main.post(() -> {
                        if (url == null) Toast.makeText(this, "No episodes", Toast.LENGTH_LONG).show();
                        else open(ch, url);
                    });
                } catch (Exception e) {
                    main.post(() -> Toast.makeText(this, "Error: " + e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            });
            return;
        }
        open(ch, XtreamClient.KIND_VOD.equals(ch.kind)
                ? client.movieUrl(ch.id, ch.ext)
                : client.liveUrl(ch.id));
    }

    private void open(Channel ch, String url) {
        recordHistory(input.getText().toString());
        Store.setContinue(this, ch);
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra("url", url);
        i.putExtra("name", ch.name);
        i.putExtra("kind", ch.kind);
        startActivity(i);
    }

    private void showDetails(Channel ch) {
        boolean fav = Store.isFavorite(this, ch.kind, ch.id);
        String meta = XtreamClient.KIND_VOD.equals(ch.kind) ? "Movie"
                : XtreamClient.KIND_SERIES.equals(ch.kind) ? "Series" : "Live TV";
        if (ch.rating != null && !ch.rating.isEmpty() && !"0".equals(ch.rating)) {
            meta += "   ★ " + ch.rating;
        }
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle(ch.name)
                .setMessage(meta)
                .setPositiveButton("▶ Play", (d, w) -> play(ch))
                .setNeutralButton(fav ? "★ Remove favorite" : "☆ Add favorite", (d, w) -> {
                    Store.toggleFavorite(this, ch);
                    Toast.makeText(this, "Favorites updated", Toast.LENGTH_SHORT).show();
                    filterAdapter.notifyDataSetChanged();
                    requestFilter();
                })
                .setNegativeButton("Close", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                .requestFocus());
        dlg.show();
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && input.hasFocus()
                && resultsRails.getChildCount() > 0) {
            resultsRails.requestFocus();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------------- adapters ----------------

    private class FilterAdapter extends RecyclerView.Adapter<FilterAdapter.Holder> {
        private final String[] modes = {KIND_ALL, XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES, "fav", "cont"};
        private final String[] labels = {"ALL", "TV", "MOVIES", "SERIES", "FAVOURITES",
                "CONTINUE WATCHING"};

        class Holder extends RecyclerView.ViewHolder {
            final TextView label;
            final TextView countView;

            Holder(View v) {
                super(v);
                label = v.findViewById(R.id.label);
                countView = v.findViewById(R.id.count);
                v.setOnClickListener(x -> {
                    mode = modes[getAdapterPosition()];
                    notifyDataSetChanged();
                    requestFilter();
                });
                v.setOnFocusChangeListener((view, focused) -> {
                    if (focused) {
                        mode = modes[getAdapterPosition()];
                        notifyDataSetChanged();
                    }
                });
            }
        }

        private int countFor(String m) {
            switch (m) {
                case KIND_ALL: return live.size() + vod.size() + series.size();
                case XtreamClient.KIND_LIVE: return live.size();
                case XtreamClient.KIND_VOD: return vod.size();
                case XtreamClient.KIND_SERIES: return series.size();
                case "fav": return Store.favoriteCount(SearchActivity.this, XtreamClient.KIND_LIVE)
                        + Store.favoriteCount(SearchActivity.this, XtreamClient.KIND_VOD)
                        + Store.favoriteCount(SearchActivity.this, XtreamClient.KIND_SERIES);
                default: {
                    int n = 0;
                    for (String k : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                            XtreamClient.KIND_SERIES}) {
                        if (Store.continueFor(SearchActivity.this, k) != null) n++;
                    }
                    return n;
                }
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_filter, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            String m = modes[position];
            h.label.setText(labels[position]);
            h.countView.setText(String.format(Locale.US, "%,d", countFor(m)));
            h.itemView.setSelected(m.equals(mode));
        }

        @Override
        public int getItemCount() {
            return modes.length;
        }
    }

    private class ItemAdapter extends RecyclerView.Adapter<ItemAdapter.Holder> {
        private final List<Channel> items;
        private final boolean poster;

        ItemAdapter(List<Channel> items, boolean poster) {
            this.items = items;
            this.poster = poster;
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView name;
            final ImageView logo;
            final TextView initial;

            Holder(View v) {
                super(v);
                name = v.findViewById(R.id.name);
                logo = v.findViewById(R.id.logo);
                initial = v.findViewById(R.id.initial);
                v.setOnClickListener(x -> showDetails(items.get(getAdapterPosition())));
                v.setOnFocusChangeListener((view, has) -> view.animate()
                        .scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f)
                        .setDuration(90).start());
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(poster ? R.layout.item_poster : R.layout.item_tile, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            Channel c = items.get(position);
            h.name.setText(c.name);
            TextView star = h.itemView.findViewById(R.id.star);
            if (star != null) {
                star.setVisibility(Store.isFavorite(SearchActivity.this, c.kind, c.id)
                        ? View.VISIBLE : View.GONE);
            }
            String nm = c.name == null ? "" : c.name.trim();
            h.initial.setText(nm.isEmpty() ? "?" : nm.substring(0, 1).toUpperCase(Locale.ROOT));
            h.initial.setVisibility(View.VISIBLE);
            if (c.logo != null && !c.logo.trim().isEmpty()) {
                images.load(c.logo, h.logo, () -> h.initial.setVisibility(View.GONE));
            }
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }
}
