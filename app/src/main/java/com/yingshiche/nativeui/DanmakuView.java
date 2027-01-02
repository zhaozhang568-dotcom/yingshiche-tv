package com.yingshiche.nativeui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;

import com.github.tvbox.osc.bean.Danmu;
import com.github.tvbox.osc.player.danmu.DanmuStyle;
import com.github.tvbox.osc.util.DanmuHelper;
import com.github.tvbox.osc.util.HawkConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 轻量弹幕层：按播放位置滚动绘制，大小屏切换时冻结一帧不重排。
 *  外观真消费设置：字号/不透明度/速度/行数/描边宽度+样式/边距(轨道间距)/
 *  字体/粗体/配色模式(原色取源色·随机色池·渐变池+方向，保留彩色按
 *  DanmuStyle.recolors)/顶底固定弹幕(mode 5/4 居中停留)。特效已删，干净。
 *
 *  不卡不掉帧（Koh 定，原生写，不接核心引擎）：
 *  ①预画贴图：每条弹幕的描边+正文+渐变只画一次成小图（后台提前画好
 *    前方十几秒的），逐帧只贴图平移——旧版每条每帧画 5 遍字，90 条
 *    一帧 450 次文字绘制，是掉帧大头。贴图总内存封顶（64 位 16MB /
 *    32 位轻量档 10MB），超了丢最旧的，滚回来再画。
 *  ②装数据挪后台：解析/测宽/排轨道/配色全在后台线程，主线程只换一份
 *    现成的；改设置同理，不再万条弹幕卡主线程一下。
 *  ③密度控制：同屏封顶（64 位 64 条 / 32 位 44 条），高峰同文刷屏
 *    2 秒内最多留 2 条；WS 实时流照旧轨道忙就丢。
 *  ④自适应降级：帧耗时连续超标自动降档（少画条数、少现画贴图、
 *    最差降 30 帧），流畅了自动升回；32 位默认低一档起。
 *  位置仍按时间算，降档只少画不改速度，不顿不跳。
 *
 *  旧修复保留：500ms 校准平滑逼近不回退（大偏差才吸附）；不用阴影
 *  模糊；WS 轨道预留；旧条目头指针清理；逐帧循环在跑不重复 invalidate。 */
public class DanmakuView extends View {
    private static class Item {
        float timeSec; String text; int lane; float width; int index;
        int color = Color.WHITE; int[] gradientStops;
        Shader shader; float shaderW = -1f; float shaderH = -1f;
        int mode = 1;                 // 1 滚动 4 底部固定 5 顶部固定（源 param 第2段）
        int origColor = Color.WHITE;  // 源给的颜色（param 第4段），原色模式用它
        // 预画贴图：spriteGen 与当前外观代次一致才可用，改设置整批作废
        volatile Bitmap sprite;
        volatile int spriteGen = -1;
        int spriteBytes;
        long spriteUsedFrame;
        boolean spriteRegistered;     // 已登记进账（只在主线程改）
        float spritePad;              // 贴图四周留白（描边外扩）
        float spriteBaseline;         // 贴图内基线距顶
    }

    /** 外观快照：后台测宽/预画贴图只读它，不碰主线程的 paint。 */
    private static class Snapshot {
        int lanes; float duration; float alpha; int strokeWidth; int strokeStyle;
        int marginPx; float textSize; float outlineOff; Typeface typeface;
        DanmuStyle style; int gen; int viewWidth;
    }

