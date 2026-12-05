package com.minipc.iptv;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** "All apps": every launchable app, A→Z, launched by the remote. */
public class AllAppsActivity extends Activity {

    static class Entry {
        final String label;
        final Intent intent;
        final android.graphics.drawable.Drawable icon;

        Entry(String label, Intent intent, android.graphics.drawable.Drawable icon) {
            this.label = label;
            this.intent = intent;
            this.icon = icon;
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_all_apps);

        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        List<ResolveInfo> infos = pm.queryIntentActivities(main, 0);
        if (infos.isEmpty()) {
            main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            infos = pm.queryIntentActivities(main, 0);
        }
        for (ResolveInfo ri : infos) {
            if (ri.activityInfo == null) continue;
            if (ri.activityInfo.name != null
                    && ri.activityInfo.name.contains("LauncherActivity")) continue;
            Intent i = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            entries.add(new Entry(String.valueOf(ri.loadLabel(pm)), i,
                    ri.loadIcon(pm)));
        }
        Collator collator = Collator.getInstance(Locale.getDefault());
        Collections.sort(entries, (a, b) -> collator.compare(a.label, b.label));

        ListView list = findViewById(R.id.apps);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return entries.size(); }
            @Override public Object getItem(int i) { return entries.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = convertView != null ? convertView
                        : LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_all_app, parent, false);
                Entry e = entries.get(position);
                ((TextView) v.findViewById(R.id.name)).setText(e.label);
                ((ImageView) v.findViewById(R.id.icon)).setImageDrawable(e.icon);
                return v;
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            try {
                startActivity(entries.get(position).intent);
            } catch (Exception ignored) {
            }
        });
    }
}
