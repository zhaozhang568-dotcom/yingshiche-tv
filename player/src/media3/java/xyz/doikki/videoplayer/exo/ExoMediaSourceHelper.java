package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.os.Bundle;
import android.net.Uri;
import android.text.TextUtils;

import androidx.media3.common.C;
import androidx.media3.common.FileTypes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Format;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.source.iso.IsoMediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.text.SubtitleExtractor;
import androidx.media3.extractor.text.pgs.PgsParser;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.rtmp.RtmpDataSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import okhttp3.OkHttpClient;

import xyz.doikki.videoplayer.player.PlaybackEventLog;

public final class ExoMediaSourceHelper {
    public static final String HEADER_FORMAT = "TVBox-Format";
    private static final int TYPE_UNKNOWN = -1;
    static final int TYPE_ISO = 100;
    private static final long ISO_DESCRIPTOR_OFFSET = 16L * 2048L;
    private static final int ISO_DESCRIPTOR_PROBE_LENGTH = 3 * 2048;

    private static volatile ExoMediaSourceHelper sInstance;

    private final Context mAppContext;
    private Cache mCache;
    private OkHttpClient mClient;

    private ExoMediaSourceHelper(Context context) {
        mAppContext = context.getApplicationContext();
        cleanLegacyTrailerCache(mAppContext);
    }

    // 详情预告片功能已删：旧版预告媒体缓存一次性清掉（后台删，不挡播放）。
    private static volatile boolean legacyTrailerCleaned;

