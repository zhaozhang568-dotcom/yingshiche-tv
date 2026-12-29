package com.feiplay.nativeui;

import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;

import java.util.List;
import java.util.Locale;

/**
 * 听书：列当前接口里归类为听书的源（category/genre 含听书/audio，
 * 或名称含 [听]/听书/有声），选中设为首页源并回首页浏览播放。
 * 无听书源时明说，不假装有内容。
 */
public class YscAudioActivity extends TvActivity {
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 48), Ui.dp(this, 28), Ui.dp(this, 48), Ui.dp(this, 28));
        root.addView(Ui.text(this, "听书", 28, Ui.TEXT));
        TextView status = Ui.text(this, "", 15, Ui.MUTED);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 10);
        root.addView(status, stLp);
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = Ui.dp(this, 16);
        root.addView(scroll, scLp);
        setContentView(root);

        int shown = 0;
        Button first = null;
        try {
            List<SourceBean> sources = ApiConfig.get().getSourceBeanList();
            for (SourceBean bean : sources) {
                if (bean == null || bean.getHide() == 1 || !isAudio(bean)) continue;
                Button row = Ui.capsule(this, bean.getName());
                row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
                lp.topMargin = Ui.dp(this, shown == 0 ? 0 : 8);
                list.addView(row, lp);
                if (first == null) first = row;
                row.setOnClickListener(v -> {
                    try {
                        ApiConfig.get().setSourceBean(bean);
                    } catch (Throwable ignored) {}
                    Intent home = new Intent(this, MainActivity.class);
                    home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(home);
                    finish();
                });
                shown++;
            }
        } catch (Throwable ignored) {}
        status.setText(shown == 0
                ? "当前接口没有听书源，换带 [听] 源的接口，或在设置里扫码推送接口"
                : "选一个听书源，进首页浏览收听");
        if (first != null) first.requestFocus();
    }

    private static boolean isAudio(SourceBean bean) {
        String name = bean.getName() == null ? "" : bean.getName();
        String cat = (bean.getCategory() + " " + bean.getGenre()).toLowerCase(Locale.ROOT);
        return name.contains("[听]") || name.contains("听书") || name.contains("有声")
                || cat.contains("听书") || cat.contains("audio") || cat.contains("有声");
    }
}
