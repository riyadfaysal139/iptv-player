package com.minipc.iptv;

import android.app.Activity;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Minimal file browser: Download folder, USB storage, breadcrumbs via Back. */
public class FilesActivity extends Activity {

    private final List<File> entries = new ArrayList<>();
    private File current;
    private TextView pathLabel;
    private ArrayAdapter<File> adapter;
    private TextView empty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_files);

        pathLabel = findViewById(R.id.path);
        empty = findViewById(R.id.empty);
        ListView list = findViewById(R.id.list);

        adapter = new ArrayAdapter<File>(this, R.layout.item_file, R.id.name, entries) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                File f = entries.get(position);
                String label = f.isDirectory()
                        ? "\uD83D\uDCC1  " + f.getName()
                        : "\uD83D\uDCC4  " + f.getName() + "   " + human(f.length());
                ((TextView) v.findViewById(R.id.name)).setText(label);
                return v;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            File f = entries.get(pos);
            if (f.isDirectory()) {
                open(f);
            } else {
                Toast.makeText(this, f.getName() + " · " + human(f.length()),
                        Toast.LENGTH_SHORT).show();
            }
        });

        File start = new File(Environment.getExternalStorageDirectory(), "Download");
        open(start.isDirectory() ? start : Environment.getExternalStorageDirectory());
    }

    private void open(File dir) {
        current = dir;
        pathLabel.setText(dir.getAbsolutePath());
        entries.clear();
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            entries.addAll(Arrays.asList(files));
        }
        empty.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    @Override
    public void onBackPressed() {
        File parent = current == null ? null : current.getParentFile();
        if (parent != null && parent.canRead()
                && !current.equals(Environment.getExternalStorageDirectory())) {
            open(parent);
        } else {
            super.onBackPressed();
        }
    }

    private static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}
