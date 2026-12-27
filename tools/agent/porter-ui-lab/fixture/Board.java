package com.supernova.controlsfixture;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Synthetic foreground target. Only successful Apple clicks advance the counter. */
public final class Board extends Activity {
    private int step;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        TextView status = new TextView(this);
        status.setText("Step 0");
        status.setTextSize(28);
        status.setGravity(Gravity.CENTER);
        col.addView(status, -1, 170);
        for (String name : new String[]{"Pear", "Apple", "Mango"}) {
            Button btn = new Button(this);
            btn.setAllCaps(false);
            btn.setText(name);
            btn.setTextSize(24);
            btn.setOnClickListener(v -> {
                if (!name.equals("Apple")) step = -1;
                if (step >= 0) step++;
                status.setText(step < 0 ? "Wrong" : "Step " + step);
                android.util.Log.i("SupernovaFixture", "step=" + step);
            });
            col.addView(btn, -1, 205);
        }
        setContentView(col);
    }
}
