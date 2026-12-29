package com.feiplay.nativeui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 赞助荣誉墙：名单与官网 sponsors.json 同步，遥控可滚动。 */
public class YscSponsorsActivity extends TvActivity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout list;
    private TextView status;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 48), Ui.dp(this, 28), Ui.dp(this, 48), Ui.dp(this, 28));
        TextView title = Ui.text(this, "赞助荣誉墙", 28, Ui.TEXT);
        root.addView(title);
        status = Ui.text(this, "正在同步赞助名单…", 15, Ui.MUTED);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 10);
        root.addView(status, stLp);
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = Ui.dp(this, 16);
        root.addView(scroll, scLp);
        setContentView(root);
        load();
    }

    private void load() {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "https://yingshiche.pages.dev/sponsors.json").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("Cache-Control", "no-cache");
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                } finally {
                    c.disconnect();
                }
                JSONObject rootJson = new JSONObject(sb.toString());
                JSONArray arr = rootJson.optJSONArray("entries");
                handler.post(() -> render(rootJson, arr));
            } catch (Throwable t) {
                handler.post(() -> {
                    status.setText("赞助名单同步失败，检查网络后重试");
                    Button retry = Ui.capsule(this, "重试");
                    retry.setOnClickListener(v -> {
                        list.removeAllViews();
                        status.setText("正在同步赞助名单…");
                        load();
                    });
                    list.addView(retry, new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44)));
                    retry.requestFocus();
                });
            }
        }, "ysc-sponsors").start();
    }

    private void render(JSONObject rootJson, JSONArray arr) {
        String desc = rootJson.optString("description");
        status.setText(desc.isEmpty() ? "感谢每一位赞助的朋友" : desc);
        int count = arr == null ? 0 : arr.length();
        int rows = Math.max(count, 3);
        Button first = null;
        for (int i = 0; i < rows; i++) {
            JSONObject e = i < count ? arr.optJSONObject(i) : null;
            String name = e == null ? "虚位以待" : e.optString("name", "热心朋友");
            if (name.isEmpty()) name = "热心朋友";
            String amount = e == null ? "" : e.optString("amount");
            String message = e == null ? "" : e.optString("message");
            String label = (i + 1) + ". " + name
                    + (amount.isEmpty() ? "" : " · " + amount)
                    + (message.isEmpty() ? "" : " · " + message);
            Button row = Ui.capsule(this, label);
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
            lp.topMargin = Ui.dp(this, i == 0 ? 0 : 8);
            list.addView(row, lp);
            if (first == null) first = row;
        }
        if (first != null) first.requestFocus();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
