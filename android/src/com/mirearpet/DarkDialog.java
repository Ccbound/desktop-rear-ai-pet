package com.mirearpet;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.Window;
import android.widget.*;

final class DarkDialog {
    private final Dialog dialog;
    private final Context context;
    private final LinearLayout body, actions;
    private final Button primary, secondary;

    DarkDialog(Context c) {
        context = c;
        dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.getWindow().setBackgroundDrawable(new ColorDrawable(0));
        ScrollView scroll = new ScrollView(c);
        scroll.setBackground(box(0xff151a23, 16));
        body = new LinearLayout(c);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(20), dp(20), dp(20));
        scroll.addView(body);
        dialog.setContentView(scroll);
        actions = new LinearLayout(c);
        actions.setPadding(0, dp(8), 0, 0);
        secondary = action(false);
        primary = action(true);
    }

    private int dp(int n) {
        return Math.round(n * context.getResources().getDisplayMetrics().density);
    }

    private GradientDrawable box(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        bg.setStroke(dp(1), 0xff263042);
        return bg;
    }

    private Button action(boolean positive) {
        Button b = new Button(context);
        b.setTextSize(14);
        b.setTextColor(positive ? 0xff09211d : 0xffdae4ef);
        b.setBackground(box(positive ? 0xff55e6c5 : 0xff202937, 12));
        b.setPadding(dp(4), dp(8), dp(4), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (positive) lp.leftMargin = dp(8);
        actions.addView(b, lp);
        return b;
    }

    DarkDialog setTitle(String title) {
        TextView t = new TextView(context);
        t.setText(title);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(0xfff5f8ff);
        return setView(t);
    }

    DarkDialog setMessage(String message) {
        TextView t = new TextView(context);
        t.setText(message);
        t.setTextSize(14);
        t.setLineSpacing(0, 1.45f);
        t.setTextColor(0xffc5d0de);
        return setView(t);
    }

    DarkDialog setView(View v) {
        if (v instanceof EditText) {
            EditText e = (EditText) v;
            e.setTextSize(14);
            e.setTextColor(0xfff5f8ff);
            e.setHintTextColor(0xff98a9bc);
            e.setBackground(box(0xff0b0e14, 10));
            e.setPadding(dp(12), dp(14), dp(12), dp(14));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        body.addView(v, lp);
        return this;
    }

    private DarkDialog bind(Button b, String text, DialogInterface.OnClickListener listener, int id) {
        b.setText(text);
        b.setOnClickListener(v -> {
            if (listener != null) listener.onClick(dialog, id);
            dialog.dismiss();
        });
        return this;
    }

    DarkDialog setPositiveButton(String text, DialogInterface.OnClickListener l) {
        return bind(primary, text, l, DialogInterface.BUTTON_POSITIVE);
    }

    DarkDialog setNegativeButton(String text, DialogInterface.OnClickListener l) {
        return bind(secondary, text, l, DialogInterface.BUTTON_NEGATIVE);
    }

    DarkDialog setOnCancelListener(DialogInterface.OnCancelListener l) {
        dialog.setOnCancelListener(l);
        return this;
    }

    DarkDialog setOnDismissListener(DialogInterface.OnDismissListener l) {
        dialog.setOnDismissListener(l);
        return this;
    }

    void show() {
        if (context instanceof Activity) {
            Activity host = (Activity) context;
            if (host.isFinishing() || host.isDestroyed()) return;
        }
        body.addView(actions);
        dialog.show();
        dialog.getWindow().setLayout(Math.min(dp(440), context.getResources()
                .getDisplayMetrics().widthPixels - dp(32)), -2);
    }
}
