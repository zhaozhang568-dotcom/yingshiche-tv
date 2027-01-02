package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 影视车登录框（电视版）：账号 / 密码 / imei（5 位数字）居中卡片，
 * 遥控方向键在输入框与按钮间移动；也可扫码登录（手机同步账号密码，
 * 回到本页自动填好，imei 在电视上自己填）。填账号即进，不做服务器校验，
 * 保存后生成「影视车」接口设为当前使用（见 YscLogin）。
 */
public class YscLoginActivity extends TvActivity {
    private EditText userInput;
    private EditText passInput;
    private EditText imeiInput;
    private TextView errorText;
    private boolean resumedOnce = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.PANEL);
        bg.setCornerRadius(Ui.dp(this, 20));
        bg.setStroke(Ui.dp(this, 1), Ui.lineColor());
        card.setBackground(bg);
        int pad = Ui.dp(this, 36);
        card.setPadding(pad, Ui.dp(this, 28), pad, Ui.dp(this, 28));

        TextView title = Ui.text(this, "影视车登录", 28, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        card.addView(title, matchWrap());

        TextView sub = Ui.text(this,
                "内部专用 · 填账号密码和 imei 即可进入，也可手机扫码同步",
                14, Ui.MUTED);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = Ui.dp(this, 8);
        card.addView(sub, subLp);

        userInput = input("账号", InputType.TYPE_CLASS_TEXT, 0);
        passInput = input("密码",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 0);
        imeiInput = input("imei（5 位数字）", InputType.TYPE_CLASS_NUMBER, 5);
        addField(card, "账号", userInput);
        addField(card, "密码", passInput);
        addField(card, "imei", imeiInput);

        errorText = Ui.text(this, "", 14, Ui.PINK);
        errorText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams errLp = matchWrap();
        errLp.topMargin = Ui.dp(this, 10);
        card.addView(errorText, errLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);
        Button loginBtn = Ui.capsule(this, "登录");
        loginBtn.setTextColor(Ui.capsuleTextColor(Ui.PINK));
        loginBtn.setOnClickListener(v -> doLogin());
        btnRow.addView(loginBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 220), Ui.dp(this, 50)));
        Button qrBtn = Ui.capsule(this, "扫码登录");
        qrBtn.setOnClickListener(v -> startActivity(
                new Intent(this, YscQrActivity.class).putExtra("mode", "login")));
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 220), Ui.dp(this, 50));
        qrLp.leftMargin = Ui.dp(this, 16);
        btnRow.addView(qrBtn, qrLp);
        LinearLayout.LayoutParams rowLp = matchWrap();
        rowLp.topMargin = Ui.dp(this, 16);
        card.addView(btnRow, rowLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 560), FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        root.addView(card, cardLp);
        setContentView(root);
        prefill(true);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private EditText input(String hint, int inputType, int maxLen) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTextSize(16);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(Ui.MUTED);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.cardColor());
        bg.setCornerRadius(Ui.dp(this, 12));
        bg.setStroke(Ui.dp(this, 1), Ui.lineColor());
        e.setBackground(bg);
        e.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 12));
        e.setFocusable(true);
        if (maxLen > 0)
            e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLen)});
        return e;
    }

    private void addField(LinearLayout card, String label, EditText field) {
        TextView tv = Ui.text(this, label, 14, Ui.MUTED);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = Ui.dp(this, 16);
        card.addView(tv, lp);
        LinearLayout.LayoutParams flp = matchWrap();
        flp.topMargin = Ui.dp(this, 6);
        card.addView(field, flp);
    }

    /** 预填已保存/扫码同步的账号密码与 imei；焦点落第一个空项。 */
    private void prefill(boolean focus) {
        String user = YscLogin.savedUser();
        String pass = YscLogin.savedPass();
        String imei = YscLogin.savedImei();
        if (!user.isEmpty()) userInput.setText(user);
        if (!pass.isEmpty()) passInput.setText(pass);
        if (!imei.isEmpty()) imeiInput.setText(imei);
        if (!focus) return;
        EditText target = user.isEmpty() ? userInput
                : pass.isEmpty() ? passInput : imeiInput;
        target.post(target::requestFocus);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从扫码登录回来：账号密码已同步则自动填好，焦点落 imei
        if (resumedOnce && !YscLogin.savedUser().isEmpty()) {
            prefill(true);
            if (YscLogin.isLoggedIn()) finish();
        }
        resumedOnce = true;
    }

    private void doLogin() {
        String user = userInput.getText().toString().trim();
        String pass = passInput.getText().toString();
        String imei = imeiInput.getText().toString().trim();
        if (user.isEmpty()) {
            errorText.setText("请填写账号");
            userInput.requestFocus();
            return;
        }
        if (pass.isEmpty()) {
            errorText.setText("请填写密码");
            passInput.requestFocus();
            return;
        }
        if (imei.length() != 5 || !imei.matches("\\d{5}")) {
            errorText.setText("imei 须为 5 位数字");
            imeiInput.requestFocus();
            return;
        }
        YscLogin.save(user, pass, imei);
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 登录门：返回键退出软件，不许绕过登录进首页
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            finishAffinity();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
