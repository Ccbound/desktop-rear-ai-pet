package com.mirearpet;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;
import org.json.JSONObject;

final class Appearance extends LinearLayout {
    static final String[] MOODS = {"idle", "running", "waiting_user", "completed_unread", "failed", "auto"};
    private static final String[] LABELS = {"白", "蓝", "黄", "绿", "红", "自动"};
    private static final int[] COLORS = {0xffeef7ff, 0xff51ceff, 0xffffca50, 0xff55e6a0, 0xffff7388, 0xff55e6c5};
    private static final String MOOD = "manualMood";
    private static final boolean ONLINE = true;
    private final Button[] buttons = new Button[6];
    private final SharedPreferences prefs;
    private final SeekBar size, light, left;
    private final Switch clock;
    static final String APPLY_CONFIG =
            "window.__applyAppConfig && window.__applyAppConfig(JSON.parse(AndroidPetBridge.getConfigJson() || '{}'))";
    private static final String PREVIEW_URL = "file:///android_asset/preview_pet.html?app_preview=1";
    private final FrameLayout previewFrame;
    private WebView preview;
    private boolean previewReady;
    private boolean syncing;
    private final Runnable push = RearPetActivity::applyConfigLive;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (p, key) -> {
        if ("web_cfg_json".equals(key) || "pet_mood".equals(key)) refresh();
    };

