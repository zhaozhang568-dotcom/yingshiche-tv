package com.github.tvbox.osc.glide;

import android.content.Context;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.GlideBuilder;
import com.bumptech.glide.Registry;
import com.bumptech.glide.annotation.GlideModule;
import com.bumptech.glide.load.engine.bitmap_recycle.LruBitmapPool;
import com.bumptech.glide.load.engine.cache.InternalCacheDiskCacheFactory;
import com.bumptech.glide.load.engine.cache.LruResourceCache;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.module.AppGlideModule;

import java.io.InputStream;

@GlideModule
public class OkHttpAppGlideModule extends AppGlideModule {
    // 内存封顶：旧版没设上限，Glide 按 1920x1080 屏面默认算内存缓存+
    // 位图池几十 MB，叠直连图缓存和海报墙可见图，192MB 堆的盒子
    // 在星河直播封面墙直接爆满（191/192MB 崩）。电视海报尺寸固定，
    // 内存缓存 16MB、位图池 16MB、磁盘缓存 80MB 足够滚动复用。
    @Override
    public void applyOptions(@NonNull Context context,
                             @NonNull GlideBuilder builder) {
        // 32 位轻量档：内存缓存/位图池再减半（64 位进程不变）
        long mem = android.os.Process.is64Bit() ? 16L : 8L;
        builder.setMemoryCache(new LruResourceCache(mem * 1024 * 1024));
        builder.setBitmapPool(new LruBitmapPool(mem * 1024 * 1024));
        builder.setDiskCache(new InternalCacheDiskCacheFactory(
                context, 80L * 1024 * 1024));
    }

    @Override
    public void registerComponents(@NonNull Context context, @NonNull Glide glide, @NonNull Registry registry) {
        registry.replace(GlideUrl.class, InputStream.class, new OkHttpUrlLoader.Factory(com.github.catvod.net.OkHttp.client()));
    }

    @Override
    public boolean isManifestParsingEnabled() {
        return false;
    }
}
