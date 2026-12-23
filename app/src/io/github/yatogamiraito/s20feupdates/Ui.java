/*
 * The app's building blocks: pages with a header in the logo's colours, groups of rows, and four kinds of buttons.
 * One page has one HERO button, the thing to do there; everything else is quieter.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

final class Ui {
    static final int HERO = 0, GLASS = 1, FILLED = 2, PLAIN = 3;
    static final int FILL = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    // One UI Sans with its real weights; other systems fall back to their default font
    static final Typeface FONT = Typeface.create("sec", Typeface.NORMAL);
    static final Typeface REGULAR = Typeface.create(FONT, 400, false), STRONG = Typeface.create(FONT, 600, false);
    static final Typeface DIGITS = Typeface.create(Typeface.create("sec-num-fixed", Typeface.NORMAL), 300, false);

    final Activity a;
    final float density;

    Ui(Activity a) { this.a = a; density = a.getResources().getDisplayMetrics().density; }

    int dp(int v) { return Math.round(v * density); }

    static LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(FILL, WRAP);
        p.topMargin = top;
        return p;
    }

    TextView text(CharSequence s, float size, int color, boolean strong) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(a.getColor(color));
        t.setTypeface(strong ? STRONG : REGULAR);
        return t;
    }

    static void show(View v, boolean on) { v.setVisibility(on ? View.VISIBLE : View.GONE); }

    // ---------------------------------------------------------------- buttons

    static final class Btn extends Button {
        Btn(Activity a) { super(a); }
        @Override public void setEnabled(boolean e) { super.setEnabled(e); setAlpha(e ? 1f : 0.45f); }
    }

    Button button(int res, int kind, View.OnClickListener l) {
        Btn b = new Btn(a);
        b.setText(res);
        b.setAllCaps(false);
        b.setTextSize(16f);
        b.setTypeface(STRONG);
        b.setStateListAnimator(null);
        b.setMinHeight(dp(52));
        b.setMinimumHeight(dp(52));
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(l);
        style(b, kind);
        return b;
    }

    void style(Button b, int kind) {
        GradientDrawable g = new GradientDrawable(), mask = new GradientDrawable();
        g.setCornerRadius(dp(26));
        mask.setCornerRadius(dp(26));
        mask.setColor(0xFFFFFFFF);
        int text = a.getColor(kind == HERO ? R.color.on_hero_button : kind == GLASS ? R.color.on_hero : kind == FILLED ? R.color.on_accent : R.color.accent);
        g.setColor(kind == HERO ? a.getColor(R.color.hero_button) : kind == GLASS ? a.getColor(R.color.glass) : kind == FILLED ? a.getColor(R.color.accent) : 0);
        if (kind == GLASS) g.setStroke(dp(1), a.getColor(R.color.glass_line));
        b.setTextColor(text);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(text & 0xFFFFFF | 0x33000000), g, mask));
        b.setPadding(dp(18), dp(10), dp(18), dp(10));
    }

    /**
     * For actions that need a second tap: the first one shows what will happen and returns false. After a while without
     * a second tap the button goes back to its normal text, so that a later stray tap does nothing.
     */
    static boolean confirmed(TextView b, int question) { return confirmed(b, b.getContext().getString(question)); }

    static boolean confirmed(TextView b, CharSequence question) {
        if (b.getTag() instanceof Runnable) { disarm(b); return true; }
        CharSequence normal = b.getText();
        Runnable back = new Runnable() { public void run() { if (b.getTag() == this) { b.setTag(null); b.setText(normal); } } };
        b.setTag(back);
        b.setText(question);
        b.postDelayed(back, 10_000);
        return false;
    }

    static void disarm(TextView b) {
        if (!(b.getTag() instanceof Runnable)) return;
        Runnable back = (Runnable) b.getTag();
        b.removeCallbacks(back);
        back.run();
    }

    // ---------------------------------------------------------------- groups

    LinearLayout group() {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(a.getColor(R.color.card));
        g.setCornerRadius(dp(22));
        c.setBackground(g);
        return c;
    }

    TextView title(LinearLayout group, int res) {
        TextView t = text(a.getString(res), 17f, R.color.text_primary, true);
        t.setAccessibilityHeading(true);
        group.addView(t, lp(0));
        return t;
    }

    void line(LinearLayout group) {
        View v = new View(a);
        v.setBackgroundColor(a.getColor(R.color.line));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(FILL, Math.max(1, dp(1)));
        p.topMargin = p.bottomMargin = dp(12);
        group.addView(v, p);
    }

    /** A name above its value, with a line to the row before it. */
    TextView row(LinearLayout group, int label, CharSequence value) {
        if (group.getChildCount() > 0) line(group);
        group.addView(text(a.getString(label), 13f, R.color.text_secondary, false), lp(0));
        TextView v = text(value, 16f, R.color.text_primary, false);
        v.setTextIsSelectable(true);
        group.addView(v, lp(dp(2)));
        return v;
    }

    void add(LinearLayout group, Button b) { group.addView(b, lp(dp(10))); }

    // ---------------------------------------------------------------- pages

    /** A scrolling page: the header (title, one sentence, progress, buttons) and the groups below it. */
    final class Page extends FrameLayout {
        final Waves waves = new Waves(a);
        final LinearLayout hero = new LinearLayout(a), content = new LinearLayout(a);
        final ImageView logo = new ImageView(a), about = new ImageView(a);
        final TextView title, sub;
        final ProgressBar progress;
        private final ScrollView scroll = new ScrollView(a);
        private final View scrim = new View(a);

        Page(int titleRes, CharSequence subText) {
            super(a);
            LinearLayout all = new LinearLayout(a);
            all.setOrientation(LinearLayout.VERTICAL);
            hero.setOrientation(LinearLayout.VERTICAL);
            hero.setBackground(waves);

            LinearLayout bar = new LinearLayout(a);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            logo.setImageResource(R.drawable.raito_logo);
            logo.setContentDescription(a.getString(R.string.logo_desc));
            bar.addView(logo, new LinearLayout.LayoutParams(dp(34), dp(34)));
            TextView name = text(a.getString(R.string.app_name), 16f, R.color.on_hero, true);
            name.setPaddingRelative(dp(10), 0, dp(10), 0);
            bar.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));
            about.setImageResource(R.drawable.ic_about);
            about.setImageTintList(ColorStateList.valueOf(a.getColor(R.color.on_hero)));
            about.setScaleType(ImageView.ScaleType.CENTER);
            about.setContentDescription(a.getString(R.string.btn_about));
            GradientDrawable mask = new GradientDrawable();
            mask.setShape(GradientDrawable.OVAL);
            mask.setColor(0xFFFFFFFF);
            about.setBackground(new RippleDrawable(ColorStateList.valueOf(a.getColor(R.color.glass_line)), null, mask));
            bar.addView(about, new LinearLayout.LayoutParams(dp(48), dp(48)));
            hero.addView(bar, lp(0));

            title = text(a.getString(titleRes), 28f, R.color.on_hero, true);
            title.setAccessibilityHeading(true);
            title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            hero.addView(title, lp(dp(22)));
            sub = text("", 15f, R.color.on_hero, false);
            sub.setLineSpacing(0, 1.12f);
            hero.addView(sub, lp(dp(6)));
            sub(subText);
            progress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(1000);
            ColorStateList on = ColorStateList.valueOf(a.getColor(R.color.on_hero));
            progress.setProgressTintList(on);
            progress.setIndeterminateTintList(on);
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(a.getColor(R.color.glass_line)));
            progress.setVisibility(GONE);
            hero.addView(progress, lp(dp(14)));
            View gap = new View(a);
            hero.addView(gap, new LinearLayout.LayoutParams(FILL, dp(10)));

            all.addView(hero, lp(0));
            content.setOrientation(LinearLayout.VERTICAL);
            all.addView(content, lp(0));
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(all);
            addView(scroll, new LayoutParams(FILL, FILL));
            // keeps the clock readable once the header has scrolled away under it
            scrim.setBackground(new ColorDrawable(a.getColor(R.color.bg)));
            scrim.setAlpha(0f);
            addView(scrim, new LayoutParams(FILL, 0, Gravity.TOP));
            scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> scrim.setAlpha(y >= hero.getHeight() - scrim.getHeight() - dp(32) ? 1f : 0f));
        }

        void sub(CharSequence s) { sub.setText(s); show(sub, s != null && s.length() > 0); }

        void insets(int left, int top, int right) {
            hero.setPadding(left + dp(20), top + dp(8), right + dp(20), dp(24));
            content.setPadding(left + dp(12), 0, right + dp(12), dp(20));
            scrim.getLayoutParams().height = top;
            scrim.requestLayout();
        }

        void add(View v) { content.addView(v, lp(dp(12))); }

        /** Small text on the page itself, lined up with the text inside the groups. */
        TextView note(CharSequence s) {
            TextView t = text(s, 13f, R.color.text_secondary, false);
            t.setLineSpacing(0, 1.12f);
            t.setPadding(dp(18), 0, dp(18), 0);
            add(t);
            return t;
        }
    }
}
