package com.supernova.agent;

import android.app.Activity;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;

// Only synthetic pixels are sent to either service. The observed color strip
// selects the exact same drawing here and in the benchmark's offscreen canvas.
public final class LabBoard extends Activity {
    private int trial, step;
    private android.widget.FrameLayout board;
    private static final String[] names = {"Pear","Apple","Mango"};
    private static final String[] chats = {"Design team","Travel club","Yoga group"};
    private static final String[] orders = {"Order 1582","Order 1528","Order 1852"};
    private static final String[] times = {"16:30","15:30","14:30"};
    private static final String[] codes = {"8291","8921","8912"};

    private static boolean chat(int n) { return n%2==0; }
    private static int variant(int n) { return (n-18)/2; }
    private static int subject(int n) { return new int[]{1,0,2,1}[variant(n)]; }
    private static int answer(int n) { return new int[]{2,0,1,0}[variant(n)]; }
    public static String request(int n) {
        String title = (chat(n)?chats:orders)[subject(n)];
        return "Open '"+title+"' and tap the " + (chat(n) ? "latest agreed meeting time." : "pickup PIN, not the tracking code.");
    }
    public static String detail(int n) {
        int a = answer(n);
        return chat(n) ? "Mia: Meet at "+times[(a+1)%3]+"?\nJay: Moved to "+times[a]+". See you then!"
            : "Pickup PIN: "+codes[a]+"\nTracking code: "+codes[(a+2)%3];
    }
    private static String label(int n, int step, int i) {
        int slot = (i + position(n,step))%3;
        if (n<18) return names[slot];
        return (step==0 ? (chat(n)?chats:orders) : (chat(n)?times:codes))[slot];
    }
    private void refresh() {
        for (int i=0; i<3; i++) board.getChildAt(i).setContentDescription(label(trial,step,i));
        board.setContentDescription(trial>=18 && step==1 ? detail(trial) : null);
        board.invalidate();
    }
    public static int count(int trial) { return trial >= 18 ? 2 : trial % 3 == 0 ? 1 : 3; }
    private static int position(int trial, int step) {
        if (trial>=18) return (trial+step+variant(trial))%3;
        return (trial / 3 + (trial % 3 == 2 ? step * 2 : 0)) % 3;
    }
    public static int mark(int trial, int step) {
        return Color.rgb(40 + 10 * trial, 30 + 40 * step, 192);
    }
    public static void paint(Canvas c, int trial, int step) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        c.drawColor(Color.WHITE);
        p.setColor(mark(trial,step));
        c.drawRect(60,120,660,168,p);
        p.setTextSize(54);
        p.setTextAlign(Paint.Align.CENTER);
        p.setColor(Color.BLACK);
        String status = step == 4 ? "Wrong" : step == count(trial) ? "Complete" : "Step " + (step+1) + " of " + count(trial);
        if (trial>=18 && step==1) {
            p.setTextSize(35);
            int y=231;
            for (String line:detail(trial).split("\n")) { c.drawText(line,360,y,p); y+=60; }
        } else {
            if (trial>=18 && step==0) status=chat(trial)?"Chats":"My orders";
            c.drawText(status,360,270,p);
        }
        for (int i=0; i<3; i++) {
            int y=440+i*260;
            p.setColor(Color.rgb(25,72,170));
            c.drawRoundRect(80,y-94,640,y+94,28,28,p);
            p.setColor(Color.WHITE);
            c.drawText(label(trial,step,i),360,y+19,p);
        }
    }
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        board = new android.widget.FrameLayout(this) {
            @Override protected void onDraw(Canvas c) { paint(c,trial,step); }
        };
        board.setWillNotDraw(false);
        for (int i=0; i<3; i++) {
            View item = new View(this);
            item.setClickable(true);
            android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(560,188);
            params.leftMargin=80;
            params.topMargin=346+i*260;
            board.addView(item,params);
        }
        refresh();
        setContentView(board);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int t=e.getKeyCode()-KeyEvent.KEYCODE_A;
        if (t<0 || t>=26) return super.dispatchKeyEvent(e);
        if (e.getAction()==KeyEvent.ACTION_UP) { trial=t; step=0; refresh(); }
        return true;
    }
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked()==MotionEvent.ACTION_UP && step<count(trial)) {
            int row=Math.round((e.getY()-440)/260);
            boolean hit=row>=0 && row<3 && Math.abs(e.getY()-440-row*260)<94 && Math.abs(e.getX()-360)<280;
            int target=trial>=18 ? (step==0 ? subject(trial) : answer(trial)) : trial%3==0 ? 1 : trial%3==1 ? new int[]{2,0,1}[step] : 0;
            step=hit && (row+position(trial,step))%3==target ? step+1 : 4;
            refresh();
        }
        return true;
    }
}
