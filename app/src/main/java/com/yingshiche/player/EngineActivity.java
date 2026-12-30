package com.yingshiche.player;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手动内核独立页（MPV/IJK/System）：遥控确认暂停/播放，
 * 左右快进退 10 秒，返回退页。失败停本页报错，
 * 不自动跳回、不自动切其他内核。
 */
public class EngineActivity extends Activity {

    public static final String EXTRA_ENGINE = "engine";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_HEADERS = "headers";
    public static final String EXTRA_POSITION = "position";
    public static final String EXTRA_TITLE = "title";

    private PlayerEngine engine;
    private TextView statusTv;
    private long startPosition;
    private boolean seeked;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String engineName = getIntent().getStringExtra(EXTRA_ENGINE);
        String url = getIntent().getStringExtra(EXTRA_URL);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        startPosition = getIntent().getLongExtra(EXTRA_POSITION, 0);
        Map<String, String> headers = parseHeaders(
                getIntent().getStringExtra(EXTRA_HEADERS));

        PlayerEngine.Type type = PlayerEngine.Type.MPV;
        try {
            if (engineName != null) type = PlayerEngine.Type.valueOf(engineName);
        } catch (Throwable ignored) {}
        if (type == PlayerEngine.Type.EXO) type = PlayerEngine.Type.MPV;
        final PlayerEngine.Type engineType = type;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        statusTv = new TextView(this);
        statusTv.setTextColor(Color.WHITE);
        statusTv.setTextSize(16);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setText((title == null || title.isEmpty() ? "" : title + "\n")
                + type.name() + " 内核起播中…");
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        statusParams.bottomMargin = 48;
        root.addView(statusTv, statusParams);
        setContentView(root);

        engine = PlayerManager.createEngine(this, type);
        engine.setListener(new PlayerEngine.Listener() {
            @Override public void onPrepared() {
                if (startPosition > 0 && !seeked) {
                    seeked = true;
                    engine.seekTo(startPosition);
                }
                engine.play();
                statusTv.setText(engineType.name() + " 内核播放中");
            }

            @Override public void onError(String message) {
                statusTv.setText(message);
                Toast.makeText(EngineActivity.this, message,
                        Toast.LENGTH_LONG).show();
            }

            @Override public void onEnded() {
                statusTv.setText("播放结束，按返回退出");
            }

            @Override public void onBuffering(boolean buffering) {
                if (buffering) statusTv.setText("缓冲中…");
            }
        });
        engine.setDataSource(url == null ? "" : url, headers);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                engine.attachSurface(holder.getSurface(),
                        surfaceView.getWidth(), surfaceView.getHeight());
                engine.prepare();
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format,
                                       int width, int height) {
                engine.attachSurface(holder.getSurface(), width, height);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                engine.detachSurface();
            }
        });
    }

    private Map<String, String> parseHeaders(String json) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (json == null || json.isEmpty()) return headers;
        try {
            JSONObject obj = new JSONObject(json);
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                headers.put(key, obj.optString(key, ""));
            }
        } catch (Throwable ignored) {}
        return PlaySpec.finalizeHeaders(headers);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && engine != null) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    if (engine.isPlaying()) engine.pause();
                    else engine.play();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    engine.seekTo(Math.max(0, engine.positionMs() - 10_000));
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    engine.seekTo(engine.positionMs() + 10_000);
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (engine != null && engine.isPlaying()) engine.pause();
    }

    @Override
    protected void onDestroy() {
        if (engine != null) {
            engine.release();
            engine = null;
        }
        super.onDestroy();
    }
}
