package com.androidcompiler.applog;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * The crash and error log's own screen: the switch, the log, Copy, Share and Clear. Plain Android views, so it is the
 * same in every app. Open it with AppLogActivity.open(context). Part of AppLog (docs/app-log in the FleetGuardian repo).
 */
public final class AppLogActivity extends Activity {
    private static final int SHOW_MAX_CHARS = 64 * 1024;
    private static final int SHARE_MAX_CHARS = 200 * 1024; // an intent carries at most about 1 MB of UTF-16

    private TextView size;
    private TextView text;
    private ScrollView scroll;

    public static void open(Context context) {
        Intent i = new Intent(context, AppLogActivity.class);
        if (!(context instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(i);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Crash and error log");
        final int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = bars.left; t = bars.top; r = bars.right; b = bars.bottom;
            } else {
                l = in.getSystemWindowInsetLeft(); t = in.getSystemWindowInsetTop();
                r = in.getSystemWindowInsetRight(); b = in.getSystemWindowInsetBottom();
            }
            v.setPadding(pad + l, pad + t, pad + r, pad + b);
            return in;
        });

        Switch on = new Switch(this);
        on.setText("Keep a crash and error log");
        on.setTextSize(18);
        on.setMinHeight(dp(48));
        on.setChecked(AppLog.isOn(this));
        on.setOnCheckedChangeListener((b, checked) -> {
            AppLog.setOn(this, checked);
            refresh();
        });
        root.addView(on, matchWidth());

        TextView about = new TextView(this);
        about.setText("Saves crashes, errors and a few app events on this device, in at most 256 KB. "
                + "Nothing leaves the device from here unless you tap Copy or Share.");
        root.addView(about, matchWidth());

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        size = new TextView(this);
        row.addView(size, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(button("Copy", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("log", tail(SHARE_MAX_CHARS)));
        }));
        row.addView(button("Share", v -> startActivity(Intent.createChooser(
                new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, tail(SHARE_MAX_CHARS)), null))));
        row.addView(button("Clear", v -> {
            AppLog.clear(this);
            refresh();
        }));
        root.addView(row, matchWidth());

        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(11);
        text.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(text);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        long bytes = AppLog.sizeBytes(this);
        size.setText(bytes == 0 ? "Empty" : (bytes + 1023) / 1024 + " KB");
        String log = tail(SHOW_MAX_CHARS);
        text.setText(log.isEmpty() ? "No entries yet." : log);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private String tail(int max) {
        String s = AppLog.read(this);
        return s.length() <= max ? s : s.substring(s.length() - max);
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
