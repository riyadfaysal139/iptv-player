package com.minipc.iptv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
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
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;

public class MainActivity extends Activity {

    // Filled from local.properties at build time (never committed).
    static final String DEF_HOST = BuildConfig.DEF_HOST;
    static final String DEF_USER = BuildConfig.DEF_USER;
    static final String DEF_PASS = BuildConfig.DEF_PASS;

    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final ExecutorService userPool = Executors.newFixedThreadPool(2);
    private final ExecutorService bgPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bg-sync");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final long TTL_MS = 24L * 60 * 60 * 1000;
    private CacheStore store;
    private long perfTabStart;
    private int createdCards;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ImageLoader images = new ImageLoader();

    private SharedPreferences prefs;
    private Source client;

    private FrameLayout homePane;
    private LinearLayout gridPane;
    private LinearLayout railsContainer;
    private LinearLayout tabRails;
    private RecyclerView categoryList;
    private RecyclerView channelGrid; // current pane
    private final java.util.Map<String, RecyclerView> grids = new java.util.HashMap<>();
    private final java.util.Map<String, List<Channel>> dataByKind = new java.util.HashMap<>();
    private final java.util.Map<String, GridAdapter> adaptersByKind = new java.util.HashMap<>();
    private ProgressBar progress;
    private TextView status;
    private TextView chip;
    private TextView updated;
    private TextView itemCount;

    private TextView heroTitle;
    private TextView heroMeta;
    private TextView heroDesc;
    private ImageView heroArt;
    private View hero;
    private String heroUrl;

    private TextView[] tabViews;
    private int currentTab = 0;
    private String kind = XtreamClient.KIND_LIVE;

    private final List<Category> categories = new ArrayList<>();
    private List<Channel> gridItems;
    private CategoryAdapter categoryAdapter;
    private GridAdapter gridAdapter;
    private int selectedCategory = -1;
    private boolean homeLoaded = false;
    private int homeRailOffset;
    static final String CAT_CONTINUE = "__continue";
    static final String CAT_FAV = "__fav";

    private final List<RecyclerView> railOrder = new ArrayList<>();
    private final java.util.Map<RecyclerView, Integer> railMemory = new java.util.HashMap<>();

    static class Rail {
        final String title;
        final String categoryId;
        final List<Channel> items;
        final String kind;

        Rail(String title, String categoryId, List<Channel> items, String kind) {
            this.title = title;
            this.categoryId = categoryId;
            this.items = items;
            this.kind = kind;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences("iptv", MODE_PRIVATE);
        store = new CacheStore(this);
        DailySync.runIfDue(this);
        client = SourceFactory.create(this);
        Cache.warm(client);

        homePane = findViewById(R.id.homePane);
        gridPane = findViewById(R.id.gridPane);
        railsContainer = findViewById(R.id.rails);
        tabRails = findViewById(R.id.tabRails);
        categoryList = findViewById(R.id.categoryList);
        setupGrid(findViewById(R.id.gridLive), XtreamClient.KIND_LIVE);
        setupGrid(findViewById(R.id.gridVod), XtreamClient.KIND_VOD);
        setupGrid(findViewById(R.id.gridSeries), XtreamClient.KIND_SERIES);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        chip = findViewById(R.id.chip);
        updated = findViewById(R.id.updated);
        itemCount = findViewById(R.id.itemCount);
        heroTitle = findViewById(R.id.heroTitle);
        heroMeta = findViewById(R.id.heroMeta);
        heroDesc = findViewById(R.id.heroDesc);
        heroArt = findViewById(R.id.heroArt);
        hero = findViewById(R.id.hero);

        chip.setText(shortHost());
        updated.setText("updated " + android.text.format.DateFormat.format(
                "dd MMM HH:mm", System.currentTimeMillis()));

        findViewById(R.id.searchIcon).setOnClickListener(v -> openSearch());

        tabViews = new TextView[]{
                findViewById(R.id.tabHome), findViewById(R.id.tabTv),
                findViewById(R.id.tabMovies), findViewById(R.id.tabSeries)};
        for (int i = 0; i < tabViews.length; i++) {
            final int idx = i;
            tabViews[i].setOnClickListener(v -> selectTab(idx));
            final Runnable[] pending = new Runnable[1];
            tabViews[i].setOnFocusChangeListener((v, has) -> {
                if (pending[0] != null) v.removeCallbacks(pending[0]);
                if (!has) return;
                pending[0] = () -> {
                    if (currentTab != idx) selectTab(idx);
                };
                v.postDelayed(pending[0], 700);
            });
            tabViews[i].setTextColor(getColorStateList(R.color.tab_text));
        }

        categoryAdapter = new CategoryAdapter();
        categoryList.setLayoutManager(new LinearLayoutManager(this));
        categoryList.setItemAnimator(null);
        categoryList.setHasFixedSize(true);
        categoryList.setAdapter(categoryAdapter);
        channelGrid = grids.get(XtreamClient.KIND_LIVE);
        gridItems = dataByKind.get(XtreamClient.KIND_LIVE);
        gridAdapter = adaptersByKind.get(XtreamClient.KIND_LIVE);

        selectTab(0);
        tabViews[0].post(() -> tabViews[0].requestFocus());
        main.postDelayed(this::prewarmAllPanes, 700);

    }

    private String shortHost() {
        return host().replace("http://", "").replace("https://", "");
    }

    private String host() {
        return PlaylistStore.active(this).host;
    }

    private String user() {
        return PlaylistStore.active(this).user;
    }

    private String pass() {
        return PlaylistStore.active(this).pass;
    }

    // ---------------- tabs ----------------

    private void selectTab(int index) {
        currentTab = index;
        perfTabStart = System.nanoTime();
        final Thread mt = Looper.getMainLooper().getThread();
        new Thread(() -> {
            try { Thread.sleep(150); } catch (Exception ignored) { }
            StringBuilder sb = new StringBuilder();
            for (StackTraceElement el : mt.getStackTrace()) sb.append(el).append(" | ");
            Log.i("PERF", "main_stack: " + sb);
        }).start();
        for (int i = 0; i < tabViews.length; i++) tabViews[i].setSelected(i == index);

        if (index == 0) {
            homePane.setVisibility(View.VISIBLE);
            gridPane.setVisibility(View.GONE);
            if (!homeLoaded) loadHome();
        } else {
            homePane.setVisibility(View.GONE);
            gridPane.setVisibility(View.VISIBLE);
            kind = index == 1 ? XtreamClient.KIND_LIVE
                    : index == 2 ? XtreamClient.KIND_VOD : XtreamClient.KIND_SERIES;
            channelGrid = grids.get(kind);
            gridItems = dataByKind.get(kind);
            gridAdapter = adaptersByKind.get(kind);
            for (String kk : grids.keySet()) {
                grids.get(kk).setVisibility(kk.equals(kind) ? View.VISIBLE : View.INVISIBLE);
            }
            loadCategories();
        }
    }

    // ---------------- top rails per tab ----------------

    /** Favorites + Continue Watching pinned above the category grid, per tab. */
    // ---------------- home ----------------

