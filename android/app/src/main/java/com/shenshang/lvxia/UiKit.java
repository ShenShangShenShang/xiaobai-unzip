package com.shenshang.lvxia;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

/** 手工搓的轻量 UI 件，不依赖 Material 库，包体小、启动快 */
public final class UiKit {

    public static final int BLUE = 0xFF1A6FD4;
    public static final int BLUE_DARK = 0xFF145CB0;
    public static final int GREY_TRACK = 0xFFE8EAEE;
    public static final int TEXT = 0xFF15181D;
    public static final int TEXT_SUB = 0xFF6B7280;
    public static final int BORDER = 0xFFE4E7EC;
    public static final int GREEN = 0xFF12804A;
    public static final int PAGE_BG = 0xFFF3F5F8;
    public static final int CARD_BG = 0xFFFFFFFF;
    public static final int SOFT_BLUE = 0xFFEAF1FB;

    private UiKit() {}

    public static int dp(Context ctx, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    public static GradientDrawable round(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    public static GradientDrawable roundStroke(int fill, float radiusPx, int strokeColor, int strokeWidth) {
        GradientDrawable d = round(fill, radiusPx);
        d.setStroke(strokeWidth, strokeColor);
        return d;
    }

    /** 带按下反馈的圆角按钮背景 */
    public static StateListDrawable buttonBg(int normal, int pressed, float radiusPx) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, round(pressed, radiusPx));
        s.addState(new int[]{}, round(normal, radiusPx));
        return s;
    }

    public static TextView button(Context ctx, String text, boolean primary) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(16);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setHeight(dp(ctx, 54));
        tv.setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0);
        if (primary) {
            tv.setTextColor(Color.WHITE);
            tv.setBackground(buttonBg(BLUE, BLUE_DARK, dp(ctx, 14)));
        } else {
            tv.setTextColor(TEXT);
            tv.setTypeface(android.graphics.Typeface.DEFAULT);
            tv.setBackground(buttonBg(0xFFFFFFFF, 0xFFEDF1F6, dp(ctx, 14)));
            tv.setBackground(roundStroke(CARD_BG, dp(ctx, 14), BORDER, dp(ctx, 1)));
        }
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    public static TextView smallButton(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(BLUE);
        tv.setGravity(android.view.Gravity.CENTER);
        int ph = dp(ctx, 12), pv = dp(ctx, 7);
        tv.setPadding(ph, pv, ph, pv);
        tv.setBackground(roundStroke(0xFFFFFFFF, dp(ctx, 10), BORDER, dp(ctx, 1)));
        tv.setClickable(true);
        return tv;
    }

    /**
     * 胶囊进度条。桌面版那个 ttk 进度条被主题锁成 2px 细线，
     * 最后是靠 Canvas 自绘解决的，这里沿用同一套观感：灰槽 + 蓝填充 + 圆角。
     */
    public static class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float progress = 0f;
        private int barHeight;
        private int fillColor = BLUE;
        private int trackColor = GREY_TRACK;

        public Bar(Context ctx, int heightDp) {
            super(ctx);
            barHeight = dp(ctx, heightDp);
            paint.setStyle(Paint.Style.FILL);
        }

        public void setProgress(float p) {
            if (p < 0) p = 0;
            if (p > 1) p = 1;
            if (Math.abs(p - progress) < 0.001f) return;
            progress = p;
            invalidate();
        }

        public float getProgress() { return progress; }

        public void setColors(int fill, int track) {
            fillColor = fill;
            trackColor = track;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            setMeasuredDimension(w, barHeight);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float r = barHeight / 2f;
            rect.set(0, 0, getWidth(), barHeight);
            paint.setColor(trackColor);
            canvas.drawRoundRect(rect, r, r, paint);
            if (progress > 0) {
                rect.set(0, 0, Math.max(barHeight, getWidth() * progress), barHeight);
                paint.setColor(fillColor);
                canvas.drawRoundRect(rect, r, r, paint);
            }
        }
    }
}