    /** 顶/底固定弹幕停留秒数（滚动用 duration，固定不滚、停一会儿走）。 */
    private static final float FIXED_DURATION = 4.5f;
    /** 后台单线程：装数据、改设置重排、提前预画贴图都走它，不抢主线程。 */
    private static final ExecutorService PREP = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "danmaku-prep");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final List<Item> items = new ArrayList<>();
    private final Matrix shaderMatrix = new Matrix();
    private int lanes = 8;
    private float duration = 9f;
    private float alpha = 1f;
    private boolean enabled = false;
    private boolean frozen = false;
    private boolean playing = false;
    private float playSpeed = 1f;
    private long basePosMs = 0;
    private long baseTimeMs = 0;
    private DanmuStyle style;
    private int strokeWidth = 3;
    private int strokeStyle = DanmuStyle.STROKE_OUTLINE;
    private int marginPx = 8;
    private int dp30;
    private boolean frameRunning = false;
    /** items 头指针：已滚完的旧条目只推进指针，不每条搬移整个列表。 */
    private int itemsHead = 0;
    /** 每条轨道下一次可进弹幕的时间（秒，播放位置口径），WS 密度控制用。 */
    private final float[] laneFreeAt = new float[16];
    /** 顶/底固定弹幕各轨道占用到何时（秒）：WS 固定条目找空行，
     *  全占满就丢，不再全叠在贴边一行上互相盖住。 */
    private final float[] topFixedFreeAt = new float[16];
    private final float[] bottomFixedFreeAt = new float[16];
    /** 后台任务句柄：换集/改设置时取消还没开跑的旧任务，
     *  旧集解析/预画不许排在新集前面堵队列（单线程队列无取消是旧病）。 */
    private Future<?> dataFuture;
    private Future<?> aheadFuture;
    private int aheadSeq = 0;
    /** 黑色底字偏移（描边/阴影替代），applyPaintParams 时算好，绘制不换算。 */
    private float outlineOff = 0f;
    /** 数据/外观代次：后台结果回来对不上就丢弃，不串集不串设置。
     *  volatile：后台预画靠它及时停旧代次，清旧后不许再贴回。 */
    private volatile int dataGen = 0;
    private volatile int spriteGen = 0;
    /** 后台装数据中也有数据（调用方 setData 后立刻问 hasData 不能误报没找到）。 */
    private boolean pendingData = false;
    private final boolean lite = Ui.lite32();

    // ---- 贴图缓存记账（只在主线程改）----
    private final ArrayDeque<Item> spriteQueue = new ArrayDeque<>();
    private long spriteBytesTotal = 0;
    private long frameNo = 0;
    private boolean aheadRunning = false;
    private float aheadUntilSec = -1f;

    // ---- 自适应降级：0 正常 / 1 降一档 / 2 保底 ----
    private int degradeTier;
    private float drawEmaMs = 0f;
    private int slowFrames = 0;
    private int goodFrames = 0;
    private long lastFrameNanos = 0;
    private boolean skipNextFrame = false;

    private int drawCap() {
        if (lite) return degradeTier == 0 ? 44 : degradeTier == 1 ? 32 : 20;
        return degradeTier == 0 ? 64 : degradeTier == 1 ? 44 : 28;
    }

    private int spriteBudget() {
        return (lite ? 10 : 16) * 1024 * 1024;
    }

    private final Choreographer.FrameCallback frameCallback = frameTimeNanos -> {
        frameRunning = false;
        if (!shouldAnimate()) return;
        // 保底档降 30 帧：位置按时间算，速度不变，只是步子大一点
        if (degradeTier == 2 && skipNextFrame) {
            skipNextFrame = false;
            postFrame();
            return;
        }
        skipNextFrame = degradeTier == 2;
        // 帧间隔超标计数（主线程被别的活拖住也算，降档保弹幕不顿）
        if (lastFrameNanos != 0) {
            float intervalMs = (frameTimeNanos - lastFrameNanos) / 1_000_000f;
            if (intervalMs > 26f && intervalMs < 200f) slowFrames++;
            else if (intervalMs <= 20f) goodFrames++;
        }
        lastFrameNanos = frameTimeNanos;
        invalidate();
        postFrame();
    };

    public DanmakuView(Context c) {
        super(c);
        dp30 = Ui.dp(c, 30);
        degradeTier = lite ? 1 : 0;
        Prefs.migrateThemeDanmakuKeys();
        readParams();
        paint.setColor(Color.WHITE);
        applyPaintParams();
        setVisibility(GONE);
    }

    private void readParams() {
        // 数值照现版 A DanmuHelper 默认：sizeScale 0.8 / alpha 0.9 / speed 1.5 / maxLine 3 / stroke 3
        float a = Prefs.floating(HawkConfig.DANMU_ALPHA, 0.9f);
        float speed = Prefs.floating(HawkConfig.DANMU_SPEED, 1.5f);
        int maxLine = Prefs.integer(HawkConfig.DANMU_MAX_LINE, 3);
        strokeWidth = Math.max(0, Math.min(8,
                Prefs.integer(HawkConfig.DANMU_STROKE, 3)));
        strokeStyle = DanmuHelper.getStrokeStyle();
        // 边距=轨道间距（照 A FrameLanes stride=行高+margin，原始 px）
        marginPx = Math.max(0, Math.min(32, DanmuHelper.getMargin()));
        lanes = Math.max(2, Math.min(16, maxLine <= 0 ? 8 : maxLine));
        duration = 9f / Math.max(0.2f, speed);
        alpha = Math.max(0.1f, Math.min(1f, a));
        try {
            style = DanmuStyle.current();
        } catch (Throwable e) {
            style = null;
        }
    }

    private void applyPaintParams() {
        float scale = Prefs.floating(HawkConfig.DANMU_SIZE_SCALE, 0.8f);
        paint.setTypeface(currentTypeface());
        paint.setAlpha(Math.round(255 * alpha));
        paint.setTextSize(Ui.dp(getContext(), 21 * scale));
        // 不用 Paint 阴影模糊（每条每帧高斯模糊是掉帧主因之一），
        // 描边/阴影用黑色偏移底字代替（预画进贴图，逐帧不再画）。
        paint.clearShadowLayer();
        outlineOff = strokeWidth > 0
                ? Math.max(1f, Ui.dp(getContext(), strokeWidth) * 0.45f) : 0f;
    }

    private Typeface currentTypeface() {
        if (style != null && style.typeface() != null) return style.typeface();
        return DanmuHelper.isBold() ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
    }

    private Snapshot snapshot() {
        Snapshot s = new Snapshot();
        s.lanes = lanes; s.duration = duration; s.alpha = alpha;
        s.strokeWidth = strokeWidth; s.strokeStyle = strokeStyle;
        s.marginPx = marginPx; s.textSize = paint.getTextSize();
        s.outlineOff = outlineOff; s.typeface = paint.getTypeface();
        s.style = style; s.gen = spriteGen;
        // 轨道排布要知道画面宽算入场清尾时间；还没量到就按 1280dp 画布估
        s.viewWidth = getWidth() > 0 ? getWidth() : Ui.dp(getContext(), 1280);
        return s;
    }

    public void setData(Danmu danmu) {
        liveActive = false;
        int gen = ++dataGen;
        // 换集先摘旧任务：排队中的直接取消，开跑的靠代次检查中途停，
        // 新集数据不用等旧集万条解析+预画跑完才轮到。
        cancelFuture(dataFuture);
        cancelFuture(aheadFuture);
        aheadSeq++;
        aheadRunning = false;
        aheadUntilSec = -1f;
        // 换集先清旧贴图再画新：旧集贴图（上限 16MB）不与新集
        // 后台预画（预算 75%）叠加，峰值封在单份预算内。旧集
        // 条目留着走文字直画过渡，新数据回来整批换掉。
        dropAllSprites();
        if (danmu == null || danmu.getData() == null || danmu.getData().isEmpty()) {
            pendingData = false;
            clearItems();
            invalidate();
            updateFrameLoop();
            return;
        }
        // 解析/测宽/排轨道/配色全挪后台，主线程只换现成的，不卡起播
        pendingData = true;
        Snapshot snap = snapshot();
        float nowSec = currentPosMs() / 1000f;
        List<Danmu.Data> raw = danmu.getData();
        dataFuture = PREP.submit(() -> {
            List<Item> built;
            try {
                built = parseItems(raw, snap, gen);
                if (built == null || gen != dataGen) return; // 已换集，停
                if (!prepareItems(built, snap, gen)) return;
                preRenderAhead(built, snap, nowSec, gen);
            } catch (Throwable e) {
                post(() -> { if (gen == dataGen) pendingData = false; });
                return;
            }
            post(() -> {
                if (gen != dataGen || liveActive) return; // 已换集/切直播，丢弃
                pendingData = false;
                aheadUntilSec = nowSec + 15f;
                clearItems();
                items.addAll(built);
                itemsHead = 0;
                registerSprites(built);
                invalidate();
                updateFrameLoop();
            });
        });
    }

    private static void cancelFuture(Future<?> f) {
        // 只取消排队中的；开跑的不中断（画贴图中断不了），靠代次检查停
        if (f != null) f.cancel(false);
    }

    /** 摘掉当前全部条目的贴图引用并清账（主线程）：只丢引用、
     *  不 recycle，免得正被 GPU 用的图被抽掉，内存系统回收。 */
    private void dropAllSprites() {
        for (Item it : items) {
            it.sprite = null;
            it.spriteGen = -1;
            it.spriteRegistered = false;
        }
        spriteQueue.clear();
        spriteBytesTotal = 0;
    }

    private void clearItems() {
        dropAllSprites();
        items.clear();
        itemsHead = 0;
        java.util.Arrays.fill(laneFreeAt, 0f);
        java.util.Arrays.fill(topFixedFreeAt, 0f);
        java.util.Arrays.fill(bottomFixedFreeAt, 0f);
    }

    private List<Item> parseItems(List<Danmu.Data> raw, Snapshot snap, int gen) {
        List<Item> out = new ArrayList<>(raw.size());
        int i = 0;
        for (Danmu.Data d : raw) {
            if ((i & 255) == 0 && gen != dataGen) return null; // 换集停旧解析
            if (d == null || d.getText() == null) continue;
            Item it = new Item();
            try {
                // param: 时间,模式,字号,颜色,…（Bilibili 口径，照 A 解析）
                String[] parts = d.getParam().split(",");
                it.timeSec = Float.parseFloat(parts[0]);
                if (parts.length > 1) {
                    try { it.mode = Integer.parseInt(parts[1].trim()); }
                    catch (Exception ignored) { it.mode = 1; }
                }
                if (parts.length > 3) {
                    try {
                        int rgb = Integer.parseInt(parts[3].trim());
                        it.origColor = 0xFF000000 | (rgb & 0xFFFFFF);
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                continue;
            }
            it.text = d.getText();
            it.index = i;
            it.lane = i++ % snap.lanes;
            out.add(it);
        }
        return out;
    }

    /** 设置改完实时生效：重读参数，后台重排重测，换回来不卡界面。 */
    public void refreshParams() {
        readParams();
        applyPaintParams();
        spriteGen++;               // 旧贴图整批作废（字号/配色/描边都可能变）
        // 改设置先清旧贴图再画新：旧外观贴图引用当场摘掉释放，
        // 不与新外观后台预画叠加超 16MB 预算；条目留着文字直画。
        dropAllSprites();
        aheadUntilSec = -1f;
        java.util.Arrays.fill(laneFreeAt, 0f);
        if (items.isEmpty() || pendingData) {
            // 数据还在后台装：只换参数作废旧贴图，不取消新数据，
            // 数据回来逐帧按新外观现画贴图
            invalidate();
            updateFrameLoop();
            return;
        }
        int gen = ++dataGen;
        cancelFuture(dataFuture);
        cancelFuture(aheadFuture);
        aheadSeq++;
        aheadRunning = false;
        Snapshot snap = snapshot();
        List<Item> old = new ArrayList<>(items);
        int snapLiveSeq = liveSeq;
        float nowSec = currentPosMs() / 1000f;
        dataFuture = PREP.submit(() -> {
            List<Item> built = new ArrayList<>(old.size());
            for (Item o : old) {
                Item it = new Item();
                it.timeSec = o.timeSec; it.text = o.text; it.index = o.index;
                it.mode = o.mode; it.origColor = o.origColor;
                built.add(it);
            }
            if (!prepareItems(built, snap, gen)) return;
            preRenderAhead(built, snap, nowSec, gen);
            post(() -> {
                if (gen != dataGen) return;
                // 重排期间新进的实时弹幕不能丢：把快照之后进来的补回去
                List<Item> arrivals = new ArrayList<>();
                if (liveActive) {
                    for (Item o : items) {
                        if (o.index >= snapLiveSeq && o.timeSec >= nowSec - duration) {
                            o.sprite = null; o.spriteGen = -1;
                            arrivals.add(o);
                        }
                    }
                }
                aheadUntilSec = nowSec + 15f;
                clearItems();
                items.addAll(built);
                items.addAll(arrivals);
                // 补回的实时固定条目占的轨道记账，免得新固定条目叠上去
                for (Item o : arrivals) {
                    if (o.mode == 5 && o.lane >= 0 && o.lane < 16)
                        topFixedFreeAt[o.lane] = Math.max(topFixedFreeAt[o.lane],
                                o.timeSec + FIXED_DURATION);
                    if (o.mode == 4 && o.lane >= 0 && o.lane < 16)
                        bottomFixedFreeAt[o.lane] = Math.max(
                                bottomFixedFreeAt[o.lane],
                                o.timeSec + FIXED_DURATION);
                }
                Collections.sort(items, (a, b) -> Float.compare(a.timeSec, b.timeSec));
                itemsHead = 0;
                registerSprites(built);
                invalidate();
                updateFrameLoop();
            });
        });
        invalidate();
        updateFrameLoop();
    }

    /** 预计算每条的测宽、颜色/渐变，并按时间排序供可见窗口二分。
     *  后台线程跑，用自己的 Paint，不碰主线程那支。 */
    private boolean prepareItems(List<Item> list, Snapshot snap, int gen) {
        Paint measure = new Paint(Paint.ANTI_ALIAS_FLAG);
        measure.setTypeface(snap.typeface);
        measure.setTextSize(snap.textSize);
        int n = 0;
        for (Item it : list) {
            if ((++n & 255) == 0 && gen != dataGen) return false;
            it.width = measure.measureText(it.text);
            it.color = it.origColor;
            it.gradientStops = null;
            it.shader = null;
            it.shaderW = -1f;
            // 原色模式保留源色；随机/渐变只换 recolors 判定要换的
            // （保留彩色开时彩色弹幕不换，照 A DanmuStyle.pick）
            if (snap.style != null && snap.style.recolors(it.origColor)) {
                if (snap.style.colorMode == DanmuStyle.COLOR_GRADIENT) {
                    it.gradientStops = snap.style.pickGradient(
                            DanmuStyle.seedOf(it.index, it.text));
                } else if (snap.style.colorMode == DanmuStyle.COLOR_RANDOM) {
                    Integer boxed = snap.style.boxedColor(
                            DanmuStyle.seedOf(it.index, it.text));
                    it.color = boxed != null ? boxed : it.origColor;
                }
            }
        }
        Collections.sort(list, (a, b) -> Float.compare(a.timeSec, b.timeSec));
        dropDuplicateSpam(list);
        // 测完宽再排轨道：按每条真实宽度算清尾时间找空轨道，
        // 旧版按序号轮转，忙轨道也硬塞、空轨道闲着，同轨叠字。
        assignLanes(list, snap);
        return gen == dataGen;
    }

    /** 密度控制：高峰同文刷屏 2 秒内最多留 2 条，其余丢——屏上少叠，
     *  绘制量直接砍，正常弹幕一条不动。 */
    private void dropDuplicateSpam(List<Item> list) {
        if (list.size() < 200) return;
        Map<String, float[]> seen = new HashMap<>();
        List<Item> kept = new ArrayList<>(list.size());
        for (Item it : list) {
            if (it.mode == 4 || it.mode == 5) { kept.add(it); continue; }
            float[] rec = seen.get(it.text);
            if (rec == null) {
                seen.put(it.text, new float[]{it.timeSec, 1});
                kept.add(it);
            } else if (it.timeSec - rec[0] > 2f) {
                rec[0] = it.timeSec; rec[1] = 1;
                kept.add(it);
            } else if (rec[1] < 2) {
                rec[1]++;
                kept.add(it);
            }
            // 2 秒内第 3 条起的同文丢弃
        }
        list.clear();
        list.addAll(kept);
    }

    /** 轨道分配（照手机端 FrameLanes 口径）：滚动弹幕只进真正放得下的
     *  轨道——前一条尾巴已完全进屏并留间距（尾部让开），且宽弹幕
     *  速度更快也不会在前一条离屏前追上它的尾巴（不追尾）；
     *  全忙 lane=-1 丢弃。旧版全忙时硬塞最早清尾的轨道又不延时，
     *  高峰同行叠字看不清。顶/底固定找空行，全占满同样丢弃。
     *  list 已按时间排序、已测宽。 */
    private void assignLanes(List<Item> list, Snapshot snap) {
        float[] prevStart = new float[snap.lanes];
        float[] prevWidth = new float[snap.lanes];
        boolean[] laneUsed = new boolean[snap.lanes];
        float[] topFreeAt = new float[snap.lanes];
        float[] bottomFreeAt = new float[snap.lanes];
        float gap = snap.textSize * 0.75f;
        float viewW = Math.max(1f, snap.viewWidth);
        for (Item it : list) {
            if (it.mode == 5 || it.mode == 4) {
                float[] freeAt = it.mode == 5 ? topFreeAt : bottomFreeAt;
                int lane = -1;
                for (int i = 0; i < snap.lanes; i++) {
                    if (freeAt[i] <= it.timeSec) { lane = i; break; }
                }
                it.lane = lane;
                if (lane >= 0) freeAt[lane] = it.timeSec + FIXED_DURATION;
            } else {
                float speed = (viewW + it.width) / snap.duration;
                int lane = -1;
                for (int i = 0; i < snap.lanes; i++) {
                    if (!laneUsed[i]) { lane = i; break; }
                    float prevSpeed = (viewW + prevWidth[i]) / snap.duration;
                    float elapsed = it.timeSec - prevStart[i];
                    if (elapsed < 0) continue;
                    // 尾部让开：前一条尾巴进屏并留出间距
                    if (prevSpeed * elapsed < prevWidth[i] + gap) continue;
                    // 不追尾：前一条完全离屏时，新弹幕头还没到它的尾巴
                    float prevExit = prevStart[i]
                            + (viewW + prevWidth[i]) / prevSpeed;
                    if ((prevExit - it.timeSec) * speed > viewW) continue;
                    lane = i;
                    break;
                }
                it.lane = lane;
                if (lane >= 0) {
                    laneUsed[lane] = true;
                    prevStart[lane] = it.timeSec;
                    prevWidth[lane] = it.width;
                }
            }
        }
    }

    // ---- 预画贴图 ----

    /** 把一条弹幕的描边+正文+渐变画成小图。后台/主线程都能跑（自带 Paint）。
     *  超长条目不贴图（图太宽吃内存），绘制时走文字直画兜底。 */
    private Bitmap renderSprite(Item it, Snapshot snap, Paint p) {
        float w = it.width;
        if (w <= 0 || w > 2048) return null;
        float pad = (float) Math.ceil(snap.outlineOff) + 2f;
        Paint.FontMetrics fm = p.getFontMetrics();
        int bw = (int) Math.ceil(w + pad * 2);
        int bh = (int) Math.ceil(fm.bottom - fm.top + pad * 2);
        if (bw <= 0 || bh <= 0 || (long) bw * bh > 2048L * 256) return null;
        Bitmap bmp;
        try {
            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        } catch (Throwable e) {
            return null;
        }
        Canvas c = new Canvas(bmp);
        float baseline = pad - fm.top;
        int alphaByte = Math.round(255 * snap.alpha);
        if (snap.outlineOff > 0f) {
            p.setShader(null);
            p.setColor(Color.BLACK);
            p.setAlpha(alphaByte);
            if (snap.strokeStyle == DanmuStyle.STROKE_SHADOW) {
                c.drawText(it.text, pad + snap.outlineOff,
                        baseline + snap.outlineOff, p);
            } else {
                c.drawText(it.text, pad + snap.outlineOff, baseline, p);
                c.drawText(it.text, pad - snap.outlineOff, baseline, p);
                c.drawText(it.text, pad, baseline + snap.outlineOff, p);
                c.drawText(it.text, pad, baseline - snap.outlineOff, p);
            }
        }
        if (it.gradientStops != null && it.gradientStops.length >= 2
                && snap.style != null) {
            boolean vertical = snap.style.gradientDirection
                    == DanmuStyle.GRADIENT_VERTICAL;
            p.setShader(vertical
                    ? new LinearGradient(0, baseline - snap.textSize, 0, baseline,
                            it.gradientStops, null, Shader.TileMode.CLAMP)
                    : new LinearGradient(pad, 0, pad + Math.max(w, 1f), 0,
                            it.gradientStops, null, Shader.TileMode.CLAMP));
            p.setColor(Color.WHITE);
        } else {
            p.setShader(null);
            p.setColor(it.color);
        }
        p.setAlpha(alphaByte);
        c.drawText(it.text, pad, baseline, p);
        p.setShader(null);
        // 画的过程中换集/改设置清了旧贴图：这张已是旧代次，
        // 不许再贴回条目与新贴图叠加，直接丢弃。
        if (snap.gen != spriteGen) return null;
        it.spritePad = pad;
        it.spriteBaseline = baseline;
        it.spriteBytes = bw * bh * 4;
        it.spriteGen = snap.gen;
        it.sprite = bmp;
        return bmp;
    }

    private Paint spritePaint(Snapshot snap) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(snap.typeface);
        p.setTextSize(snap.textSize);
        return p;
    }

    /** 后台提前把前方一段的贴图画好，逐帧只贴图。预算内画，超了停。 */
    private void preRenderAhead(List<Item> list, Snapshot snap, float nowSec,
                                int gen) {
        float from = nowSec - snap.duration;
        float to = nowSec + 15f;
        long budget = (long) (spriteBudget() * 0.75f);
        long used = 0;
        Paint p = spritePaint(snap);
        int made = 0;
        for (Item it : list) {
            // 换集/改外观后旧预画立刻停，不占后台队列堵新集
            if (gen != dataGen || snap.gen != spriteGen) return;
            if (it.lane < 0 || it.timeSec < from) continue;
            if (it.timeSec > to || made >= 160 || used >= budget) break;
            if (it.sprite != null && it.spriteGen == snap.gen) {
                used += it.spriteBytes;
                continue;
            }
            if (renderSprite(it, snap, p) != null) {
                used += it.spriteBytes;
                made++;
            }
        }
    }

    /** 播放推进时后台续画前方贴图（主线程只发任务，不画）。 */
    private void maybePreRenderAhead(float nowSec) {
        if (aheadRunning || items.isEmpty()) return;
        if (nowSec + 8f < aheadUntilSec) return;
        int gen = dataGen;
        Snapshot snap = snapshot();
        List<Item> copy = new ArrayList<>(items);
        cancelFuture(aheadFuture);
        int seq = ++aheadSeq;
        aheadRunning = true;
        aheadUntilSec = nowSec + 15f;
        aheadFuture = PREP.submit(() -> {
            preRenderAhead(copy, snap, nowSec, gen);
            post(() -> {
                if (seq == aheadSeq) aheadRunning = false;
                if (gen == dataGen) registerSprites(copy);
            });
        });
    }

    /** 把已画好的贴图登记进账，超预算丢最旧的（只丢引用，系统回收内存；
     *  不 recycle，免得正被 GPU 用的图被抽掉）。 */
    private void registerSprites(List<Item> list) {
        for (Item it : list) {
            if (it.sprite != null && it.spriteGen != spriteGen) {
                // 旧代次贴图（换集/改设置期间后台画的）当场摘掉
                // 释放，不挂在条目上与新贴图叠加占预算外内存。
                it.sprite = null;
                it.spriteRegistered = false;
                continue;
            }
            if (it.sprite != null && it.spriteGen == spriteGen
                    && !it.spriteRegistered) {
                it.spriteRegistered = true;
                spriteQueue.addLast(it);
                spriteBytesTotal += it.spriteBytes;
            }
        }
        evictSprites();
    }

    private void evictSprites() {
        int guard = 0;
        while (spriteBytesTotal > spriteBudget() && !spriteQueue.isEmpty()
                && guard++ < 512) {
            Item old = spriteQueue.pollFirst();
            if (old == null) break;
            if (old.sprite == null) continue;
            if (frameNo - old.spriteUsedFrame <= 3) {
                spriteQueue.addLast(old);   // 正画着的别丢，换下一张
                if (guard > spriteQueue.size()) break;
                continue;
            }
            spriteBytesTotal -= old.spriteBytes;
            old.spriteRegistered = false;
            old.sprite = null;
            old.spriteGen = -1;
        }
    }

    private boolean liveActive = false;
    private int liveSeq = 0;

    /** WS 实时弹幕已连接（还没收到条目也算有弹幕，开关不误报未配置）。 */
    public void setLiveActive(boolean on) {
        liveActive = on;
        updateFrameLoop();
    }

    public boolean isLiveActive() { return liveActive; }

    /** WS 实时弹幕逐条推入：时间戳=当前播放位置，立即从右往左滚。
     *  mode 4=底部/5=顶部固定（贴边行），其余滚动；colorRgb 为源给的颜色。 */
    public void addLiveDanmaku(String text, int mode, int colorRgb) {
        if (text == null) return;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return;
        float nowSec = currentPosMs() / 1000f;
        int lane;
        float startSec = nowSec;
        if (mode == 4 || mode == 5) {
            // 固定弹幕找空行：旧版全塞贴边一行，高峰叠成一团看不清；
            // 全占满就丢（和滚动轨道忙就丢一个口径）。
            float[] freeAt = mode == 5 ? topFixedFreeAt : bottomFixedFreeAt;
            lane = -1;
            for (int i = 0; i < lanes; i++) {
                if (freeAt[i] <= nowSec) { lane = i; break; }
            }
            if (lane < 0) return;
            freeAt[lane] = nowSec + FIXED_DURATION;
        } else {
            // 轨道预留（照原版 A）：找最早空闲的轨道；全忙且要等太久就丢弃，
            // 服务器成批推时屏上不会叠几百条。先用估宽判，省掉丢弃条目的测宽。
            int viewW = Math.max(getWidth(), 1);
            float estW = trimmed.length() * paint.getTextSize() * 0.62f;
            float entrySec = duration * estW / (viewW + estW);
            lane = 0;
            for (int i = 1; i < lanes; i++) {
                if (laneFreeAt[i] < laneFreeAt[lane]) lane = i;
            }
            if (laneFreeAt[lane] > nowSec + 0.35f) return; // 过密，丢
            startSec = Math.max(nowSec, laneFreeAt[lane]);
            laneFreeAt[lane] = startSec + entrySec + 0.12f;
        }
        Item it = new Item();
        it.timeSec = startSec;
        it.text = trimmed;
        it.index = liveSeq++;
        it.lane = lane;
        it.mode = mode;
        it.width = paint.measureText(it.text);
        it.origColor = 0xFF000000 | (colorRgb & 0xFFFFFF);
        it.color = it.origColor;
        if (style != null && style.recolors(it.origColor)) {
            if (style.colorMode == DanmuStyle.COLOR_GRADIENT) {
                it.gradientStops = style.pickGradient(
                        DanmuStyle.seedOf(it.index, it.text));
            } else if (style.colorMode == DanmuStyle.COLOR_RANDOM) {
                Integer boxed = style.boxedColor(
                        DanmuStyle.seedOf(it.index, it.text));
                it.color = boxed != null ? boxed : it.origColor;
            }
        }
        // 保持时间序（二分可见窗口靠它）：正常追加末尾，回退时插入
        int pos = items.size();
        while (pos > itemsHead && items.get(pos - 1).timeSec > it.timeSec) pos--;
        items.add(pos, it);
        // 实时流无限增长：头指针推进清旧条目，攒够 1024 条再整体压缩一次
        float cutoff = nowSec - duration - 5f;
        while (itemsHead < items.size()
                && items.get(itemsHead).timeSec < cutoff) itemsHead++;
        if (items.size() - itemsHead > 2000) {
            itemsHead = items.size() - 2000;
        }
        if (itemsHead >= 1024) {
            items.subList(0, itemsHead).clear();
            itemsHead = 0;
        }
        // 逐帧循环在跑时下一帧自然画到，不重复 invalidate 抢主线程
        if (!frameRunning) invalidate();
        updateFrameLoop();
    }

    public boolean hasData() {
        return liveActive || pendingData || items.size() > itemsHead;
    }
    public boolean isEnabled2() { return enabled; }

    public void setEnabled2(boolean on) {
        enabled = on;
        setVisibility(on ? VISIBLE : GONE);
        invalidate();
        updateFrameLoop();
    }

    public void setFrozen(boolean f) {
        frozen = f;
        updateFrameLoop();
    }

    /** 详情页 500ms 校准一次位置；帧间按倍速插值，暂停即停帧。
     *  校准不直接吸附：插值位置与播放器读数的差平滑逼近（每次补 1/4），
     *  播放中绝不回退——旧版直接吸附，差多少跳多少、每秒跳两次就是一卡一卡。
     *  只有大偏差（seek/换集/刚起播）才吸附。 */
    public void setPosition(long ms, boolean isPlaying, float speedFactor) {
        // 暂停且位置没变：不重画（详情暂停降拍后这里也不空转 invalidate）
        if (!isPlaying && !playing && ms == basePosMs && enabled) {
            playSpeed = speedFactor > 0 ? speedFactor : 1f;
            return;
        }
        long nowMs = SystemClock.uptimeMillis();
        if (isPlaying && playing && !frozen) {
            long predicted = basePosMs
                    + (long) ((nowMs - baseTimeMs) * playSpeed);
            long diff = ms - predicted;
            if (Math.abs(diff) <= 1200) {
                long corrected = predicted + diff / 4;
                if (corrected < predicted) corrected = predicted; // 不回退
                basePosMs = corrected;
                baseTimeMs = nowMs;
            } else {
                basePosMs = ms;
                baseTimeMs = nowMs;
            }
        } else {
            basePosMs = ms;
            baseTimeMs = nowMs;
        }
        playing = isPlaying;
        playSpeed = speedFactor > 0 ? speedFactor : 1f;
        if (!frozen && enabled && !frameRunning) invalidate();
        updateFrameLoop();
    }

    private boolean shouldAnimate() {
        if (!enabled || !playing || frozen || items.size() <= itemsHead
                || getVisibility() != VISIBLE || !isAttachedToWindow()) {
            return false;
        }
        // 全部条目都滚完就停逐帧空转；新条目进来（addLive/setPosition）会重启。
        // 第一条还没到时也先停，500ms 校准会再判、临近了自动重启。
        float nowSec = currentPosMs() / 1000f;
        float lastEnd = items.get(items.size() - 1).timeSec + duration;
        return nowSec <= lastEnd
                && nowSec + 0.6f >= items.get(itemsHead).timeSec;
    }

    private void postFrame() {
        if (frameRunning) return;
        frameRunning = true;
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    private void updateFrameLoop() {
        if (shouldAnimate()) postFrame();
        else if (frameRunning) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            frameRunning = false;
            lastFrameNanos = 0;
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateFrameLoop();
    }

    @Override protected void onDetachedFromWindow() {
        if (frameRunning) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            frameRunning = false;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        updateFrameLoop();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // 退后台窗口不可见：停逐帧循环，不在后台空转 invalidate
        if (visibility != VISIBLE && frameRunning) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            frameRunning = false;
        } else updateFrameLoop();
    }

    private long currentPosMs() {
        if (!playing || frozen) return basePosMs;
        long elapsed = SystemClock.uptimeMillis() - baseTimeMs;
        return basePosMs + (long) (elapsed * playSpeed);
    }

    /** 帧耗时记账：连续慢就降档保不顿，连续好就升回。 */
    private void accountFrame(float drawMs) {
        drawEmaMs = drawEmaMs == 0 ? drawMs : drawEmaMs * 0.85f + drawMs * 0.15f;
        if (drawEmaMs > 6f) slowFrames += 2;
        if (slowFrames >= 30 && degradeTier < 2) {
            degradeTier++;
            slowFrames = 0;
            goodFrames = 0;
        } else if (goodFrames >= 300 && degradeTier > (lite ? 1 : 0)
                && drawEmaMs < 3f) {
            degradeTier--;
            goodFrames = 0;
            slowFrames = 0;
        }
        if (slowFrames > 0 && goodFrames > 60) slowFrames = Math.max(0, slowFrames - 1);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!enabled || items.size() <= itemsHead) return;
        long drawStart = SystemClock.uptimeMillis();
        frameNo++;
        float now = currentPosMs() / 1000f;
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        // 小窗裁切修：行高按真实字高算，有效轨道数随窗高收，
        // 基线钳在窗内——旧版轨道步距按 lanes 硬分，小窗里
        // 首行字头/末行字脚被窗边切掉。
        Paint.FontMetrics fm = paint.getFontMetrics();
        float textH = Math.max(1f, fm.descent - fm.ascent);
        int effLanes = Math.max(1, Math.min(lanes, (int) (h / textH)));
        float laneH = Math.min(dp30, h / (float) (effLanes + 2));
        float stride = effLanes <= 1 ? 0f
                : Math.min(laneH + marginPx, (h - textH) / (effLanes - 1f));
        float baseSize = paint.getTextSize();
        int alphaByte = Math.round(255 * alpha);
        int cap = drawCap();
        // 现画贴图/文字直画都封顶：贴图没备好的条目这一帧先少画几条，
        // 后台马上补上，不为几条弹幕把一帧拖爆
        int makeBudget = degradeTier == 0 ? 8 : degradeTier == 1 ? 4 : 2;
        int textBudget = degradeTier == 0 ? 10 : 4;
        Snapshot snap = null;
        // 可见窗口：timeSec ∈ [now-duration, now]，二分起点只画这一段
        float from = now - duration;
        int lo = itemsHead, hi = items.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (items.get(mid).timeSec < from) lo = mid + 1;
            else hi = mid;
        }
        // 先数可见条数：超同屏上限时按条目序号哈希均匀抽稀，
        // 新旧同概率保留——旧版从旧到新画满上限就停，
        // 高峰时新弹幕永远画不出来（旧饿新）。
        int visible = 0;
        for (int i = lo; i < items.size(); i++) {
            Item it = items.get(i);
            float age = now - it.timeSec;
            if (age < 0) break;
            if (it.lane < 0) continue;
            boolean fixed = it.mode == 4 || it.mode == 5;
            if (age <= (fixed ? FIXED_DURATION : duration)) visible++;
        }
        float keepRatio = visible > cap ? (float) cap / visible : 1f;
        int drawn = 0;
        // 两遍：先画贴图现成的，再给没贴图的现画/直画——
        // 现画预算不被旧条目抢光，新条目也有机会上屏。
        for (int pass = 0; pass < 2 && drawn < cap; pass++) {
            for (int i = lo; i < items.size() && drawn < cap; i++) {
                Item it = items.get(i);
                float age = now - it.timeSec;
                if (age < 0) break;
                if (it.lane < 0) continue;
                boolean fixed = it.mode == 4 || it.mode == 5;
                if (age > (fixed ? FIXED_DURATION : duration)) continue;
                if (keepRatio < 1f) {
                    long hash = (it.index * 2654435761L) & 0xFFFFFFFFL;
                    if (hash / 4294967296.0 >= keepRatio) continue;
                }
                // 顶/底固定：水平居中停留（超宽贴左缘，至少开头看得全）；
                // 滚动：右进左出
                float x = fixed
                        ? Math.max(0f, Math.min((w - it.width) / 2f,
                                Math.max(0f, w - it.width)))
                        : w - (w + it.width) * (age / duration);
                if (x + it.width < 0 || x > w) continue;
                int lane = it.lane % effLanes;
                float y = it.mode == 4
                        ? h - fm.descent - stride * (effLanes - 1 - lane)
                        : -fm.ascent + stride * lane;
                if (h >= textH) y = Math.max(-fm.ascent,
                        Math.min(h - fm.descent, y));
                else y = h / 2f - (fm.ascent + fm.descent) / 2f;
                Bitmap bmp = it.sprite;
                if (bmp == null || it.spriteGen != spriteGen) bmp = null;
                if (pass == 0 && bmp == null) continue;
                // 贴图账已满预算就不再现画新贴图（文字直画兜底），
                // 峰值封在预算内，不先超支再靠帧末淘汰回收。
                if (bmp == null && makeBudget > 0 && it.width <= 2048
                        && spriteBytesTotal < spriteBudget()) {
                    if (snap == null) snap = snapshot();
                    bmp = renderSprite(it, snap, paint);
                    makeBudget--;
                    if (bmp != null) {
                        it.spriteRegistered = true;
                        spriteQueue.addLast(it);
                        spriteBytesTotal += it.spriteBytes;
                    }
                }
                if (bmp != null && !bmp.isRecycled()) {
                    it.spriteUsedFrame = frameNo;
                    canvas.drawBitmap(bmp, x - it.spritePad,
                            y - it.spriteBaseline, bitmapPaint);
                    drawn++;
                    continue;
                }
                // 贴图没备好/超长条目：文字直画兜底，封顶防一帧爆
                if (textBudget-- <= 0) continue;
                drawTextFallback(canvas, it, x, y, baseSize, alphaByte);
                drawn++;
            }
        }
        paint.setShader(null);
        paint.setTextSize(baseSize);
        if (spriteBytesTotal > spriteBudget()) evictSprites();
        maybePreRenderAhead(now);
        accountFrame(SystemClock.uptimeMillis() - drawStart);
    }

    /** 文字直画兜底（旧画法）：只给贴图没备好或超长的少数条目用。 */
    private void drawTextFallback(Canvas canvas, Item it, float x, float y,
                                  float baseSize, int alphaByte) {
        if (outlineOff > 0f) {
            paint.setShader(null);
            paint.setColor(Color.BLACK);
            paint.setAlpha(alphaByte);
            if (strokeStyle == DanmuStyle.STROKE_SHADOW) {
                canvas.drawText(it.text, x + outlineOff,
                        y + outlineOff, paint);
            } else {
                canvas.drawText(it.text, x + outlineOff, y, paint);
                canvas.drawText(it.text, x - outlineOff, y, paint);
                canvas.drawText(it.text, x, y + outlineOff, paint);
                canvas.drawText(it.text, x, y - outlineOff, paint);
            }
        }
        if (it.gradientStops != null && it.gradientStops.length >= 2
                && style != null) {
            paint.setShader(gradientFor(it, x, y, baseSize));
            paint.setColor(Color.WHITE);
        } else {
            paint.setShader(null);
            paint.setColor(it.color);
        }
        paint.setAlpha(alphaByte);
        canvas.drawText(it.text, x, y, paint);
    }

    /** 渐变 shader 按条缓存（原点建、矩阵平移），不每帧 new LinearGradient。 */
    private Shader gradientFor(Item it, float x, float y, float baseSize) {
        boolean vertical = style.gradientDirection == DanmuStyle.GRADIENT_VERTICAL;
        float needW = vertical ? 0f : Math.max(it.width, 1f);
        float needH = vertical ? baseSize : 0f;
        if (it.shader == null || it.shaderW != needW || it.shaderH != needH) {
            int[] stops = it.gradientStops;
            it.shader = vertical
                    ? new LinearGradient(0, -baseSize, 0, 0, stops, null,
                            Shader.TileMode.CLAMP)
                    : new LinearGradient(0, 0, needW, 0, stops, null,
                            Shader.TileMode.CLAMP);
            it.shaderW = needW;
            it.shaderH = needH;
        }
        shaderMatrix.setTranslate(x, vertical ? y : 0f);
        it.shader.setLocalMatrix(shaderMatrix);
        return it.shader;
    }
}