    /** One planned Home rail: title, kind, category id and its items. */
    private static class HomeRailSpec {
        final String title;
        final String kind;
        final String catId;
        final List<Channel> items;

        HomeRailSpec(String title, String kind, String catId, List<Channel> items) {
            this.title = title;
            this.kind = kind;
            this.catId = catId;
            this.items = items;
        }
    }

    private final java.util.ArrayDeque<HomeRailSpec> homeQueue = new java.util.ArrayDeque<>();
    private int homeRailsShown;
    private View moreRowView;

    // ---- Home pins: categories you asked to keep on the homepage ----
    private List<String> pinnedKeys() {
        List<String> out = new ArrayList<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(prefs.getString("home_pins", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private boolean isPinned(String key) {
        return pinnedKeys().contains(key);
    }

    private void togglePin(String kind, String catId, String name) {
        if (catId == null) return;
        String key = kind + "|" + catId;
        List<String> pins = pinnedKeys();
        if (pins.contains(key)) {
            pins.remove(key);
            toast("Unpinned " + name);
        } else {
            pins.add(key);
            toast("Pinned " + name + " to Home");
        }
        org.json.JSONArray a = new org.json.JSONArray();
        for (String k : pins) a.put(k);
        prefs.edit().putString("home_pins", a.toString()).apply();
        categoryAdapter.notifyDataSetChanged();
    }

    private void toast(String msg) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void loadHome() {
        itemCount.setText("Loading…");
        railsContainer.removeAllViews();
        railOrder.clear();
        homeLoaded = true;
        homeQueue.clear();
        homeRailsShown = 0;

        // Continue Watching across live, movies and series, first on Home.
        List<Channel> resume = new ArrayList<>();
        for (String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            List<Channel> per = Store.continueList(this, kk);
            for (int i = 0; i < per.size() && i < 3; i++) resume.add(per.get(i));
        }
        List<Channel> favs = new ArrayList<>();
        for (String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            List<Channel> per = Store.favorites(this, kk);
            for (int i = 0; i < per.size() && i < 10; i++) favs.add(per.get(i));
        }
        homeRailOffset = (resume.isEmpty() ? 0 : 1) + (favs.isEmpty() ? 0 : 1);
        if (!resume.isEmpty()) {
            railsContainer.addView(buildRail(new Rail("Continue Watching", null,
                    resume, XtreamClient.KIND_LIVE)));
        }
        if (!favs.isEmpty()) {
            railsContainer.addView(buildRail(new Rail("Favourites", null,
                    favs, XtreamClient.KIND_LIVE)));
        }

        pool.execute(() -> {
            // Pinned categories first, whatever their kind.
            List<HomeRailSpec> pinSpecs = new ArrayList<>();
            for (String key : pinnedKeys()) {
                String[] parts = key.split("\\|", 2);
                if (parts.length < 2) continue;
                String pKind = parts[0];
                String pCat = parts[1];
                List<Category> cats = loadCategoriesFor(pKind);
                String name = null;
                if (cats != null) {
                    for (Category c : cats) {
                        if (pCat.equals(c.id)) {
                            name = c.name;
                            break;
                        }
                    }
                }
                List<Channel> items = cachedItems(pKind, pCat);
                if (items == null) items = loadItemsFor(pKind, pCat);
                Log.i("PIN", "key=" + key + " name=" + name + " items="
                        + (items == null ? -1 : items.size()));
                if (name == null || items == null || items.isEmpty()) continue;
                pinSpecs.add(new HomeRailSpec(name, pKind, pCat, items));
            }
            Log.i("PIN", "pins=" + pinnedKeys().size() + " specs=" + pinSpecs.size());
            if (!pinSpecs.isEmpty()) {
                main.post(() -> {
                    int i = homeRailOffset;
                    for (HomeRailSpec spec : pinSpecs) addRailAt(spec, i++);
                });
            }

            String[] kinds = {XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                    XtreamClient.KIND_SERIES};
            int[] firstPage = {6, 3, 3};
            final java.util.concurrent.atomic.AtomicInteger shown =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicBoolean anyCategories =
                    new java.util.concurrent.atomic.AtomicBoolean(false);

            for (int k = 0; k < kinds.length; k++) {
                List<Category> cats = loadCategoriesFor(kinds[k]);
                Log.i("HOME", "kind=" + kinds[k] + " cats=" + (cats == null ? -1 : cats.size()));
                if (cats == null) continue;
                anyCategories.set(true);
                List<HomeRailSpec> pageK = new ArrayList<>();
                List<HomeRailSpec> restK = new ArrayList<>();
                int used = 0;
                int attempts = 0;
                List<Category> candidates = new ArrayList<>();
                for (Category c : cats) {
                    if (attempts++ >= firstPage[k] + 6) break;
                    if (c.id != null) candidates.add(c);
                }
                java.util.concurrent.ExecutorService fetchPool =
                        java.util.concurrent.Executors.newFixedThreadPool(4);
                List<java.util.concurrent.Future<List<Channel>>> futures = new ArrayList<>();
                final String kindNow = kinds[k];
                for (Category c : candidates) {
                    final String cid = c.id;
                    futures.add(fetchPool.submit(
                            (java.util.concurrent.Callable<List<Channel>>) () ->
                                    XtreamClient.KIND_LIVE.equals(kindNow)
                                            ? loadItemsFor(kindNow, cid)
                                            : cachedItems(kindNow, cid)));
                }
                for (int ci = 0; ci < candidates.size(); ci++) {
                    List<Channel> items;
                    try {
                        items = futures.get(ci).get(8, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception e) {
                        items = null;
                    }
                    if (items == null || items.isEmpty()) continue;
                    Category c = candidates.get(ci);
                    HomeRailSpec spec = new HomeRailSpec(c.name, kinds[k], c.id, items);
                    if (used < firstPage[k]) {
                        pageK.add(spec);
                        used++;
                    } else {
                        restK.add(spec);
                    }
                }
                fetchPool.shutdown();
                final List<HomeRailSpec> pageFinal = pageK;
                final List<HomeRailSpec> restFinal = restK;
                main.post(() -> {
                    if (pageFinal.isEmpty()) return;
                    int i = railsContainer.getChildCount();
                    for (HomeRailSpec spec : pageFinal) addRailAt(spec, i++);
                    homeQueue.addAll(restFinal);
                    shown.addAndGet(pageFinal.size());
                    itemCount.setText(String.format(Locale.US, "%,d rails",
                            shown.get() + homeRailOffset));
                    if (railOrder.size() == pageFinal.size()) {
                        HomeRailSpec first = pageFinal.get(0);
                        heroFrom(first.items, first.title);
                    }
                    if (moreRowView != null) railsContainer.removeView(moreRowView);
                    addMoreRow();
                });
            }

            Log.i("HOME", "loop done shown=" + shown.get());
            main.post(() -> {
                if (shown.get() == 0) {
                    if (!anyCategories.get()) {
                        itemCount.setText("No connection — cannot load channels");
                        heroTitle.setText("Offline");
                        heroMeta.setText("");
                        heroDesc.setText("Check the Mi Box network, then reopen the app.");
                    } else {
                        itemCount.setText("No channels available — check connection");
                    }
                }
            });
        });
    }

    /** Cache/disk only — Home must never block on a cold VOD category. */
    private List<Channel> cachedItems(String kind, String catId) {
        List<Channel> items = Cache.streams(kind, catId);
        if (items == null) items = itemsFromDisk(kind, catId);
        return items;
    }

    private List<Category> loadCategoriesFor(String kind) {
        List<Category> cats = Cache.categories(kind);
        if (cats == null) cats = categoriesFromDisk(kind);
        if (cats == null) {
            try {
                cats = client.categories(kind);
                saveCategories(kind, cats);
            } catch (Exception e) {
                return null;
            }
        }
        return cats;
    }

    private List<Channel> loadItemsFor(String kind, String catId) {
        List<Channel> items = Cache.streams(kind, catId);
        if (items == null) items = itemsFromDisk(kind, catId);
        if (items == null) {
            try {
                items = client.streams(kind, catId);
                saveItems(kind, catId, items);
            } catch (Exception e) {
                return null;
            }
        }
        return items;
    }

    private void addRailAt(HomeRailSpec spec, int index) {
        List<Channel> top = new ArrayList<>(spec.items.subList(0,
                Math.min(20, spec.items.size())));
        View v = buildRail(new Rail(spec.title, spec.catId, top, spec.kind));
        int at = insertionPoint(v);
        railsContainer.addView(v, at);
        if (railOrder.size() <= 3) prefetchImages(top, 40);
    }

    /** Saved order: a rail with a lower saved rank goes above a higher one. */
    private int insertionPoint(View incoming) {
        Object tag = incoming.getTag();
        if (!(tag instanceof String)) return railsContainer.getChildCount();
        int rank = rankOf((String) tag);
        for (int i = homeRailOffset; i < railsContainer.getChildCount(); i++) {
            View child = railsContainer.getChildAt(i);
            if (child == moreRowView) return i;
            Object t = child.getTag();
            if (t instanceof String && rankOf((String) t) > rank) return i;
        }
        return moreRowView == null ? railsContainer.getChildCount()
                : railsContainer.indexOfChild(moreRowView);
    }

    private List<String> savedOrder() {
        List<String> out = new ArrayList<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(
                    prefs.getString("home_order", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private int rankOf(String key) {
        if (isPinned(key)) return -1;         // pinned rows outrank arranged ones
        int i = savedOrder().indexOf(key);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    private void moveRail(View v, int dir) {
        int from = railsContainer.indexOfChild(v);
        int to = from + dir;
        if (to < homeRailOffset || to >= railsContainer.getChildCount()) return;
        if (railsContainer.getChildAt(to) == moreRowView) return;
        railsContainer.removeView(v);
        railsContainer.addView(v, to);
        saveHomeOrder();
    }

    private void saveHomeOrder() {
        org.json.JSONArray a = new org.json.JSONArray();
        for (int i = 0; i < railsContainer.getChildCount(); i++) {
            Object t = railsContainer.getChildAt(i).getTag();
            if (t instanceof String) a.put(t);
        }
        prefs.edit().putString("home_order", a.toString()).apply();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView railAction(String label, Runnable action) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xFFC9BEB2);
        t.setTextSize(14);
        t.setPadding(dp(10), dp(4), dp(10), dp(4));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> action.run());
        return t;
    }

    /** Load-more row: the desktop pages on scroll; the remote pages on Enter. */
    private void addMoreRow() {
        if (homeQueue.isEmpty()) return;
        TextView more = new TextView(this);
        more.setText("More channels, films & shows  ›");
        more.setTextColor(getColor(R.color.dark_ink));
        more.setTextSize(15);
        more.setPadding(24, 24, 24, 32);
        more.setFocusable(true);
        more.setClickable(true);
        more.setOnClickListener(v -> loadMoreHome());
        moreRowView = more;
        railsContainer.addView(more);
    }

    private void loadMoreHome() {
        if (moreRowView != null) {
            railsContainer.removeView(moreRowView);
            moreRowView = null;
        }
        int added = 0;
        while (added < 6 && !homeQueue.isEmpty()) {
            addRailAt(homeQueue.poll(), railsContainer.getChildCount());
            added++;
        }
        homeRailsShown += added;
        addMoreRow();
        itemCount.setText(String.format(Locale.US, "%,d rails",
                homeRailsShown + homeRailOffset));
    }

    /** See-all on a rail opens the tab that owns its kind and selects the category. */
    private void openCategory(final String kind, final String catId) {
        int tab = XtreamClient.KIND_VOD.equals(kind) ? 2
                : XtreamClient.KIND_SERIES.equals(kind) ? 3 : 1;
        selectTab(tab);
        final int[] tries = {0};
        Runnable find = new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < categories.size(); i++) {
                    if (catId != null && catId.equals(categories.get(i).id)) {
                        selectCategory(i);
                        return;
                    }
                }
                if (tries[0]++ < 10) main.postDelayed(this, 400);
            }
        };
        main.postDelayed(find, 300);
    }

    private void heroFrom(List<Channel> items, String category) {
        if (heroTitle.getText().length() > 0) return;
        Channel f = items.get(0);
        heroUrl = client.liveUrl(f.id);
        heroTitle.setText(f.name);
        heroMeta.setText("● LIVE  ·  " + category);
        heroDesc.setText("Live channel from " + category + " · press Enter to watch.");
        images.load(f.logo, heroArt);
        hero.setOnClickListener(v -> playUrl(f.name, heroUrl));
    }

    private void renderHome(List<Rail> rails, Channel featured, String featuredCategory) {
        railsContainer.removeAllViews();
        railOrder.clear();
        homeLoaded = true;

        // Continue Watching across live, movies and series, first on Home.
        List<Channel> resume = new ArrayList<>();
        for (String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            List<Channel> per = Store.continueList(this, kk);
            for (int i = 0; i < per.size() && i < 3; i++) resume.add(per.get(i));
        }
        List<Channel> favs = new ArrayList<>();
        for (String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            List<Channel> per = Store.favorites(this, kk);
            for (int i = 0; i < per.size() && i < 10; i++) favs.add(per.get(i));
        }
        homeRailOffset = (resume.isEmpty() ? 0 : 1) + (favs.isEmpty() ? 0 : 1);
        if (!resume.isEmpty()) {
            railsContainer.addView(buildRail(new Rail("Continue Watching", null,
                    resume, XtreamClient.KIND_LIVE)));
        }
        if (!favs.isEmpty()) {
            railsContainer.addView(buildRail(new Rail("Favourites", null,
                    favs, XtreamClient.KIND_LIVE)));
        }
        if (!resume.isEmpty()) {
            railsContainer.addView(buildRail(new Rail("Continue Watching", null,
                    resume, XtreamClient.KIND_LIVE)));
        }

        if (featured != null) {
            heroUrl = client.liveUrl(featured.id);
            heroTitle.setText(featured.name);
            heroMeta.setText("● LIVE  ·  " + (featuredCategory == null ? "" : featuredCategory));
            heroDesc.setText("Live channel from " + (featuredCategory == null
                    ? "your provider" : featuredCategory) + " · press Enter to watch.");
            images.load(featured.logo, heroArt);
            hero.setOnClickListener(v -> playUrl(featured.name, heroUrl));
        }

        List<String> warm = new ArrayList<>();
        for (int i = 0; i < Math.min(3, rails.size()); i++) {
            for (Channel c : rails.get(i).items) {
                if (warm.size() >= 60) break;
                if (c.logo != null && !c.logo.trim().isEmpty()) warm.add(c.logo);
            }
        }
        images.prefetch(warm);

        int total = 0;
        for (Rail r : rails) {
            total += r.items.size();
            railsContainer.addView(buildRail(r));
        }
        itemCount.setText(String.format(Locale.US, "%,d items", total));
    }

    private View buildRail(Rail rail) {
        View v = LayoutInflater.from(this).inflate(R.layout.rail, railsContainer, false);
        TextView title = v.findViewById(R.id.railTitle);
        TextView seeAll = v.findViewById(R.id.seeAll);
        RecyclerView list = v.findViewById(R.id.railList);

        title.setText(rail.title);
        title.setTextColor(Theme.ink(this));
        if (rail.categoryId != null) {
            final String railKey = rail.kind + "|" + rail.categoryId;
            v.setTag(railKey);
            LinearLayout header = (LinearLayout) title.getParent();
            header.addView(railAction("▲", () -> moveRail(v, -1)));
            header.addView(railAction("▼", () -> moveRail(v, 1)));
            if (pinnedKeys().contains(railKey)) {
                header.addView(railAction("✕", () -> {
                    if (rail.categoryId == null) return;
                    togglePin(rail.kind, rail.categoryId, rail.title);
                    railsContainer.removeView(v);
                }));
            }
        }

        TextView chevron = v.findViewById(R.id.railChevron);
        chevron.setOnClickListener(x -> {
            boolean show = list.getVisibility() != View.VISIBLE;
            list.setVisibility(show ? View.VISIBLE : View.GONE);
            chevron.setText(show ? "▾" : "▸");
        });

        if (rail.categoryId == null) {
            seeAll.setVisibility(View.GONE);
        } else {
            seeAll.setOnClickListener(x -> openCategory(rail.kind, rail.categoryId));
        }

        boolean poster = !XtreamClient.KIND_LIVE.equals(rail.kind);
        list.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        list.setItemViewCacheSize(12);
        list.setAdapter(new RailAdapter(rail.items, poster, ch -> play(ch)));
        railOrder.add(list);
        return v;
    }

    // ---------------- grid ----------------

    // ---------------- disk snapshot helpers ----------------

    private static JSONArray categoriesToJson(List<Category> cats) {
        JSONArray a = new JSONArray();
        for (Category c : cats) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", c.id == null ? JSONObject.NULL : c.id);
                o.put("name", c.name);
            } catch (Exception ignored) {
            }
            a.put(o);
        }
        return a;
    }

    private static List<Category> categoriesFromJson(JSONArray a) {
        List<Category> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            String id = o.isNull("id") ? null : o.optString("id", null);
            out.add(new Category(id, o.optString("name")));
        }
        return out;
    }