    Appearance(Context c, SharedPreferences p) {
        super(c);
        prefs = p;
        setOrientation(VERTICAL);
        setBackground(box(0xff151a23, 0xff263042));
        setPadding(dp(16), dp(12), dp(16), dp(12));
        LayoutParams lp = new LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        setLayoutParams(lp);
        LinearLayout header = row();
        TextView title = label("外观与显示");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(16);
        header.addView(title, new LayoutParams(0, -2, 1));
        TextView reset = label("恢复默认");
        reset.setTextColor(COLORS[5]);
        reset.setPadding(dp(8), dp(12), 0, dp(12));
        header.addView(reset);
        TextView caption = label("实时预览（含双摄位置参考）");
        caption.setTextSize(12);
        caption.setTextColor(0xff99a6b8);
        caption.setPadding(0, 0, 0, dp(6));
        addView(caption);
        previewFrame = new FrameLayout(c) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // Match the 976 x 596 device frame used by the HTML camera overlay.
                int height = Math.round(MeasureSpec.getSize(widthSpec) * 596f / 976f);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            }
        };
        previewFrame.setBackground(box(0xff000000, 0xff303744));
        previewFrame.setClipToOutline(true);
        previewFrame.setPadding(dp(1), dp(1), dp(1), dp(1));
        addView(previewFrame, new LayoutParams(-1, -2));
        LinearLayout palette = row();
        if (ONLINE) chip(palette, 5);
        for (int i = 0; i < 5; i++) chip(palette, i);
        size = slider("桌宠大小", "eyeScale", 65, 135, 100);
        light = slider("背屏亮度", "brightness", 30, 100, 100);
        left = slider("避让摄像头位置", "safeLeft", 0, 42, 1);
        clock = new Switch(c);
        clock.setText("待机显示时钟");
        clock.setTextColor(0xffdde7f4);
        clock.setMinHeight(dp(48));
        clock.setOnCheckedChangeListener((v, checked) -> {
            if (!syncing) save("showClock", checked, false);
        });
        addView(clock);
        reset.setOnClickListener(v -> save(null, null, false));
    }

    private final class PreviewBridge {
        @JavascriptInterface public String getConfigJson() {
            return read(prefs).toString();
        }
    }

    @SuppressWarnings("deprecation")
    void startPreview() {
        if (preview != null) return;
        preview = new WebView(getContext()) {
            @Override public void requestDisallowInterceptTouchEvent(boolean disallow) {
                // Keep taps local but let the enclosing ScrollView take vertical drags.
                super.requestDisallowInterceptTouchEvent(false);
            }
        };
        preview.setBackgroundColor(0xff000000);
        preview.setHorizontalScrollBarEnabled(false);
        preview.setVerticalScrollBarEnabled(false);
        preview.setOverScrollMode(OVER_SCROLL_NEVER);
        preview.setOnLongClickListener(v -> true);
        WebSettings settings = preview.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setJavaScriptEnabled(true);
        preview.addJavascriptInterface(new PreviewBridge(), "AndroidPetBridge");
        preview.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !PREVIEW_URL.equals(request.getUrl().toString());
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (view != preview || !PREVIEW_URL.equals(url)) return;
                previewReady = true;
                // Read the latest preferences again to include changes during load.
                syncPreview();
            }
        });
        previewFrame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        preview.loadUrl(PREVIEW_URL);
    }

    private void syncPreview() {
        if (previewReady && preview != null) preview.evaluateJavascript(APPLY_CONFIG, null);
    }

    void stopPreview() {
        if (preview == null) return;
        previewReady = false;
        preview.stopLoading();
        preview.onPause();
        previewFrame.removeView(preview);
        preview.removeJavascriptInterface("AndroidPetBridge");
        preview.loadUrl("about:blank");
        preview.destroy();
        preview = null;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private GradientDrawable box(int fill, int edge) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setStroke(dp(1), edge);
        bg.setCornerRadius(dp(16));
        return bg;
    }

    private TextView label(String text) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(0xffdde7f4);
        return t;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(getContext());
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(6), 0, dp(6));
        addView(r);
        return r;
    }

    private void chip(LinearLayout row, int i) {
        Button b = buttons[i] = new Button(getContext());
        b.setText(LABELS[i]);
        b.setTextSize(13);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(v -> save(MOOD, MOODS[i], false));
        LayoutParams lp = new LayoutParams(0, dp(40), 1);
        if (row.getChildCount() > 0) lp.leftMargin = dp(4);
        row.addView(b, lp);
    }

    private SeekBar slider(String title, String key, int min, int max, int divisor) {
        LinearLayout r = row();
        r.addView(label(title), new LayoutParams(0, -2, 1));
        TextView value = label(min + "%");
        value.setTextColor(COLORS[5]);
        r.addView(value);
        SeekBar bar = new SeekBar(getContext());
        bar.setContentDescription(title);
        bar.setMax(max - min);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int pos, boolean user) {
                value.setText((min + pos) + "%");
                if (user) save(key, (min + pos) / (double) divisor, true);
            }
            public void onStartTrackingTouch(SeekBar b) {}
            public void onStopTrackingTouch(SeekBar b) { flush(); }
        });
        addView(bar, new LayoutParams(-1, dp(40)));
        return bar;
    }

    static JSONObject read(SharedPreferences prefs) {
        JSONObject cfg = clean(prefs.getString("web_cfg_json", "{}"));
        // Earlier releases stored native color changes separately from the WebView snapshot.
        String legacy = prefs.getString("pet_mood", "");
        if (!"auto".equals(legacy) && java.util.Arrays.asList(MOODS).contains(legacy)) {
            try { cfg.put("petMood", legacy); } catch (org.json.JSONException ignored) {}
        }
        return cfg;
    }

    static JSONObject clean(String json) {
        JSONObject out = new JSONObject();
        try {
            JSONObject obj = new JSONObject(json);
            number(obj, out, "eyeScale", .65, 1.35);
            number(obj, out, "brightness", .30, 1);
            number(obj, out, "safeLeft", 0, 42);
            for (String k : new String[]{"showClock", "showCutout"})
                if (obj.opt(k) instanceof Boolean) out.put(k, obj.opt(k));
            for (String mood : MOODS) {
                if (mood.equals(obj.opt("manualMood"))) out.put("manualMood", mood);
                if (!"auto".equals(mood) && mood.equals(obj.opt("petMood"))) out.put("petMood", mood);
            }
        } catch (org.json.JSONException ignored) {}
        return out;
    }

    private static void number(JSONObject in, JSONObject out, String k, double min, double max)
            throws org.json.JSONException {
        if (!(in.opt(k) instanceof Number)) return;
        double x = in.optDouble(k);
        if (Double.isFinite(x)) out.put(k, Math.max(min, Math.min(max, x)));
    }

    private void save(String key, Object value, boolean drag) {
        JSONObject cfg = read(prefs);
        try {
            if (key == null) {
                cfg.put("eyeScale", 1).put("brightness", .78).put("safeLeft", 28).put("showClock", true);
            } else cfg.put(key, value);
        } catch (org.json.JSONException ignored) { return; }
        SharedPreferences.Editor edit = prefs.edit().putString("web_cfg_json", cfg.toString());
        if ("petMood".equals(key)) edit.putString("pet_mood", (String) value);
        edit.apply();
        if (!drag) flush();
        else if (!getHandler().hasCallbacks(push)) postDelayed(push, 90);
    }

    private void flush() {
        removeCallbacks(push);
        push.run();
    }

    private void refresh() {
        syncPreview();
        JSONObject cfg = read(prefs);
        syncing = true;
        size.setProgress((int) Math.round(cfg.optDouble("eyeScale", 1) * 100) - 65);
        light.setProgress((int) Math.round(cfg.optDouble("brightness", .78) * 100) - 30);
        left.setProgress((int) Math.round(cfg.optDouble("safeLeft", 28)));
        clock.setChecked(cfg.optBoolean("showClock", true));
        syncing = false;
        String selected = cfg.optString(MOOD, ONLINE ? "auto" : "idle");
        for (int i = 0; i < buttons.length; i++) {
            if (buttons[i] == null) continue;
            boolean active = MOODS[i].equals(selected);
            buttons[i].setSelected(active);
            buttons[i].setTextColor(active ? 0xff0b0e14 : COLORS[i]);
            buttons[i].setBackground(box(active ? COLORS[i] : 0xff10151e, active ? COLORS[i] : 0xff344154));
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(listener);
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener);
        flush();
        super.onDetachedFromWindow();
    }
}
