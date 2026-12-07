package com.safegameguard;

import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.*;
import java.util.ArrayList;
import java.util.HashSet;

public class MainActivity extends Activity {
    private final ArrayList<String> links = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    private SharedPreferences prefs;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("games", MODE_PRIVATE);
        links.addAll(prefs.getStringSet("links", new HashSet<String>()));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20, 24, 20, 16);
        TextView title = new TextView(this);
        title.setText("SafeGame Guard");
        title.setTextSize(26);
        root.addView(title);
        TextView info = new TextView(this);
        info.setText("Tambahkan banyak tautan game HTTPS. Ketuk salah satu tautan untuk membukanya.");
        root.addView(info);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("https://alamat-game.example");
        root.addView(input);
        Button add = new Button(this);
        add.setText("Tambah tautan");
        root.addView(add);
        ListView list = new ListView(this);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, links);
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView hint = new TextView(this);
        hint.setText("Ketuk untuk membuka. Tekan lama untuk menghapus. Hanya game web yang kompatibel yang bisa dimainkan di dalam aplikasi.");
        root.addView(hint);
        setContentView(root);

        add.setOnClickListener(v -> {
            String url = input.getText().toString().trim();
            Uri uri = Uri.parse(url);
            if (!url.startsWith("https://") || uri.getHost() == null) {
                Toast.makeText(this, "Masukkan tautan HTTPS yang valid", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!links.contains(url)) {
                links.add(url);
                save();
                adapter.notifyDataSetChanged();
            }
            input.setText("");
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            Intent intent = new Intent(this, GameActivity.class);
            intent.putExtra("url", links.get(position));
            startActivity(intent);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            links.remove(position);
            save();
            adapter.notifyDataSetChanged();
            return true;
        });
    }

    private void save() {
        prefs.edit().putStringSet("links", new HashSet<>(links)).apply();
    }
}