    private static JSONArray itemsToJson(List<Channel> items, String kind) {
        JSONArray a = new JSONArray();
        int n = Math.min(100, items.size());
        for (int i = 0; i < n; i++) {
            Channel c = items.get(i);
            JSONObject o = new JSONObject();
            try {
                o.put("id", c.id);
                o.put("name", c.name);
                o.put("logo", c.logo == null ? "" : c.logo);
                o.put("rating", c.rating == null ? "" : c.rating);
                o.put("ext", c.ext == null ? "" : c.ext);
                o.put("kind", kind);
            } catch (Exception ignored) {
            }
            a.put(o);
        }
        return a;
    }

    private static List<Channel> itemsFromJson(JSONArray a, String kind) {
        List<Channel> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            out.add(new Channel(o.optString("id"), o.optString("name"), o.optString("logo"),
                    o.optString("rating"), o.optString("ext"), o.optString("kind", kind)));
        }
        return out;
    }

    private List<Category> categoriesFromDisk(String kind) {
        List<Category> cats = categoriesFromJson(store.get("categories_" + kind, TTL_MS));
        if (!cats.isEmpty()) Cache.putCategories(kind, cats);
        return cats.isEmpty() ? null : cats;
    }

    private List<Channel> itemsFromDisk(String kind, String catId) {
        List<Channel> items = itemsFromJson(
                store.get("items_" + kind + "_" + (catId == null ? "all" : catId), TTL_MS), kind);
        if (!items.isEmpty()) Cache.putStreams(kind, catId, items);
        return items.isEmpty() ? null : items;
    }

