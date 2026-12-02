package org.lxde.pcmanfm;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Pure-Java crash catcher (never loads libpcmanfm_core.so).
 * On normal launch, starts MainActivity immediately and finishes so only one process/activity stays resident.
 */
public class LauncherActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (!DiagnosticsHelper.hasPendingCrash(this)) {
            launchMain();
            return;
        }

        final String report = DiagnosticsHelper.buildReport(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121417"));
        root.setPadding(32, 64, 32, 32);

        TextView title = new TextView(this);
        title.setText("PCManFM Native Crash Detected");
        title.setTextColor(Color.parseColor("#FF6B6B"));
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, 0, 0, 16);
        root.addView(title);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, 0, 0, 16);

        Button copyBtn = new Button(this);
        copyBtn.setText("Copy Report");
        copyBtn.setOnClickListener(v -> DiagnosticsHelper.copyToClipboard(this, report));
        btnRow.addView(copyBtn);

        Button shareBtn = new Button(this);
        shareBtn.setText("Share");
        shareBtn.setOnClickListener(v -> DiagnosticsHelper.shareText(this, report));
        btnRow.addView(shareBtn);

        Button launchBtn = new Button(this);
        launchBtn.setText("Clear & Launch");
        launchBtn.setOnClickListener(v -> {
            DiagnosticsHelper.clearCrashLog(this);
            launchMain();
        });
        btnRow.addView(launchBtn);

        root.addView(btnRow);

        ScrollView scroll = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(report);
        tv.setTextColor(Color.parseColor("#E0E4E8"));
        tv.setTextSize(11f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        scroll.addView(tv);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private void launchMain() {
        Intent i = new Intent(this, MainActivity.class);
        startActivity(i);
        finish();
    }
}
