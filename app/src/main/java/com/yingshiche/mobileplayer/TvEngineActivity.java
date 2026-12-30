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
 * 失败停当前内核分类报错，手动返回换线路/内核/刷新，
 * 不自动轮换、不自动重解析。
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
    private boolean errorShown;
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
        errorShown = false;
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

    /** 失败停当前内核：只报错一次，不自动切内核/重解析/换线路。 */
    private void onEngineError(String message) {
        if (errorShown) return;
        errorShown = true;
        statusTv.setText(message + "\n已停在当前内核，按返回退出，可手动换线路/内核/刷新");
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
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