    private void saveCategories(String kind, List<Category> cats) {
        Cache.putCategories(kind, cats);
        store.put("categories_" + kind, categoriesToJson(cats));
    }

    private void saveItems(String kind, String catId, List<Channel> items) {
        Cache.putStreams(kind, catId, items);
        store.put("items_" + kind + "_" + (catId == null ? "all" : catId), itemsToJson(items, kind));
    }

    // ---------------- categories / items ----------------

    private void loadCategories() {
        final String k = kind;
        List<Category> mem = Cache.categories(k);
        if (mem == null) mem = categoriesFromDisk(k);
        if (mem != null) {
            applyCategories(mem);
            return;
        }

        progress.setVisibility(View.VISIBLE);
        status.setText("Loading…");
        categories.clear();
        categoryAdapter.notifyDataSetChanged();
        gridItems.clear();
        gridAdapter.notifyDataSetChanged();

        pool.execute(() -> {
            try {
                List<Category> loaded = client.categories(k);
                saveCategories(k, loaded);
                main.post(() -> applyCategories(loaded));
            } catch (Exception e) {
                main.post(() -> {
                    progress.setVisibility(View.GONE);
                    status.setText("Failed: " + e.getMessage());
                });
            }
        });
    }

    /** Silent revalidate; never touches the UI selection. */
    private void refreshCategories(String k) {
        userPool.execute(() -> {
            try {
                List<Category> loaded = client.categories(k);
                saveCategories(k, loaded);
            } catch (Exception ignored) {
            }
        });
    }

    private void applyCategories(List<Category> loaded) {
        if (!categories.isEmpty() && sameCategories(loaded)) {
            progress.setVisibility(View.GONE);
            if (perfTabStart > 0) {
                Log.i("PERF", "tab=" + kind + " ms="
                        + ((System.nanoTime() - perfTabStart) / 1_000_000) + " cats_unchanged");
                perfTabStart = 0;
            }
            return;
        }
        categories.clear();
        categories.add(new Category(CAT_CONTINUE, "Continue Watching"));
        categories.add(new Category(CAT_FAV, "Favourites"));
        categories.add(new Category(null, "All"));
        categories.addAll(loaded);
        categoryAdapter.notifyDataSetChanged();
        progress.setVisibility(View.GONE);
        status.setText("");

        String last = prefs.getString("lastcat_" + kind, null);
        int index = -1;
        for (int i = 0; i < categories.size(); i++) {
            Category c = categories.get(i);
            if (c.id != null && c.id.equals(last)) {
                index = i;
                break;
            }
        }
        if (index < 0 && categories.size() > 4) index = 4; // first real category
        if (index >= 0) selectCategory(index);
        prefetchOtherTabs(kind);
        prewarmOtherPanes(kind);
    }

