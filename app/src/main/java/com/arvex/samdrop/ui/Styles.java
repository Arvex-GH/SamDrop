package com.arvex.samdrop.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small helpers that give the app its iOS-flavoured look without any UI framework dependency. */
public final class Styles {

    public static final int BLUE = Color.parseColor("#0A84FF");
    public static final int GREEN = Color.parseColor("#30D158");
    public static final int RED = Color.parseColor("#FF453A");
    public static final int GRAY = Color.parseColor("#9AA4B2");
    public static final int WHITE = Color.parseColor("#F2F4F8");
    public static final int CARD = Color.parseColor("#14FFFFFF");
    public static final int CARD_STROKE = Color.parseColor("#1FFFFFFF");

    private Styles() {
    }

    public static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable rounded(int fill, float radiusDp, Context context) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(context, radiusDp));
        return d;
    }

    public static GradientDrawable roundedStroke(int fill, int strokeColor, float radiusDp, Context context) {
        GradientDrawable d = rounded(fill, radiusDp, context);
        d.setStroke(dp(context, 1), strokeColor);
        return d;
    }

    public static GradientDrawable background(Context context) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#0E1828"), Color.parseColor("#06090F")});
        return d;
    }

    public static LinearLayout card(Context context) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedStroke(CARD, CARD_STROKE, 22, context));
        int pad = dp(context, 18);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(context, 14);
        card.setLayoutParams(lp);
        return card;
    }

    public static TextView text(Context context, String value, float sizeSp, int color, boolean medium) {
        TextView tv = new TextView(context);
        tv.setText(value);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return tv;
    }

    public static TextView mono(Context context, String value, float sizeSp, int color) {
        TextView tv = text(context, value, sizeSp, color, false);
        tv.setTypeface(Typeface.MONOSPACE);
        return tv;
    }

    public static LinearLayout row(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        return row;
    }

    public static View spacer(Context context, float dp) {
        View v = new View(context);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(context, dp)));
        return v;
    }

    public static View flexibleSpace(Context context) {
        View v = new View(context);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        return v;
    }

    public static View dot(Context context, int color, float sizeDp) {
        View v = new View(context);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp));
        v.setLayoutParams(lp);
        return v;
    }
}
