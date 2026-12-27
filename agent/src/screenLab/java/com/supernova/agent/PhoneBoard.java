package com.supernova.agent;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;

/** Physical display fixture. The canvas exposes no accessibility buttons or private content. */
public final class PhoneBoard extends Activity {
    public static final int UNKNOWN = -1, READY = 0, TAPPED = 1, HELD = 2, SWIPED = 3, WRONG = 4;
    private static final int[] MARKS = {0xffa22ced, 0xff12b05d, 0xffed9410, 0xff0fb9ce, 0xffe81a3c};
    private static final String[] STATUS = {"Ready", "Complete", "Held", "Swiped", "Wrong"};
    private static final String[] BUTTONS = {"Pear", "Apple", "Mango"};

    /** Look for a large color strip in the top third even if system bars were cropped. */
    public static int state(Bitmap frame) {
        int w = frame.getWidth(), h = frame.getHeight();
        if (w < 32 || h < 32) return UNKNOWN;
        int[] counts = new int[MARKS.length];
        int[] row = new int[w];
        int samples = 0;
        for (int y = 0; y < h / 3; y += Math.max(1, h / 128)) {
            frame.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = w / 6; x < w * 5 / 6; x += Math.max(1, w / 64)) {
                samples++;
                int px = row[x];
                for (int i = 0; i < MARKS.length; i++) {
                    if (Math.abs(Color.red(px) - Color.red(MARKS[i])) <= 8 &&
                        Math.abs(Color.green(px) - Color.green(MARKS[i])) <= 8 &&
                        Math.abs(Color.blue(px) - Color.blue(MARKS[i])) <= 8) counts[i]++;
                }
            }
        }
        int result = UNKNOWN;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] < samples / 24) continue;
            if (result != UNKNOWN) return UNKNOWN;
            result = i;
        }
        return result;
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View board = new View(this) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            private int status = READY;
            private float downX, downY;

            private float width() { return getWidth() - getPaddingLeft() - getPaddingRight(); }
            private float height() { return getHeight() - getPaddingTop() - getPaddingBottom(); }

            @Override protected void onDraw(Canvas canvas) {
                float w = width(), h = height();
                canvas.drawColor(Color.WHITE);
                canvas.save();
                canvas.translate(getPaddingLeft(), getPaddingTop());
                p.setColor(MARKS[status]);
                canvas.drawRect(w * .1f, h * .05f, w * .9f, h * .095f, p);
                p.setTextSize(Math.min(w * .082f, h * .075f));
                p.setTextAlign(Paint.Align.CENTER);
                float baseline = -(p.ascent() + p.descent()) / 2;
                p.setColor(Color.BLACK);
                canvas.drawText(STATUS[status], w / 2, h * .17f + baseline, p);
                for (int i = 0; i < BUTTONS.length; i++) {
                    float y = h * (.31f + i * .19f);
                    p.setColor(0xff1948aa);
                    canvas.drawRoundRect(w * .1f, y - h * .07f, w * .9f, y + h * .07f,
                            h * .02f, h * .02f, p);
                    p.setColor(Color.WHITE);
                    canvas.drawText(BUTTONS[i], w / 2, y + baseline, p);
                }
                canvas.restore();
            }

            @Override public boolean onTouchEvent(MotionEvent e) {
                float x = (e.getX() - getPaddingLeft()) / width();
                float y = (e.getY() - getPaddingTop()) / height();
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = x;
                    downY = y;
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    if (Math.abs(y - downY) >= .08f && Math.abs(x - downX) <= .1f) status = SWIPED;
                    else if (x < .1f || x > .9f || Math.abs(y - .5f) > .07f) status = WRONG;
                    else if (e.getEventTime() - e.getDownTime() >= 450) status = HELD;
                    else status = status == TAPPED ? WRONG : TAPPED;
                    invalidate();
                }
                return true;
            }
        };
        board.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        board.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(board);
    }
}
