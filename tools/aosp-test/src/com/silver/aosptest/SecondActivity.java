package com.silver.aosptest;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class SecondActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.rgb(235, 245, 235));
        TextView tv = new TextView(this);
        tv.setText("Second activity OK\nfrom=" + getIntent().getStringExtra("from"));
        tv.setTextSize(22f);
        tv.setTextColor(Color.rgb(20, 60, 30));
        tv.setGravity(Gravity.CENTER);
        box.addView(tv);
        Button b = new Button(this);
        b.setText("Finish with result");
        b.setOnClickListener(v -> {
            Intent data = new Intent();
            data.putExtra("result", "second-ok");
            setResult(RESULT_OK, data);
            finish();
        });
        box.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(box);
    }
}
