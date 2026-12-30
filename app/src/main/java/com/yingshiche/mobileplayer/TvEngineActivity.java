package com.yingshiche.mobileplayer;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import xyz.doikki.videoplayer.ijk.IjkPlayer;
import xyz.doikki.videoplayer.mpv.MpvPlayer;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.PlaybackEventLog;

/**
 * 独立内核页（MPV/IJK 手动入口，遥控可达）：播放逻辑整套走
 * 手机端 AbstractPlayer（MPV=MpvPlayer 含 HlsRelay 本地中继，
 * IJK=IjkPlayer，自动轮换的 EXO=core ExoPlayer）。
 * 失败恢复照手机端 PlayerSession：EXO/MPV 轮换、IJK 不自动；
 * 都试过且是自动切入时回详情页换线路，手动进入停本页报错。
 * 遥控：确认暂停/播放，左右快进退 10 秒，返回退页。
 */
public class TvEngineActivity extends Activity {

    public static final String EXTRA_ENGINE = "engine";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_HEADERS = "headers";
    public static final String EXTRA_POSITION = "position";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_AUTO_FALLBACK = "autoFallback";
    public static final String EXTRA_FAILED = "failed";

    private AbstractPlayer player;
    private TvKernel.Type engineType = TvKernel.Type.MPV;
    private TextView statusTv;
    private SurfaceView surfaceView;
    private Surface surface;
    private String url = "";
    private Map<String, String> headers;
    private long startPosition;
    private boolean autoFallback;
    private boolean prepared;
    private final TvPlayerSession session = new TvPlayerSession();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String engineName = getIntent().getStringExtra(EXTRA_ENGINE);
        url = getIntent().getStringExtra(EXTRA_URL);
        if (url == null) url = "";
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        startPosition = getIntent().getLongExtra(EXTRA_POSITION, 0);
        autoFallback = getIntent().getBooleanExtra(EXTRA_AUTO_FALLBACK, false);
        headers = parseHeaders(getIntent().getStringExtra(EXTRA_HEADERS));
        try {
            if (engineName != null) engineType = TvKernel.Type.valueOf(engineName);
        } catch (Throwable ignored) {}
        if (engineType == TvKernel.Type.EXO) engineType = TvKernel.Type.MPV;
        // 自动切入（详情 EXO 已失败）：EXO 记已试，轮换不回头
        if (autoFallback) session.markEngineTried(TvPlayerSession.ENGINE_EXO);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        statusTv = new TextView(this);
        statusTv.setTextColor(Color.WHITE);
        statusTv.setTextSize(16);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setText((title == null || title.isEmpty() ? "" : title + "\n")
                + engineType.name() + " 内核起播中…");
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        statusParams.bottomMargin = 48;
        root.addView(statusTv, statusParams);
        setContentView(root);

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                surface = holder.getSurface();
                if (player == null) startEngine(engineType);
                else attachSurface();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format,
                                                 int width, int height) {
                surface = holder.getSurface();
                attachSurface();
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surface = null;
            }
        });
    }

    private void attachSurface() {
        if (player != null && surface != null && surface.isValid()) {
            player.setSurfaceSize(surfaceView.getWidth(), surfaceView.getHeight());
            player.setSurface(surface);
        }
    }

    private int engineCode(TvKernel.Type type) {
        switch (type) {
            case IJK: return TvPlayerSession.ENGINE_IJK;
            case EXO: return TvPlayerSession.ENGINE_EXO;
            default: return TvPlayerSession.ENGINE_MPV;
        }
    }

    private void startEngine(TvKernel.Type type) {
        engineType = type;
        prepared = false;
        if (player != null) {
            try { player.release(); } catch (Throwable ignored) {}
            player = null;
        }
        if (type == TvKernel.Type.MPV && !TvMpvLibs.ensureLoaded(this)) {
            onEngineError(TvMpvLibs.loadError());
            return;
        }
        try {
            switch (type) {
                case IJK:
                    player = new IjkPlayer(this);
                    break;
                case EXO:
                    player = new com.github.tvbox.osc.player.ExoPlayer(this);
                    break;
                default:
                    player = new MpvPlayer(this);
                    break;
            }
        } catch (Throwable t) {
            onEngineError(type.name() + " 内核初始化失败：" + t.getClass().getSimpleName());
            return;
        }
        final AbstractPlayer current = player;
        current.setPlayerEventListener(new AbstractPlayer.PlayerEventListener() {
            @Override public void onError() {
                if (player != current) return;
                String detail = PlaybackEventLog.lastErrorDetail();
                onEngineError(engineType.name() + " 播放失败"
                        + (detail == null || detail.isEmpty() ? "" : "\n" + detail));
            }
            @Override public void onCompletion() {
                statusTv.setText("播放结束，按返回退出");
            }
            @Override public void onInfo(int what, int extra) {
                if (what == AbstractPlayer.MEDIA_INFO_BUFFERING_START)
                    statusTv.setText("缓冲中…");
            }
            @Override public void onPrepared() {
                prepared = true;
                current.start();
                statusTv.setText(engineType.name() + " 内核播放中");
            }
            @Override public void onVideoSizeChanged(int width, int height) {}
        });
        statusTv.setText(type.name() + " 内核起播中…");
        current.initPlayer();
        current.setDataSource(url, headers);
        if (startPosition > 0) current.setStartPosition(startPosition);
        attachSurface();
        current.prepareAsync();
    }

    /** 失败恢复链（手机端 PlayerSession）：轮换 EXO/MPV，IJK 不自动。 */
    private void onEngineError(String message) {
        long pos = player == null ? startPosition
                : Math.max(startPosition, player.getCurrentPosition());
        TvPlayerSession.Action action =
                session.onFailure(engineCode(engineType), url, autoFallback);
        switch (action) {
            case SWITCH_EXO:
                startPosition = pos;
                Toast.makeText(this, engineType.name() + " 播不了，已自动切 EXO",
                        Toast.LENGTH_SHORT).show();
                startEngine(TvKernel.Type.EXO);
                return;
            case SWITCH_MPV:
                startPosition = pos;
                Toast.makeText(this, engineType.name() + " 播不了，已自动切 MPV",
                        Toast.LENGTH_SHORT).show();
                startEngine(TvKernel.Type.MPV);
                return;
            case REPARSE:
                // 本页无解析上下文：回详情页重新解析（自动切入时）
                if (autoFallback) {
                    finishWithFailure(true);
                    return;
                }
                break;
            case NEXT_LINE:
                finishWithFailure(false);
                return;
            default:
                break;
        }
        statusTv.setText(message + "\n按返回退出，可手动换线路/内核");
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void finishWithFailure(boolean reparse) {
        Intent data = new Intent();
        data.putExtra(EXTRA_FAILED, true);
        data.putExtra("reparse", reparse);
        setResult(RESULT_OK, data);
        finish();
    }

    private Map<String, String> parseHeaders(String json) {
        Map<String, String> map = new LinkedHashMap<>();
        if (json != null && !json.isEmpty()) {
            try {
                JSONObject obj = new JSONObject(json);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    map.put(key, obj.optString(key, ""));
                }
            } catch (Throwable ignored) {}
        }
        return TvPlaySpec.checkUa(map);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && player != null) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    if (player.isPlaying()) player.pause();
                    else player.start();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    player.seekTo(Math.max(0, player.getCurrentPosition() - 10_000));
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    player.seekTo(player.getCurrentPosition() + 10_000);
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
        if (player != null && player.isPlaying()) player.pause();
    }

    @Override
    protected void onDestroy() {
        if (player != null) {
            try { player.release(); } catch (Throwable ignored) {}
            player = null;
        }
        super.onDestroy();
    }
}