    private static void cleanLegacyTrailerCache(Context context) {
        if (legacyTrailerCleaned) return;
        legacyTrailerCleaned = true;
        Thread thread = new Thread(() -> {
            try {
                File dir = new File(context.getNoBackupFilesDir(), "kp_cache/imdb_trailer_media");
                deleteRecursively(dir);
                File parent = dir.getParentFile();
                if (parent != null) parent.delete(); // kp_cache 空了才删得掉
            } catch (Throwable ignored) {
            }
        }, "legacy-trailer-clean");
        thread.setDaemon(true);
        thread.start();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    public static ExoMediaSourceHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ExoMediaSourceHelper.class) {
                if (sInstance == null) {
                    sInstance = new ExoMediaSourceHelper(context);
                }
            }
        }
        return sInstance;
    }

    public synchronized void setOkClient(OkHttpClient client) {
        mClient = client;
    }

    public MediaSource getMediaSource(String uri) {
        return getMediaSource(uri, null, false);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false);
    }

    public MediaSource getMediaSource(String uri, boolean isCache) {
        return getMediaSource(uri, null, isCache);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache) {
        return getMediaSource(uri, headers, isCache, inferContentType(uri, headers));
    }

    /** 供 L3 无缝衔播入队构建 MediaSource：自动接管预缓存键、mediaId 标识与外挂 PGS 字幕。 */
    public MediaSource getPreloadedMediaSource(
            String uri,
            Map<String, String> headers,
            @androidx.annotation.Nullable String preloadKey,
            @androidx.annotation.Nullable String mediaId,
            @androidx.annotation.Nullable String externalPgsUri) {
        Map<String, String> merged = headers == null ? new HashMap<>() : new HashMap<>(headers);
        if (preloadKey != null && !preloadKey.isEmpty()) {
            merged.put(NextEpisodeMediaCache.HEADER_CACHE_KEY, preloadKey);
        }
        MediaSource video = buildMediaSource(uri, merged, false, inferContentType(uri, merged), mediaId, 0);
        if (externalPgsUri != null && !externalPgsUri.trim().isEmpty()) {
            video = withPgsSubtitle(video, externalPgsUri.trim(), merged);
        }
        return video;
    }

    /**
     * 带外挂字幕的统一入口：与无字幕走同一条 OkHttp 数据源链，
     * 字幕侧载进 MediaItem，不再换 DefaultHttpDataSource 两条路。
     */
    public MediaSource getMediaSource(String uri, Map<String, String> headers,
            List<MediaItem.SubtitleConfiguration> subtitles) {
        return buildMediaSource(uri, headers, false,
                inferContentType(uri, headers), null, 0, subtitles);
    }

    public MediaSource getHlsMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false, C.TYPE_HLS);
    }

    private MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache, int contentType) {
        return buildMediaSource(uri, headers, isCache, contentType, null, 0);
    }

    MediaSource getPlaybackSource(String uri, Map<String, String> headers, int outputPolicy) {
        return buildMediaSource(uri, headers, false, inferContentType(uri, headers), null, outputPolicy);
    }

    private MediaSource buildMediaSource(
            String uri,
            Map<String, String> headers,
            boolean isCache,
            int contentType,
            @androidx.annotation.Nullable String mediaId, int outputPolicy) {
        return buildMediaSource(uri, headers, isCache, contentType,
                mediaId, outputPolicy, null);
    }

    private MediaSource buildMediaSource(
            String uri,
            Map<String, String> headers,
            boolean isCache,
            int contentType,
            @androidx.annotation.Nullable String mediaId, int outputPolicy,
            @androidx.annotation.Nullable
            List<MediaItem.SubtitleConfiguration> subtitles) {
        Uri contentUri = Uri.parse(uri);
        if ("rtmp".equals(contentUri.getScheme())) {
            return new ProgressiveMediaSource.Factory(new RtmpDataSource.Factory())
                    .createMediaSource(buildMediaItem(contentUri, mediaId, null, null, headers, subtitles));
        } else if ("rtsp".equals(contentUri.getScheme())) {
            return new RtspMediaSource.Factory().createMediaSource(buildMediaItem(contentUri, mediaId, null, null, headers, subtitles));
        }
        String preloadKey = preloadKeyHint(headers);
        boolean usePreloadCache = !isCache && contentType != TYPE_ISO
                && preloadKey != null && !preloadKey.isEmpty()
                && NextEpisodeMediaCache.get(mAppContext).hasCachedData(preloadKey);
        boolean useGenericDiskCache = shouldUseGenericDiskCache(isCache, contentType, contentUri);
        if (contentType == TYPE_ISO && isRemoteHttpUri(contentUri)) {
            PlaybackEventLog.log("远程 ISO 原盘：绕过通用磁盘缓存，使用直连数据源");
        }
        DataSource.Factory factory;
        if (usePreloadCache) {
            factory = NextEpisodeMediaCache.get(mAppContext)
                    .readOnlyCacheFactory(preloadKey, getDataSourceFactory(headers));
        } else if (useGenericDiskCache) {
            factory = getCacheDataSourceFactory(headers);
        } else {
            factory = getDataSourceFactory(headers);
        }
        String progressiveCacheKey = (usePreloadCache && contentType == C.TYPE_OTHER) ? preloadKey : null;
        MediaSource source;
        switch (contentType) {
            case TYPE_ISO:
                source = new IsoMediaSource.Factory(factory).createMediaSource(
                        buildMediaItem(contentUri, mediaId, MimeTypes.VIDEO_ISO, null, headers, subtitles).buildUpon()
                                .setTag(new DiscDolbyVision(mAppContext, outputPolicy)).build());
                break;
            case C.TYPE_DASH:
                source = new DashMediaSource.Factory(factory)
                        .createMediaSource(buildMediaItem(contentUri, mediaId, null, null, headers, subtitles));
                break;
            case C.TYPE_HLS:
                source = new HlsMediaSource.Factory(factory)
                        .setLoadErrorHandlingPolicy(new HlsErrorHandlingPolicy())  // 设置自定义错误处理策略，跳过坏的切片
                        .createMediaSource(buildMediaItem(contentUri, mediaId, null, null, headers, subtitles));
                break;
            default:
            case C.TYPE_OTHER:
                source = new ProgressiveMediaSource.Factory(factory)
                        .createMediaSource(buildMediaItem(contentUri, mediaId, null, progressiveCacheKey, headers, subtitles));
                break;
        }
        return usePreloadCache
                ? NextEpisodeMediaCache.get(mAppContext).wrapMediaSource(preloadKey, source)
                : source;
    }

    /**
     * MediaItem 绑 headers：RequestMetadata extras 带整份请求头拷贝，
     * 预载/缓存/切集/手动切内核时 headers 随 MediaItem 走不丢；
     * 缓存键按 uri+headers 哈希隔离（同地址不同 headers 不串缓存，
     * 不同地址不撞键）；外挂字幕侧载进 MediaItem。
     * HLS/DASH 在这里直喂 EXO，永不改道本地/多线程代理。
     */
    private static MediaItem buildMediaItem(
            Uri uri,
            @androidx.annotation.Nullable String mediaId,
            @androidx.annotation.Nullable String mimeType,
            @androidx.annotation.Nullable String customCacheKey,
            @androidx.annotation.Nullable Map<String, String> headers,
            @androidx.annotation.Nullable
            List<MediaItem.SubtitleConfiguration> subtitles) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(uri);
        if (mediaId != null && !mediaId.isEmpty()) builder.setMediaId(mediaId);
        if (mimeType != null && !mimeType.isEmpty()) builder.setMimeType(mimeType);
        String cacheKey = customCacheKey;
        if ((cacheKey == null || cacheKey.isEmpty())
                && headers != null && !headers.isEmpty()) {
            cacheKey = "hdr:" + headersHash(uri.toString(), headers);
        }
        if (cacheKey != null && !cacheKey.isEmpty())
            builder.setCustomCacheKey(cacheKey);
        if (headers != null && !headers.isEmpty()) {
            Bundle extras = new Bundle();
            extras.putSerializable("headers", new HashMap<>(headers));
            builder.setRequestMetadata(new MediaItem.RequestMetadata.Builder()
                    .setExtras(extras).build());
        }
        if (subtitles != null && !subtitles.isEmpty())
            builder.setSubtitleConfigurations(subtitles);
        return builder.build();
    }

    private static String headersHash(String uri, Map<String, String> headers) {
        try {
            StringBuilder sb = new StringBuilder(uri);
            for (Map.Entry<String, String> e
                    : new TreeMap<>(headers).entrySet()) {
                if (HEADER_FORMAT.equalsIgnoreCase(e.getKey())
                        || NextEpisodeMediaCache.HEADER_CACHE_KEY
                                .equalsIgnoreCase(e.getKey())) continue;
                sb.append('\0').append(e.getKey()).append('=').append(e.getValue());
            }
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Throwable e) {
            return String.valueOf((uri + headers).hashCode());
        }
    }

    @androidx.annotation.Nullable
    private static String preloadKeyHint(Map<String, String> headers) {
        if (headers != null) for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (NextEpisodeMediaCache.HEADER_CACHE_KEY.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    int inferContentType(String fileName, Map<String, String> headers) {
        int formatType = inferFormatContentType(headers);
        if (formatType != TYPE_UNKNOWN) {
            return formatType;
        }
        fileName = fileName.toLowerCase(Locale.ROOT);
        String path = Uri.parse(fileName).getPath();
        if (path != null && path.endsWith(".iso")) return TYPE_ISO;
        // A live directory is not a protocol. In particular, Douyu serves FLV under /live/.
        // Known container extensions take precedence over incidental query-string text.
        if (isProgressiveUri(fileName)) return C.TYPE_OTHER;
        // 有的爬虫把整份清单塞进 data: URL，只能按 mime 判
        if (fileName.startsWith("data:")) {
            return inferDataUriType(fileName);
        }
        if (fileName.contains(".mpd") || fileName.contains("type=mpd") || fileName.contains("type=dash") || fileName.contains("format=mpd") || fileName.contains("format=dash")) {
            return C.TYPE_DASH;
        } else if (isHlsUri(fileName)) {
            return C.TYPE_HLS;
        } else {
            return C.TYPE_OTHER;
        }
    }

    /**
     * Some Node spider download endpoints hide the original ISO filename behind an opaque token
     * and expose only a loopback {@code /.bin} URL. Probe just the ISO volume descriptors for
     * those endpoints before handing the source to Media3's normal progressive extractors.
     */
    public boolean shouldProbeForIso(String value, Map<String, String> headers) {
        if (inferFormatContentType(headers) != TYPE_UNKNOWN) return false;
        Uri uri = Uri.parse(value);
        return isOpaqueNodeDownloadUri(uri);
    }

    /** Reads only the ISO volume descriptor sectors; no whole-file download or main-thread I/O. */
    public boolean isIsoDiscImage(String value, Map<String, String> headers) {
        DataSource source = getDataSourceFactory(headers).createDataSource();
        try {
            source.open(new DataSpec.Builder()
                    .setUri(Uri.parse(value))
                    .setPosition(ISO_DESCRIPTOR_OFFSET)
                    .setLength(ISO_DESCRIPTOR_PROBE_LENGTH)
                    .build());
            byte[] descriptors = new byte[ISO_DESCRIPTOR_PROBE_LENGTH];
            int total = 0;
            while (total < descriptors.length) {
                int count = source.read(descriptors, total, descriptors.length - total);
                if (count == C.RESULT_END_OF_INPUT) break;
                total += count;
            }
            return isIsoVolumeDescriptor(descriptors, total);
        } catch (IOException error) {
            android.util.Log.i("Tvbox-runtime", "echo-exo ISO signature probe failed: " + error.getClass().getSimpleName());
            return false;
        } finally {
            try {
                source.close();
            } catch (IOException ignored) {
                // The bounded signature probe is best-effort; closing must not block fallback.
            }
        }
    }

    /** Package-independent signature check for ISO-9660 and UDF volume descriptor sequences. */
    public static boolean isIsoVolumeDescriptor(byte[] data, int length) {
        if (data == null || length < 2 * 2048) return false;
        if (hasDescriptorId(data, length, 1, "CD001")) return true;
        // UDF volume recognition sequence: BEA01, NSR02/NSR03, TEA01.
        return hasDescriptorId(data, length, 1, "BEA01")
                && (hasDescriptorId(data, length, 2049, "NSR02")
                    || hasDescriptorId(data, length, 2049, "NSR03"));
    }

    private static boolean hasDescriptorId(byte[] data, int length, int offset, String id) {
        if (offset < 0 || offset + id.length() > length) return false;
        for (int i = 0; i < id.length(); i++) {
            if (data[offset + i] != (byte) id.charAt(i)) return false;
        }
        return true;
    }

    static boolean isRemoteHttpUri(Uri uri) {
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    /**
     * Remote ISO disk images use sparse random-access reads rather than ordinary progressive access.
     * Until the specialized ISO cache behavior can be verified, keep remote ISO reads on the
     * upstream data source instead of applying the generic write-through cache. Other sources
     * retain the existing opt-in disk-cache behavior.
     */
    static boolean shouldUseGenericDiskCache(boolean requested, int contentType, Uri uri) {
        return requested && !(contentType == TYPE_ISO && isRemoteHttpUri(uri));
    }

    private static boolean isOpaqueNodeDownloadUri(Uri uri) {
        String path = uri.getPath();
        return "http".equalsIgnoreCase(uri.getScheme())
                && isLoopbackHost(uri.getHost())
                && path != null
                && path.toLowerCase(Locale.ROOT).startsWith("/spider/")
                && path.toLowerCase(Locale.ROOT).contains("/proxy/")
                && path.toLowerCase(Locale.ROOT).contains("/src/down/")
                && path.toLowerCase(Locale.ROOT).endsWith("/.bin");
    }

    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equalsIgnoreCase(host)
                || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host)
                || "[::1]".equalsIgnoreCase(host);
    }

    private int inferDataUriType(String uri) {
        int end = uri.indexOf(';');
        if (end < 0) end = uri.indexOf(',');
        if (end < 0) return C.TYPE_OTHER;
        String mime = uri.substring(5, end);
        if (mime.contains("dash")) return C.TYPE_DASH;
        if (mime.contains("mpegurl") || mime.contains("m3u")) return C.TYPE_HLS;
        return C.TYPE_OTHER;
    }

    private static String formatHint(Map<String, String> headers) {
        if (headers != null) for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (HEADER_FORMAT.equalsIgnoreCase(entry.getKey())) return entry.getValue();
        }
        return null;
    }

    private int inferFormatContentType(Map<String, String> headers) {
        String format = formatHint(headers);
        if (format == null) {
            return TYPE_UNKNOWN;
        }
        format = format.trim().toLowerCase(Locale.ROOT);
        if (format.equals("iso") || format.equals(MimeTypes.VIDEO_ISO)) return TYPE_ISO;
        if (format.equals("hls") || format.contains("mpegurl") || format.contains("m3u8")) {
            return C.TYPE_HLS;
        }
        if (format.equals("dash") || format.equals("mpd") || format.contains("dash+xml")) {
            return C.TYPE_DASH;
        }
        String mime = format.split(";", 2)[0].trim();
        if (FileTypes.inferFileTypeFromMimeType(mime) != FileTypes.UNKNOWN
                || isProgressiveUri("format." + format)
                || format.equals("matroska") || format.equals("mpegts")
                || format.equals("mpeg-ts") || format.equals("video/flv")) {
            return C.TYPE_OTHER;
        }
        return TYPE_UNKNOWN;
    }

    private boolean isHlsUri(String uri) {
        return uri.contains("m3u8") || uri.contains("type=hls") || uri.contains("format=hls");
    }

    private boolean isProgressiveUri(String uri) {
        Uri parsedUri = Uri.parse(uri);
        if (FileTypes.inferFileTypeFromUri(parsedUri) != FileTypes.UNKNOWN) return true;
        String path = parsedUri.getPath();
        return path != null && path.toLowerCase(Locale.ROOT).endsWith(".mov");
    }

    /** Only an unidentified HTTP endpoint may hide an HLS manifest behind a progressive URL. */
    boolean canRetryAsHls(String uri, Map<String, String> headers) {
        Uri parsedUri = Uri.parse(uri);
        if (inferFormatContentType(headers) != TYPE_UNKNOWN || isProgressiveUri(uri)
                || isOpaqueNodeDownloadUri(parsedUri)) return false;
        String scheme = parsedUri.getScheme();
        return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && inferContentType(uri, headers) == C.TYPE_OTHER;
    }

    private synchronized DataSource.Factory getCacheDataSourceFactory(Map<String, String> headers) {
        if (mCache == null) {
            mCache = newCache();
        }
        return new CacheDataSource.Factory()
                .setCache(mCache)
                .setUpstreamDataSourceFactory(getDataSourceFactory(headers))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    private Cache newCache() {
        // 通用播放磁盘缓存：64 位 512MB 不变；32 位轻量档减半 256MB
        // （同下一集预缓存 128→64 的减半口径），LRU 淘汰不变。
        // 旧缓存超 256MB 时，SimpleCache 初始化载入片段即按 LRU 修剪。
        long maxBytes = (android.os.Process.is64Bit() ? 512L : 256L) * 1024 * 1024;
        return new SimpleCache(
                new File(externalCacheDir(), "exo-video-cache"),//缓存目录
                new LeastRecentlyUsedCacheEvictor(maxBytes),
                new StandaloneDatabaseProvider(mAppContext));
    }

    private File externalCacheDir()
    {
        File externalCacheDir = mAppContext.getExternalCacheDir();
        if (externalCacheDir == null){
            externalCacheDir = mAppContext.getCacheDir();
        }
        return externalCacheDir;
    }
    /**
     * Returns a new DataSource factory.
     *
     * @return A new DataSource factory.
     */
    private DataSource.Factory getDataSourceFactory(Map<String, String> headers) {
        return new androidx.media3.datasource.DefaultDataSource.Factory(mAppContext, getHttpDataSourceFactory(headers));
    }

    /** Shares connections across sources without sharing their request properties. */
    private synchronized OkHttpClient getOkClient() {
        if (mClient == null) {
            okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
            dispatcher.setMaxRequests(64);
            dispatcher.setMaxRequestsPerHost(16);
            mClient = new OkHttpClient.Builder()
                    .dispatcher(dispatcher)
                    .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .build();
        }
        return mClient;
    }

    // A factory belongs to one MediaSource. Share connections, never mutable source headers.
    OkHttpDataSource.Factory getHttpDataSourceFactory(Map<String, String> headers) {
        OkHttpDataSource.Factory factory = new OkHttpDataSource.Factory(getOkClient());
        Map<String, String> requestHeaders = new HashMap<>();
        String userAgent = null;
        if (headers != null && headers.size() > 0) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) {
                    continue;
                }
                if (HEADER_FORMAT.equalsIgnoreCase(key)
                        || NextEpisodeMediaCache.HEADER_CACHE_KEY.equalsIgnoreCase(key)
                        || isDangerousHeader(key)) {
                    continue;
                }
                if ("User-Agent".equalsIgnoreCase(key)) {
                    userAgent = value.trim();
                } else {
                    requestHeaders.put(key, value.trim());
                }
            }
        }
        // UA 单独设置；没给 UA 用自家 UA 保底，不伪装浏览器
        factory.setUserAgent(userAgent == null || userAgent.isEmpty()
                ? "YingshicheTV/1.7.9 (Android TV)" : userAgent);
        factory.setDefaultRequestProperties(requestHeaders);
        return factory;
    }

    /** 危险头黑名单：Host/Content-Length/Connection/Range 等不进数据源。 */
    private static boolean isDangerousHeader(String key) {
        String lower = key.trim().toLowerCase(Locale.ROOT);
        switch (lower) {
            case "host": case "content-length": case "connection":
            case "transfer-encoding": case "proxy-connection":
            case "proxy-authorization": case "keep-alive": case "te":
            case "trailer": case "upgrade": case "accept-encoding":
            case "range": case "if-range": case "if-none-match":
            case "if-modified-since":
                return true;
            default:
                return false;
        }
    }

    public synchronized void setCache(Cache cache) {
        this.mCache = cache;
    }

    public MediaSource withPgsSubtitle(MediaSource video, String uri, Map<String, String> headers) {
        Format format = new Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).setLabel("外挂 PGS").build();
        MediaSource subtitle = new ProgressiveMediaSource.Factory(getDataSourceFactory(headers),
                () -> new Extractor[] { new SubtitleExtractor(new PgsParser(), format, MimeTypes.APPLICATION_PGS) })
                .createMediaSource(MediaItem.fromUri(uri));
        return new MergingMediaSource(video, subtitle);
    }
}
