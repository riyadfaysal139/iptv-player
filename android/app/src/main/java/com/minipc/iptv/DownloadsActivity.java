package com.minipc.iptv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/** Offline library: what has been downloaded, playable without the network. */
public class DownloadsActivity extends Activity {

    private LinearLayout list;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().getDecorView().setBackgroundColor(Color.parseColor("#141210"));
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(56), dp(40), dp(56), dp(40));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Downloads");
        title.setTextColor(Color.WHITE);
        title.setTextSize(30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Play from disk — no network needed. Long-press a row to delete.");
        hint.setTextColor(0xFF9C8C7C);
        hint.setTextSize(13);
        hint.setPadding(0, dp(8), 0, dp(16));
        root.addView(hint);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private void render() {
        list.removeAllViews();
        List<Downloads.Item> all = Downloads.all(this);
        if (all.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("Nothing downloaded yet — open a channel or film and choose Download.");
            none.setTextColor(0xFFC9BEB2);
            none.setTextSize(16);
            list.addView(none);
            return;
        }
        for (final Downloads.Item it : all) {
            TextView row = new TextView(this);
            String mb = String.format(Locale.US, "%.1f MB", it.bytes / (1024.0 * 1024.0));
            row.setText(it.name + "\n" + it.state + " · " + mb);
            row.setTextColor(Color.WHITE);
            row.setTextSize(17);
            row.setPadding(dp(16), dp(12), dp(16), dp(12));
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            row.setFocusable(true);
            row.setClickable(true);
            row.setOnClickListener(v -> {
                if (!"done".equals(it.state)) {
                    android.widget.Toast.makeText(this, "Not finished yet",
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent i = new Intent(this, PlayerActivity.class);
                i.putExtra("url", android.net.Uri.fromFile(new java.io.File(it.path)).toString());
                i.putExtra("name", it.name);
                i.putExtra("kind", it.kind);
                startActivity(i);
            });
            row.setOnLongClickListener(v -> {
                Downloads.remove(this, it.id);
                render();
                return true;
            });
            list.addView(row);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
