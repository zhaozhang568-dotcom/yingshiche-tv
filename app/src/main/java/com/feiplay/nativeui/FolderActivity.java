package com.feiplay.nativeui;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.viewmodel.SourceViewModel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 文件夹/分类条目二级浏览（照原版 A FolderBrowseViewModel）：
 * 按条目自己的站源 + id 走 categoryContent（SourceViewModel.getList(sourceKey,id,page)）。
 * 每一层都是一个真新页（新 FolderActivity 实例），不再在本页原地换列表
 * （Koh 真机：点游戏等分类只在当前界面变、没进子界面）；返回 finish 回
 * 上一页，上一页实例没被销毁，列表/滚动原样，onResume 按编号回原焦点。
 * 普通条目进详情。首页与搜索共用。
 */
public class FolderActivity extends TvActivity {
    private static final int COLUMNS = 6;

    private static class Level {
        String sourceKey, categoryId, title;
        List<Movie.Video> items = new ArrayList<>();
        int page = 1, pageCount = 1;
        Level(String s, String id, String t) { sourceKey = s; categoryId = id; title = t; }
    }

    private final ArrayDeque<Level> stack = new ArrayDeque<>();
    private TextView titleTv, statusTv;
    private RecyclerView grid;
    private Adapter adapter;
    private boolean loading = false;
    private int generation = 0;
    // ViewModel 只建一次：旧版每页新建 VM+observeForever，观察者越积越多，
    // 旧页结果还会串进新页。单 VM 后靠代次+站源身份校验丢旧结果。
    private SourceViewModel vm;
    // 观察者存字段：旧版 observeForever(this::onListResult) 方法引用
    // 每次新对象、销毁不摘，页面关了观察者还挂在 VM 上收结果（21）
    private final androidx.lifecycle.Observer<AbsXml> listObserver =
            this::onListResult;
    private long lastPageFailMs = 0; // 翻页失败节流，防滚动回调疯狂重试
    private int lastPos = -1;
    private String lastKey = "";

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        buildUi();
        String sourceKey = getIntent().getStringExtra("sourceKey");
        String id = getIntent().getStringExtra("vodId");
        String name = getIntent().getStringExtra("name");
        if (TextUtils.isEmpty(sourceKey) || TextUtils.isEmpty(id)) {
            statusTv.setText("这个分类打不开：站源或编号为空");
            return;
        }
        stack.addLast(new Level(sourceKey, id, TextUtils.isEmpty(name) ? "分类" : name));
        loadPage(1, true);
    }

    @Override protected void onResume() {
        super.onResume();
        // 从详情/下一层分类页回来回原海报：先按站源+编号找，找不到退原下标
        if (adapter == null || adapter.getItemCount() == 0 || lastPos < 0) return;
        int pos = Math.min(lastPos, adapter.getItemCount() - 1);
        if (!lastKey.isEmpty()) {
            for (int i = 0; i < adapter.getItemCount(); i++) {
                if (lastKey.equals(keyOf(adapter.item(i)))) { pos = i; break; }
            }
        }
        int target = pos;
        final long keyAtResume = keySeq;
        grid.post(() -> {
            // 30：回前台这帧用户已按键就不延迟抢回旧海报
            if (keySeq != keyAtResume) return;
            View cur = getCurrentFocus();
            if (cur != null && cur.isShown() && cur.isFocusable()
                    && cur != grid && !isDescendant(grid, cur)) return;
            Ui.focusGridItem(grid, target);
        });
    }

    private String keyOf(Movie.Video v) {
        Level cur = stack.peekLast();
        String sk = TextUtils.isEmpty(v.sourceKey) && cur != null ? cur.sourceKey : v.sourceKey;
        return sk + "|" + v.id;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, Ui.EDGE_DP);
        root.setPadding(pad, Ui.dp(this, 18), pad, Ui.dp(this, 14));
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(Ui.wordmark(this));
        titleTv = Ui.text(this, "", 22, Ui.TEXT);
        titleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 24);
        header.addView(titleTv, tlp);
        root.addView(header);
        statusTv = Ui.text(this, "", 14, Ui.MUTED);
        statusTv.setSingleLine(true);
        // 状态行定高占位：「已到底/加载中」出现消失不顶海报墙上下跳
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusTv.setMinHeight(Ui.dp(this, 20)); // 48：定高改最小高，字体放大不裁
        slp.topMargin = Ui.dp(this, 8);
        root.addView(statusTv, slp);
        grid = new RecyclerView(this);
        grid.setLayoutManager(new GridLayoutManager(this, COLUMNS));
        Ui.tune(grid);
        grid.setHasFixedSize(true);
        adapter = new Adapter();
        grid.setAdapter(adapter);
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                GridLayoutManager lm = (GridLayoutManager) rv.getLayoutManager();
                if (lm != null && lm.findLastVisibleItemPosition() >= adapter.getItemCount() - COLUMNS * 2) {
                    loadNext();
                }
            }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        glp.topMargin = Ui.dp(this, 10);
        // 网格左右外扩卡边距，海报图边缘与胶囊右缘同在 EDGE_DP 线
        glp.leftMargin = -Ui.dp(this, Ui.CARD_MARGIN_DP);
        glp.rightMargin = -Ui.dp(this, Ui.CARD_MARGIN_DP);
        root.addView(grid, glp);
        setContentView(root);
    }

    private void loadNext() {
        Level cur = stack.peekLast();
        // 翻页刚失败 3 秒内不重试（滚动回调连触发），过后可再试，
        // 不再一次瞬时失败就永久封死翻页（21）
        if (System.currentTimeMillis() - lastPageFailMs < 3000) return;
        if (cur != null && !loading && cur.page < cur.pageCount) loadPage(cur.page + 1, false);
    }

    private void loadPage(int targetPage, boolean replace) {
        Level cur = stack.peekLast();
        if (cur == null || (loading && !replace)) return;
        if (vm == null) {
            vm = new SourceViewModel();
            vm.listResult.observeForever(listObserver);
        }
        if (loading) vm.cancelList(cur.sourceKey); // 刷新顶掉在飞的旧页请求
        loading = true;
        final int gen = ++generation;
        pendingGen = gen;
        pendingSourceKey = cur.sourceKey;
        pendingCategoryId = cur.categoryId;
        pendingPage = targetPage;
        pendingReplace = replace;
        titleTv.setText(cur.title);
        if (replace) statusTv.setText("正在加载「" + cur.title + "」…");
        vm.getList(cur.sourceKey, cur.categoryId, targetPage, null);
    }

    private int pendingGen = 0, pendingPage = 1;
    private String pendingSourceKey = "", pendingCategoryId = "";
    private boolean pendingReplace = true;

    private void onListResult(AbsXml data) {
        {
            final int gen = pendingGen;
            final int targetPage = pendingPage;
            final boolean replace = pendingReplace;
            if (gen != generation || isFinishing() || isDestroyed()) return;
            // 身份校验：结果站源必须与发出请求时一致，旧结果不串新分类。
            // 21：旧版不一致直接 return 但 loading 不复位，之后翻页/
            // 加载永久失效。迟到旧结果丢弃的同时解除 loading，
            // 当前分类可重新触发加载（去重防重复追加）。
            if (data != null && data.sourceKey != null && !data.sourceKey.isEmpty()
                    && !data.sourceKey.equals(pendingSourceKey)) {
                loading = false;
                return;
            }
            loading = false;
            Level level = stack.peekLast();
            if (level == null || !pendingCategoryId.equals(level.categoryId)
                    || !pendingSourceKey.equals(level.sourceKey)) return;
            if (data == null || data.movie == null || data.movie.videoList == null) {
                if (replace) statusTv.setText("「" + level.title + "」加载失败或为空，返回换一个试试");
                else {
                    // 21：翻页瞬时失败不把 pageCount 封死到当前页，
                    // 只记失败时刻节流，滚动到底可重试下一页
                    lastPageFailMs = System.currentTimeMillis();
                    statusTv.setText("下一页加载失败，继续下滑重试");
                }
                return;
            }
            List<Movie.Video> incoming = data.movie.videoList;
            level.page = Math.max(1, data.movie.page > 0 ? data.movie.page : targetPage);
            level.pageCount = data.movie.pagecount > level.page ? data.movie.pagecount
                    : (incoming.isEmpty() ? level.page : level.page + 1);
            if (replace) {
                level.items = new ArrayList<>(incoming);
                adapter.setItems(level.items);
                if (!level.items.isEmpty()) grid.post(() -> Ui.focusGridItem(grid, 0));
            } else if (incoming.isEmpty()) {
                level.pageCount = level.page;
            } else {
                Set<String> have = new HashSet<>();
                for (Movie.Video v : level.items) have.add(keyOf(v));
                List<Movie.Video> fresh = new ArrayList<>();
                for (Movie.Video v : incoming) if (have.add(keyOf(v))) fresh.add(v);
                if (fresh.isEmpty()) level.pageCount = level.page;
                else {
                    level.items.addAll(fresh);
                    adapter.appendItems(fresh);
                }
            }
            statusTv.setText(level.items.isEmpty() ? "这个分类还没有内容"
                    : (level.page >= level.pageCount ? "已到底，共 " + level.items.size() + " 条" : ""));
        }
    }

    @Override protected void onDestroy() {
        generation++;
        Level cur = stack.peekLast();
        if (vm != null) {
            // 21：摘观察者，关页后旧结果不再回调本页
            try { vm.listResult.removeObserver(listObserver); }
            catch (Throwable ignored) {}
            if (cur != null) vm.cancelList(cur.sourceKey);
        }
        Ui.releaseGridPark(grid); // 23：停靠封锁不残留
        super.onDestroy();
    }

    private void openItem(Movie.Video v, int pos) {
        Level cur = stack.peekLast();
        if (cur == null) return;
        lastPos = pos;
        lastKey = keyOf(v);
        String sk0 = TextUtils.isEmpty(v.sourceKey) ? cur.sourceKey : v.sourceKey;
        // 豆瓣荐片 folder 伪条目先于下钻：进详情搜索播放全站搜
        if (!Ui.isActionItem(v, sk0)
                && Ui.isDoubanRecommendItem(v, sk0, cur.title)) {
            startActivity(Ui.detailIntent(this, sk0, v.id, v.name, v.pic,
                    cur.title, true));
            return;
        }
        if (Ui.isFolder(v)) {
            if (TextUtils.isEmpty(v.id) || v.id.equals(cur.categoryId)) return;
            // 真进新页：新开一层 FolderActivity，不在本页原地换列表；
            // 返回 finish 回本页，本页列表与原焦点（lastKey/lastPos）都在。
            String sk = TextUtils.isEmpty(v.sourceKey) ? cur.sourceKey : v.sourceKey;
            Intent fit = new Intent(this, FolderActivity.class);
            fit.putExtra("sourceKey", sk);
            fit.putExtra("vodId", v.id);
            fit.putExtra("name", v.name);
            startActivity(fit);
            return;
        }
        String sk = TextUtils.isEmpty(v.sourceKey) ? cur.sourceKey : v.sourceKey;
        if (Ui.isActionItem(v, sk)) {
            Ui.handleAction(this, v, sk, () -> loadPage(1, true), grid);
            return;
        }
        startActivity(Ui.detailIntent(this,
                TextUtils.isEmpty(v.sourceKey) ? cur.sourceKey : v.sourceKey,
                v.id, v.name, v.pic));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        noteUserKey(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                // 每层是独立新页：返回直接 finish，上一页（首页/搜索/上一层
                // 分类）实例还在，onResume 按编号把焦点还给原条目。
                finish();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                View cur = getCurrentFocus();
                if (cur != null && isDescendant(grid, cur)) {
                    View child = childOf(grid, cur);
                    int pos = child == null ? -1 : grid.getChildAdapterPosition(child);
                    if (Ui.moveGridFocus(grid, COLUMNS, adapter.getItemCount(), pos, code,
                            null, null, this::loadNext)) return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private View childOf(View parent, View child) {
        View v = child;
        while (v != null && v.getParent() != parent) {
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return v;
    }

    private boolean isDescendant(View parent, View child) {
        View v = child;
        while (v != null) {
            if (v == parent) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private int posterWidth() {
        int screen = Ui.realMetrics(this).widthPixels;
        return (screen - Ui.dp(this, Ui.EDGE_DP * 2 - Ui.CARD_MARGIN_DP * 2)) / COLUMNS
                - Ui.dp(this, Ui.CARD_MARGIN_DP * 2);
    }
    private int posterHeight() { return (int) (posterWidth() * 1.42f); }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {
        private final List<Movie.Video> items = new ArrayList<>();
        void setItems(List<Movie.Video> list) {
            // 焦点在海报墙里整表替换：先停靠到列表本身，
            // 焦点格被回收时系统不甩到别处闪一帧，换完落首格/原格。
            View cur = getCurrentFocus();
            boolean park = cur != null && cur != grid && isDescendant(grid, cur);
            if (park) Ui.parkGridFocus(grid);
            items.clear();
            if (list != null) items.addAll(list);
            notifyDataSetChanged();
            if (park) {
                final long keyAtPark = keySeq;
                grid.post(() -> {
                    // 23/30：焦点已被用户移走/已按键就放弃落焦，
                    // 但必须解除停靠封锁，旧版直接 return 让
                    // FOCUS_BLOCK_DESCENDANTS 残留、海报墙再也进不去
                    if (getCurrentFocus() != grid || keySeq != keyAtPark) {
                        Ui.releaseGridPark(grid);
                        return;
                    }
                    if (getItemCount() > 0) Ui.focusGridItem(grid,
                            Math.min(Math.max(lastPos, 0), getItemCount() - 1));
                    else Ui.releaseGridPark(grid); // 空表停原地不甩
                });
            }
        }
        void appendItems(List<Movie.Video> list) {
            int start = items.size();
            items.addAll(list);
            notifyItemRangeInserted(start, list.size());
        }
        Movie.Video item(int i) { return items.get(i); }

        class Holder extends RecyclerView.ViewHolder {
            ImageView img; TextView title; TextView note;
            Holder(View root, ImageView i, TextView t, TextView n) {
                super(root); img = i; title = t; note = n;
            }
        }

        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout card = new LinearLayout(FolderActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setFocusable(true);
            card.setFocusableInTouchMode(true);
            card.setElevation(0);
            int m = Ui.dp(FolderActivity.this, 6);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(m, m, m, m);
            card.setLayoutParams(lp);
            FrameLayout frame = new FrameLayout(FolderActivity.this);
            // 海报图方角不戳圆角框：整框按焦点框外圆角裁切
            frame.setClipToOutline(true);
            frame.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(),
                            Ui.dp(FolderActivity.this, Ui.cornerDp(10)));
                }
            });
            frame.setDuplicateParentStateEnabled(true);
            ImageView img = new ImageView(FolderActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.PANEL);
            frame.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, posterHeight()));
            View ring = new View(FolderActivity.this);
            ring.setBackground(Ui.posterFrame(FolderActivity.this));
            ring.setDuplicateParentStateEnabled(true);
            frame.addView(ring, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, posterHeight()));
            card.addView(frame);
            TextView title = Ui.text(FolderActivity.this, "", 14, Ui.TEXT);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(title);
            TextView note = Ui.text(FolderActivity.this, "", 12, Ui.MUTED);
            note.setSingleLine(true);
            note.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(note);
            return new Holder(card, img, title, note);
        }

        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            Movie.Video v = items.get(pos);
            h.title.setText(v.name == null ? "" : v.name);
            h.note.setText(v.note == null ? "" : Ui.stripTags(v.note));
            Ui.loadPoster(FolderActivity.this, h.img, v.pic,
                    posterWidth(), posterHeight());
            h.itemView.setOnClickListener(view -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0 && p < items.size()) openItem(items.get(p), p);
            });
            h.itemView.setOnLongClickListener(view -> {
                // 事件时按绑定位置重取：旧版用捕获的 pos/v，列表追加/刷新后串位；
                // 绑定位置失效时按捕获条目身份重找一次，找不到不动作。
                int p = h.getBindingAdapterPosition();
                if (p < 0 || p >= items.size()) {
                    p = -1;
                    for (int i = 0; i < items.size(); i++) {
                        if (keyOf(items.get(i)).equals(keyOf(v))) { p = i; break; }
                    }
                    if (p < 0) return false;
                }
                Movie.Video cur = items.get(p);
                if (Ui.isFolder(cur) || TextUtils.isEmpty(cur.name)) return false;
                lastPos = p;
                lastKey = keyOf(cur);
                Intent it = new Intent(FolderActivity.this, SearchActivity.class);
                it.putExtra("keyword", cur.name);
                startActivity(it);
                return true;
            });
        }
        @Override public int getItemCount() { return items.size(); }
    }
}