    private boolean sameCategories(List<Category> loaded) {
        if (categories.size() != loaded.size() + 4) return false;
        for (int i = 0; i < loaded.size(); i++) {
            Category a = categories.get(i + 4);
            Category b = loaded.get(i);
            if (!a.name.equals(b.name)) return false;
            if (a.id == null ? b.id != null : !a.id.equals(b.id)) return false;
        }
        return true;
    }

    private void prefetchImages(List<Channel> items, int limit) {
        List<String> urls = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, items.size()); i++) {
            String l = items.get(i).logo;
            if (l != null && !l.trim().isEmpty()) urls.add(l);
        }
        images.prefetch(urls);
    }

    private boolean sameItems(List<Channel> a, List<Channel> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).id.equals(b.get(i).id)) return false;
        }
        return true;
    }

    private void renderItems(List<Channel> items) {
        if (gridItems != null && sameItems(gridItems, items)) {
            progress.setVisibility(View.GONE);
            if (perfTabStart > 0) {
                Log.i("PERF", "tab=" + kind + " ms="
                        + ((System.nanoTime() - perfTabStart) / 1_000_000) + " unchanged");
                perfTabStart = 0;
            }
            return;
        }
        long t0 = System.nanoTime();
        gridItems.clear();
        gridItems.addAll(items);
        gridAdapter.notifyDataSetChanged();
        progress.setVisibility(View.GONE);
        status.setText(gridItems.isEmpty() ? "Nothing here" : "");
        itemCount.setText(String.format(Locale.US, "%,d items", gridItems.size()));
        prefetchImages(gridItems, 40);
        createdCards = 0;
        channelGrid.post(() -> {
            if (perfTabStart > 0) {
                Log.i("PERF", "tab=" + kind + " ms="
                        + ((System.nanoTime() - perfTabStart) / 1_000_000)
                        + " cards_created=" + createdCards);
                perfTabStart = 0;
            }
        });
    }

    private void selectCategory(int index) {
        if (index < 0 || index >= categories.size()) return;
        selectedCategory = index;
        categoryAdapter.notifyDataSetChanged();
        Category cat = categories.get(index);
        progress.setVisibility(View.VISIBLE);
        final String k = kind;

        if (CAT_FAV.equals(cat.id) || CAT_CONTINUE.equals(cat.id)) {
            List<Channel> local = new ArrayList<>();
            if (CAT_FAV.equals(cat.id)) {
                local.addAll(Store.favorites(this, k));
            } else if (currentTab == 0) {
                for (String kk : new String[]{XtreamClient.KIND_LIVE,
                        XtreamClient.KIND_VOD, XtreamClient.KIND_SERIES}) {
                    List<Channel> perKind = Store.continueList(this, kk);
                    for (int i = 0; i < perKind.size() && i < 3; i++) {
                        local.add(perKind.get(i));
                    }
                }
            } else {
                Channel c = Store.continueFor(this, k);
                if (c != null) local.add(c);
            }
            renderItems(local);
            status.setText(gridItems.isEmpty()
                    ? (CAT_FAV.equals(cat.id) ? "No favourites in this tab yet"
                       : "Nothing to continue yet") : "");
            return;
        }

        prefs.edit().putString("lastcat_" + k, cat.id == null ? "" : cat.id).apply();

        List<Channel> mem = Cache.streams(k, cat.id);
        if (mem == null) mem = itemsFromDisk(k, cat.id);
        if (mem != null) {
            renderItems(mem);
            return;
        }

        userPool.execute(() -> {
            try {
                List<Channel> loaded = client.streams(k, cat.id);
                saveItems(k, cat.id, loaded);
                main.post(() -> {
                    if (k.equals(kind)) renderItems(loaded);
                });
            } catch (Exception e) {
                main.post(() -> {
                    progress.setVisibility(View.GONE);
                    status.setText("Failed: " + e.getMessage());
                });
            }
        });
    }

    private void refreshItems(String k, String catId) {
        userPool.execute(() -> {
            try {
                List<Channel> fresh = client.streams(k, catId);
                saveItems(k, catId, fresh);
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * P1: fill the other tabs' panes while they are INVISIBLE, so they are
     * already measured when the user switches — the switch becomes a
     * visibility toggle instead of ten fresh inflations.
     */
    private void prewarmAllPanes() {
        prewarmOtherPanes("__none__");
    }

    private void prewarmOtherPanes(String currentKind) {
        for (final String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            if (kk.equals(currentKind)) continue;
            if (!dataByKind.get(kk).isEmpty()) continue;
            bgPool.execute(() -> {
                try {
                    List<Category> cats = Cache.categories(kk);
                    if (cats == null) cats = categoriesFromDisk(kk);
                    if (cats == null) {
                        cats = client.categories(kk);
                        saveCategories(kk, cats);
                    }
                    if (cats.isEmpty()) return;
                    String catId = cats.get(0).id;
                    List<Channel> items = Cache.streams(kk, catId);
                    if (items == null) items = itemsFromDisk(kk, catId);
                    if (items == null) {
                        items = client.streams(kk, catId);
                        saveItems(kk, catId, items);
                    }
                    Cache.putStreams(kk, catId, items);
                    final List<Channel> warmed = new ArrayList<>(items);
                    main.post(() -> {
                        List<Channel> list = dataByKind.get(kk);
                        if (list.isEmpty()) {
                            list.addAll(warmed);
                            adaptersByKind.get(kk).notifyDataSetChanged();
                        }
                    });
                } catch (Exception ignored) {
                }
            });
        }
    }

    /** P1: pre-stage the other tabs so their first paint is a disk hit. */
    private void prefetchOtherTabs(String currentKind) {
        List<String> order = new ArrayList<>();
        for (String kk : new String[]{XtreamClient.KIND_LIVE, XtreamClient.KIND_VOD,
                XtreamClient.KIND_SERIES}) {
            if (!kk.equals(currentKind)) order.add(kk);
        }
        bgPool.execute(() -> {
            for (String kk : order) {
                try {
                    List<Category> cats = Cache.categories(kk);
                    if (cats == null) cats = categoriesFromDisk(kk);
                    if (cats == null) {
                        cats = client.categories(kk);
                        saveCategories(kk, cats);
                    }
                    if (cats.isEmpty()) continue;
                    Category first = cats.get(0);
                    if (Cache.streams(kk, first.id) == null
                            && itemsFromDisk(kk, first.id) == null) {
                        List<Channel> items = client.streams(kk, first.id);
                        saveItems(kk, first.id, items);
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    // ---------------- playback ----------------

    /** Series page parity: seasons and episodes instead of silently taking E1. */
    /** Series page parity: seasons as a first step, then that season's episodes. */
    private void showEpisodePicker(Channel ch) {
        pool.execute(() -> {
            try {
                org.json.JSONObject info = client.seriesInfo(ch.id);
                org.json.JSONObject eps = info.optJSONObject("episodes");
                final java.util.LinkedHashMap<String, List<String>> lBySeason =
                        new java.util.LinkedHashMap<>();
                final java.util.LinkedHashMap<String, List<String>> uBySeason =
                        new java.util.LinkedHashMap<>();
                if (eps != null) {
                    org.json.JSONArray seasons = eps.names();
                    for (int i = 0; i < seasons.length(); i++) {
                        String season = seasons.getString(i);
                        org.json.JSONArray list = eps.optJSONArray(season);
                        if (list == null) continue;
                        List<String> labels = new ArrayList<>();
                        List<String> urls = new ArrayList<>();
                        for (int j = 0; j < list.length(); j++) {
                            org.json.JSONObject ep = list.getJSONObject(j);
                            String eid = ep.optString("id");
                            String title = ep.optString("title");
                            String num = ep.optString("episode_num");
                            labels.add("S" + season + "E" + num + " · " + title);
                            urls.add(client.episodeUrl(eid,
                                    ep.optString("container_extension", "mkv")));
                        }
                        if (!labels.isEmpty()) {
                            lBySeason.put(season, labels);
                            uBySeason.put(season, urls);
                        }
                    }
                }
                main.post(() -> {
                    if (lBySeason.isEmpty()) {
                        Toast.makeText(this, "No episodes found", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (lBySeason.size() == 1) {
                        String season = lBySeason.keySet().iterator().next();
                        showSeasonEpisodes(ch, lBySeason.get(season), uBySeason.get(season));
                        return;
                    }
                    final List<String> seasonNames = new ArrayList<>();
                    for (String season : lBySeason.keySet()) {
                        seasonNames.add("Season " + season + "  ("
                                + lBySeason.get(season).size() + " episodes)");
                    }
                    new AlertDialog.Builder(this)
                            .setTitle(ch.name + " · seasons")
                            .setItems(seasonNames.toArray(new String[0]), (d, which) -> {
                                String season = new ArrayList<>(lBySeason.keySet()).get(which);
                                showSeasonEpisodes(ch, lBySeason.get(season),
                                        uBySeason.get(season));
                            })
                            .show();
                });
            } catch (Exception e) {
                main.post(() -> Toast.makeText(this, "Episode error: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    private void showSeasonEpisodes(Channel ch, List<String> seasonLabels,
                                    List<String> seasonUrls) {
        final List<String> labels = new ArrayList<>(seasonLabels);
        final List<String> urls = new ArrayList<>(seasonUrls);
        String[] last = Store.seriesEpisode(this, ch.id);
        if (last != null) {
            int at = labels.indexOf(last[0]);
            if (at > 0) {
                String l = labels.remove(at);
                String u = urls.remove(at);
                labels.add(0, "▶ " + l);
                urls.add(0, u);
            } else if (at == 0) {
                labels.set(0, "▶ " + labels.get(0));
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(ch.name)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    String chosenLabel = labels.get(which).replace("▶ ", "");
                    String chosenUrl = urls.get(which);
                    String nextUrl = which + 1 < urls.size() ? urls.get(which + 1) : null;
                    String nextLabel = which + 1 < labels.size()
                            ? labels.get(which + 1).replace("▶ ", "") : null;
                    Store.setSeriesEpisode(this, ch.id, chosenLabel, chosenUrl);
                    playEpisode(ch, chosenUrl, chosenLabel, nextUrl, nextLabel);
                })
                .show();
    }

    private void play(Channel ch) {
        if (XtreamClient.KIND_SERIES.equals(ch.kind)) {
            Toast.makeText(this, "Loading episodes…", Toast.LENGTH_SHORT).show();
            pool.execute(() -> {
                try {
                    String url = client.firstEpisodeUrl(ch.id);
                    main.post(() -> {
                        if (url == null) Toast.makeText(this, "No episodes found",
                                Toast.LENGTH_LONG).show();
                        else showEpisodePicker(ch);
                    });
                } catch (Exception e) {
                    main.post(() -> Toast.makeText(this, "Episode error: " + e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            });
            return;
        }
        playNow(ch, XtreamClient.KIND_VOD.equals(ch.kind)
                ? client.movieUrl(ch.id, ch.ext) : client.liveUrl(ch.id));
    }

    private void playEpisode(Channel ch, String url, String label, String nextUrl,
                             String nextLabel) {
        Store.setContinue(this, ch);
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra("url", url);
        i.putExtra("name", ch.name);
        i.putExtra("kind", ch.kind);
        i.putExtra("episode", label);
        i.putExtra("series_id", ch.id);
        if (nextUrl != null) {
            i.putExtra("next_url", nextUrl);
            i.putExtra("next_name", nextLabel);
        }
        startActivity(i);
    }

    private void playNow(Channel ch, String url) {
        Store.setContinue(this, ch);
        playUrl(ch.name, url, ch.kind);
    }

    private void playUrl(String name, String url) {
        playUrl(name, url, XtreamClient.KIND_LIVE);
    }

    private void playUrl(String name, String url, String kind) {
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra("url", url);
        i.putExtra("name", name);
        i.putExtra("kind", kind);
        startActivity(i);
    }

    // ---------------- search / settings ----------------

    private void openSearch() {
        String k = currentTab == 0 ? SearchActivity.KIND_ALL
                : currentTab == 2 ? XtreamClient.KIND_VOD
                : currentTab == 3 ? XtreamClient.KIND_SERIES
                : XtreamClient.KIND_LIVE;
        Intent i = new Intent(this, SearchActivity.class);
        i.putExtra(SearchActivity.EXTRA_KIND, k);
        startActivity(i);
    }


    private void applyTheme() {
        View root = findViewById(R.id.root);
        if (root != null) root.setBackgroundColor(Theme.bg(this));
        if (updated != null) updated.setTextColor(Theme.dim(this));
        TextView[] tabs = {findViewById(R.id.tabHome), findViewById(R.id.tabTv),
                findViewById(R.id.tabMovies), findViewById(R.id.tabSeries)};
        for (TextView t : tabs) {
            if (t != null) t.setTextColor(Theme.ink(this));
        }
        if (itemCount != null) itemCount.setTextColor(Theme.dim(this));
        // hero follows the palette too: light backdrop with ink text in light mode
        boolean light = Theme.light(this);
        View hero = findViewById(R.id.hero);
        if (hero != null) {
            if (light) {
                hero.setBackgroundColor(Theme.card(this));
            } else {
                hero.setBackground(getDrawable(R.drawable.hero_bg));
            }
        }
        View scrim = findViewById(R.id.heroScrim);
        if (scrim != null) {
            if (light) {
                scrim.setBackground(null);
            } else {
                scrim.setBackground(getDrawable(R.drawable.hero_gradient));
            }
        }
        View art = findViewById(R.id.heroArt);
        if (art != null) art.setVisibility(light ? View.INVISIBLE : View.VISIBLE);
        if (heroTitle != null) heroTitle.setTextColor(Theme.ink(this));
        if (heroMeta != null) heroMeta.setTextColor(Theme.dim(this));
        if (heroDesc != null) heroDesc.setTextColor(Theme.dim(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyTheme();
        RemoteServer.track(this);
        RemoteServer.start();
        if (prefs.getLong("refresh_requested_at", 0) > 0) {
            prefs.edit().remove("refresh_requested_at").apply();
            reloadCatalog();
        }
    }

    /**
     * Settings' "Refresh catalog" lands here. Clearing Cache/CacheStore is not
     * enough on its own: the panes and adapters still hold the old lists, so
     * every screen would keep painting the catalog the app started with.
     */
    private void reloadCatalog() {
        Cache.clear();
        CacheStore.clear(this);
        prefs.edit().putLong("last_daily_sync", System.currentTimeMillis()).apply();

        for (List<Channel> list : dataByKind.values()) list.clear();
        for (GridAdapter adapter : adaptersByKind.values()) adapter.notifyDataSetChanged();
        categories.clear();
        if (categoryAdapter != null) categoryAdapter.notifyDataSetChanged();
        selectedCategory = -1;

        homeLoaded = false;
        homeRailOffset = 0;
        railsContainer.removeAllViews();
        tabRails.removeAllViews();
        railOrder.clear();
        railMemory.clear();
        heroUrl = null;
        heroTitle.setText("");
        heroMeta.setText("");
        heroDesc.setText("");
        heroArt.setImageDrawable(null);

        // Same entry point the tabs use, with nothing left to hit in the cache.
        selectTab(currentTab);
        updated.setText("updated " + android.text.format.DateFormat.format(
                "dd MMM HH:mm", System.currentTimeMillis()));
        toast("Catalog refreshed");
    }

    @Override
    protected void onPause() {
        super.onPause();
        RemoteServer.untrack(this);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSettings();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            View focused = getCurrentFocus();
            RecyclerView rv = focused == null ? null : recyclerFor(focused);
            if (rv != null && rv != channelGrid && railOrder.contains(rv)) {
                int idx = railOrder.indexOf(rv);
                int target = keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? idx + 1 : idx - 1;
                if (target >= 0 && target < railOrder.size()) {
                    RecyclerView next = railOrder.get(target);
                    Integer remembered = railMemory.get(next);
                    focusRailItem(next, remembered == null ? 0 : remembered);
                    return true;
                }
            }
            if (rv == channelGrid && focused != null) {
                int pos = channelGrid.getChildAdapterPosition(focused);
                if (pos >= 0) {
                    int span = 5;
                    int row = pos / span;
                    int nextRow = keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? row + 1 : row - 1;
                    int first = nextRow * span;
                    if (first >= 0 && first < gridItems.size()) {
                        focusRailItem(channelGrid, first);
                        return true;
                    }
                }
            }
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && categoryList.findFocus() != null
                && channelGrid.getChildCount() > 0) {
            channelGrid.requestFocus();
            View first = channelGrid.getChildAt(0);
            if (first != null) first.requestFocus();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && channelGrid.findFocus() != null) {
            categoryList.requestFocus();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void showSettings() {
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null);
        EditText hostField = v.findViewById(R.id.host);
        EditText userField = v.findViewById(R.id.user);
        EditText passField = v.findViewById(R.id.pass);
        hostField.setText(host());
        userField.setText(user());
        passField.setText(pass());

        new AlertDialog.Builder(this)
                .setTitle("Provider settings")
                .setView(v)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.edit()
                            .putString("host", hostField.getText().toString().trim())
                            .putString("user", userField.getText().toString().trim())
                            .putString("pass", passField.getText().toString())
                            .apply();
                    DailySync.runIfDue(this);
        client = SourceFactory.create(this);
                    homeLoaded = false;
                    chip.setText(shortHost());
                    selectTab(currentTab);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------- adapters ----------------

    private void focusEffect(View v) {
        v.setOnFocusChangeListener((view, has) -> {
            view.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f)
                    .setDuration(100).start();
            if (has) {
                RecyclerView rv = recyclerFor(view);
                if (rv != null) railMemory.put(rv, rv.getChildAdapterPosition(view));
            }
        });
    }

    private RecyclerView recyclerFor(View v) {
        android.view.ViewParent p = v.getParent();
        while (p != null) {
            if (p instanceof RecyclerView) return (RecyclerView) p;
            p = p.getParent();
        }
        return null;
    }

    /** Focus a specific rail item, scrolling it into view first. */
    private void focusRailItem(RecyclerView rv, int pos) {
        rv.scrollToPosition(pos);
        rv.postDelayed(() -> {
            RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
            if (vh != null) vh.itemView.requestFocus();
            else rv.requestFocus();
        }, 60);
    }

    /** Detail sheet: Play / Favorite, both reachable with the D-pad. */
    private AlertDialog dlgRef;

    private void showDetails(Channel ch) {
        boolean fav = Store.isFavorite(this, ch.kind, ch.id);
        String meta = XtreamClient.KIND_VOD.equals(ch.kind) ? "Movie"
                : XtreamClient.KIND_SERIES.equals(ch.kind) ? "Series" : "Live TV";
        if (ch.rating != null && !ch.rating.isEmpty() && !"0".equals(ch.rating)) {
            meta += "   ★ " + ch.rating;
        }
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(8), dp(24), 0);
        TextView metaView = new TextView(this);
        metaView.setText(meta);
        metaView.setTextColor(0xFFC9BEB2);
        metaView.setTextSize(14);
        body.addView(metaView);
        TextView guide = new TextView(this);
        guide.setText("Programme guide");
        guide.setTextColor(0xFFFFFFFF);
        guide.setTextSize(15);
        guide.setPadding(0, dp(14), 0, dp(6));
        body.addView(guide);
        final LinearLayout epgBox = new LinearLayout(this);
        epgBox.setOrientation(LinearLayout.VERTICAL);
        body.addView(epgBox);

        TextView download = new TextView(this);
        download.setText("⬇  Download for offline");
        download.setTextColor(0xFFE5C07B);
        download.setTextSize(15);
        download.setPadding(0, dp(14), 0, dp(4));
        download.setFocusable(true);
        download.setClickable(true);
        download.setOnClickListener(v -> {
            String url = null;
            try {
                if (XtreamClient.KIND_LIVE.equals(ch.kind)) {
                    url = client.liveUrl(ch.id);
                } else if (XtreamClient.KIND_VOD.equals(ch.kind)) {
                    url = client.movieUrl(ch.id, ch.ext);
                }
            } catch (Exception ignored) {
            }
            if (url == null) {
                toast("Open an episode to download a series");
                return;
            }
            Downloads.start(MainActivity.this, ch, url);
            toast("Downloading " + ch.name);
            dlgRef.dismiss();
        });
        body.addView(download);
        if (XtreamClient.KIND_LIVE.equals(ch.kind)) {
            final String streamId = ch.id;
            pool.execute(() -> {
                try {
                    org.json.JSONArray list = client.shortEpg(streamId);
                    main.post(() -> renderEpg(epgBox, list));
                } catch (Exception ignored) {
                }
            });
        } else {
            guide.setVisibility(View.GONE);
        }

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(ch.name)
                .setView(body)
                .setPositiveButton("▶ Play", (d, w) -> play(ch))
                .setNeutralButton(fav ? "★ Remove favorite" : "☆ Add favorite", (d, w) -> {
                    Store.toggleFavorite(this, ch);
                    Toast.makeText(this, "Favorites updated", Toast.LENGTH_SHORT).show();
                    if (CAT_FAV.equals(categories.get(selectedCategory).id)) selectCategory(selectedCategory);
                })
                .setNegativeButton("Close", null)
                .create();
        dlgRef = dlg;
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
        });
        dlg.show();
    }

    /** Now/next lines for a live channel (titles arrive base64-encoded). */
    private void renderEpg(LinearLayout box, org.json.JSONArray list) {
        box.removeAllViews();
        if (list == null || list.length() == 0) {
            TextView none = new TextView(this);
            none.setText("No guide data for this channel");
            none.setTextColor(0xFF9C8C7C);
            none.setTextSize(13);
            box.addView(none);
            return;
        }
        java.text.SimpleDateFormat in = new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US);
        java.text.SimpleDateFormat out = new java.text.SimpleDateFormat("HH:mm", Locale.US);
        for (int i = 0; i < list.length(); i++) {
            try {
                org.json.JSONObject e = list.getJSONObject(i);
                String raw = e.optString("title", "");
                String title;
                try {
                    title = new String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT),
                            "UTF-8").trim();
                } catch (Exception bad) {
                    title = raw;
                }
                String when = "";
                try {
                    when = out.format(in.parse(e.optString("start")));
                } catch (Exception ignored) {
                }
                TextView line = new TextView(this);
                line.setText(when + "  " + title);
                line.setTextColor(0xFFE5E0DA);
                line.setTextSize(13);
                line.setPadding(0, dp(3), 0, dp(3));
                box.addView(line);
            } catch (Exception ignored) {
            }
        }
    }

    private void bindFavoriteLongPress(View v, Channel ch, RecyclerView.Adapter<?> adapter) {
        v.setOnLongClickListener(x -> {
            boolean added = Store.toggleFavorite(MainActivity.this, ch);
            Toast.makeText(this, added ? "Added to favorites" : "Removed from favorites",
                    Toast.LENGTH_SHORT).show();
            adapter.notifyDataSetChanged();
            return true;
        });
    }

    private void bindCards(View v, TextView name, ImageView logo, TextView rating, Channel c,
                           Consumer<Channel> onClick, RecyclerView.Adapter<?> adapter) {
        name.setText(c.name);
        name.setTextColor(Theme.ink(this));
        if (rating != null) {
            if (c.rating == null || c.rating.isEmpty() || "0".equals(c.rating)) {
                rating.setVisibility(View.GONE);
            } else {
                rating.setVisibility(View.VISIBLE);
                rating.setText(c.rating);
            }
        }
        TextView star = v.findViewById(R.id.star);
        if (star != null) {
            star.setVisibility(Store.isFavorite(this, c.kind, c.id) ? View.VISIBLE : View.GONE);
        }
        final TextView initial = v.findViewById(R.id.initial);
        if (initial != null) {
            String nm = c.name == null ? "" : c.name.trim();
            initial.setText(nm.isEmpty() ? "?" : nm.substring(0, 1).toUpperCase(Locale.ROOT));
            initial.setVisibility(View.VISIBLE);
        }
        if (c.logo != null && !c.logo.trim().isEmpty()) {
            images.load(c.logo, logo, () -> {
                if (initial != null) initial.setVisibility(View.GONE);
            });
        }
        v.setOnClickListener(x -> showDetails(c));
        bindFavoriteLongPress(v, c, adapter);
    }

    private class RailAdapter extends RecyclerView.Adapter<RailAdapter.Holder> {
        final List<Channel> items;
        final boolean poster;
        final Consumer<Channel> onClick;

        RailAdapter(List<Channel> items, boolean poster, Consumer<Channel> onClick) {
            this.items = items;
            this.poster = poster;
            this.onClick = onClick;
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView name;
            final ImageView logo;
            final TextView rating;

            Holder(View v) {
                super(v);
                name = v.findViewById(R.id.name);
                logo = v.findViewById(R.id.logo);
                rating = v.findViewById(R.id.rating);
                focusEffect(v);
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
            bindCards(h.itemView, h.name, h.logo, h.rating, items.get(position), onClick, this);
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    private void setupGrid(RecyclerView rv, String k) {
        List<Channel> list = new ArrayList<>();
        GridAdapter ad = new GridAdapter(k, list);
        rv.setLayoutManager(new GridLayoutManager(this, 5));
        rv.setAdapter(ad);
        rv.setItemViewCacheSize(24);
        rv.setItemAnimator(null);
        rv.setHasFixedSize(true);
        grids.put(k, rv);
        dataByKind.put(k, list);
        adaptersByKind.put(k, ad);
    }

    private class GridAdapter extends RecyclerView.Adapter<GridAdapter.Holder> {
        private final String gkind;
        private final List<Channel> items;

        GridAdapter(String kind, List<Channel> items) {
            this.gkind = kind;
            this.items = items;
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView name;
            final ImageView logo;
            final TextView rating;

            Holder(View v) {
                super(v);
                name = v.findViewById(R.id.name);
                logo = v.findViewById(R.id.logo);
                rating = v.findViewById(R.id.rating);
                focusEffect(v);
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            createdCards++;
            int layout = XtreamClient.KIND_LIVE.equals(gkind)
                    ? R.layout.item_tile : R.layout.item_poster;
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(layout, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            bindCards(h.itemView, h.name, h.logo, h.rating, items.get(position),
                    MainActivity.this::play, this);
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    private class CategoryAdapter extends RecyclerView.Adapter<CategoryAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            final TextView name;

            final TextView pin;

            Holder(View v) {
                super(v);
                name = v.findViewById(R.id.name);
                pin = v.findViewById(R.id.pin);
                pin.setOnClickListener(x -> {
                    int pos = getAdapterPosition();
                    if (pos < 0 || pos >= categories.size()) return;
                    Category c = categories.get(pos);
                    togglePin(kind, c.id, c.name);
                });
                v.setOnClickListener(x -> selectCategory(getAdapterPosition()));
                v.setOnFocusChangeListener((view, focused) -> {
                    if (focused) {
                        int prev = selectedCategory;
                        selectedCategory = getAdapterPosition();
                        if (prev != selectedCategory && prev >= 0) notifyItemChanged(prev);
                        notifyItemChanged(selectedCategory);
                    }
                });
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_category, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            Category c = categories.get(position);
            h.name.setText(c.name);
            h.name.setTextColor(Theme.dim(MainActivity.this));
            h.itemView.setSelected(position == selectedCategory);
            boolean pinned = c.id != null && isPinned(kind + "|" + c.id);
            h.pin.setText(pinned ? "✕" : "＋");
            h.pin.setTextColor(pinned ? 0xFFE5C07B : 0xFF9C8C7C);
        }

        @Override
        public int getItemCount() {
            return categories.size();
        }
    }
}
