package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.util.Pair;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Independent audio/video preferences; automatic mode retains both renderers. */
public final class MobileDecodeTrackSelector extends DefaultTrackSelector {
    public static final int AUTO = 0;
    public static final int PLATFORM = 1;
    public static final int SOFTWARE = 2;

    private int audioMode;
    private int videoMode;

    /** Per-source renderer decision log for the diagnostic report; reset on decode-mode change. */
    private final StringBuilder rendererDecisions = new StringBuilder();

    public MobileDecodeTrackSelector(Context context) {
        super(context);
    }

    public void setDecodeModes(int audioMode, int videoMode) {
        if (this.audioMode == audioMode && this.videoMode == videoMode) return;
        this.audioMode = audioMode;
        this.videoMode = videoMode;
        rendererDecisions.setLength(0);
        // Keep manual track choices when the same group moves to another renderer.
        Parameters.Builder builder = buildUponParameters();
        MappedTrackInfo mapped = getCurrentMappedTrackInfo();
        if (mapped != null) {
            for (int i = 0; i < mapped.getRendererCount(); i++) {
                TrackGroupArray groups = mapped.getTrackGroups(i);
                SelectionOverride legacy = getParameters().getSelectionOverride(i, groups);
                if (legacy != null && legacy.groupIndex < groups.length) {
                    java.util.List<Integer> tracks = new java.util.ArrayList<>();
                    for (int track : legacy.tracks) tracks.add(track);
                    builder.setOverrideForType(new TrackSelectionOverride(groups.get(legacy.groupIndex), tracks));
                }
            }
        }
        setParameters(builder.clearSelectionOverrides());
        invalidate(null);
    }

    /**
     * AAC 优先音轨（Koh 2026-12-28 下令）：多音轨默认先按语言、再按 AAC 选。
     * 先语言再 AAC 的原因：纯 AAC 优先会让英语 AAC 压过国语 AC3/DTS，
     * 听到的直接变外语；先语言保证国语轨里优先 AAC（兼容性最好、
     * 电视盒子基本都出声），没有国语时粤语、未标语言、其他语言依次，
     * 每一档里 AAC 都排在 AC3/EAC3/DTS 等前面。
     * 手动选轨走覆盖层（applyTrackSelectionOverrides 在本方法前后各套一次），
     * 本方法只管没手动选时的默认选择，不会把手动选择抢回来；
     * 换集/无缝接力是新一轮选择，自动重新按此规则选。
     */
    @Override
    protected Pair<ExoTrackSelection.Definition, Integer> selectAudioTrack(
            MappedTrackInfo mappedTrackInfo,
            int[][][] rendererFormatSupports,
            int[] rendererMixedMimeTypeAdaptationSupports,
            Parameters params)
            throws androidx.media3.exoplayer.ExoPlaybackException {
        // 卸载直通强制/强制码率档位是特殊模式，交回原版逻辑，不套 AAC 规则
        if (params.audioOffloadPreferences.audioOffloadMode
                        == TrackSelectionParameters.AudioOffloadPreferences
                                .AUDIO_OFFLOAD_MODE_REQUIRED
                || params.forceLowestBitrate
                || params.forceHighestSupportedBitrate) {
            return super.selectAudioTrack(mappedTrackInfo, rendererFormatSupports,
                    rendererMixedMimeTypeAdaptationSupports, params);
        }
        AudioCandidate best = null;
        for (int rendererIndex = 0;
                rendererIndex < mappedTrackInfo.getRendererCount(); rendererIndex++) {
            if (mappedTrackInfo.getRendererType(rendererIndex) != C.TRACK_TYPE_AUDIO) continue;
            TrackGroupArray groups = mappedTrackInfo.getTrackGroups(rendererIndex);
            for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
                TrackGroup group = groups.get(groupIndex);
                int[] support = rendererFormatSupports[rendererIndex][groupIndex];
                for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                    int formatSupport = RendererCapabilities.getFormatSupport(support[trackIndex]);
                    boolean handled = formatSupport == C.FORMAT_HANDLED;
                    boolean exceeds = formatSupport == C.FORMAT_EXCEEDS_CAPABILITIES;
                    if (!handled && !(exceeds && params.exceedRendererCapabilitiesIfNecessary)) {
                        continue; // 渲染器播不了的轨不选，免得选了没声音
                    }
                    AudioCandidate candidate = new AudioCandidate(rendererIndex, groupIndex,
                            group, trackIndex, handled, params);
                    if (best == null || candidate.compareTo(best) < 0) best = candidate;
                }
            }
        }
        if (best == null) return null;
        // 同组同语言同编码同声道同采样率的多档（HLS/DASH 自适应变体）整组入选，
        // 保留按网速自适应；不同语言/编码的轨绝不混进同一选择。
        List<Integer> tracks = new ArrayList<>();
        tracks.add(best.trackIndex);
        int[] bestSupport = rendererFormatSupports[best.rendererIndex][best.groupIndex];
        for (int i = 0; i < best.group.length; i++) {
            if (i == best.trackIndex) continue;
            Format f = best.group.getFormat(i);
            if (RendererCapabilities.getFormatSupport(bestSupport[i]) != C.FORMAT_HANDLED) continue;
            if (f.bitrate == Format.NO_VALUE) continue;
            if (languageRank(f) == best.languageRank
                    && isAac(f) == best.aac
                    && roleRank(f) == best.roleRank
                    && f.channelCount == best.format.channelCount
                    && f.sampleRate == best.format.sampleRate
                    && sameText(f.language, best.format.language)
                    && sameText(f.sampleMimeType, best.format.sampleMimeType)) {
                tracks.add(i);
            }
        }
        int[] trackIndices = new int[tracks.size()];
        for (int i = 0; i < tracks.size(); i++) trackIndices[i] = tracks.get(i);
        return Pair.create(new ExoTrackSelection.Definition(best.group, trackIndices),
                best.rendererIndex);
    }

    private static boolean sameText(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 语言档：0 中文/国语，1 粤语，2 未标语言，3 其他语言。标签里的语言词也认。 */
    static int languageRank(Format format) {
        String label = format.label == null ? "" : format.label;
        String lang = format.language == null ? ""
                : format.language.trim().toLowerCase(Locale.ROOT);
        String base = lang.split("[-_]")[0];
        if (label.contains("粤") || base.equals("yue")
                || label.toLowerCase(Locale.ROOT).contains("cantonese")) return 1;
        if (base.equals("zh") || base.equals("chi") || base.equals("zho") || base.equals("cmn")
                || label.contains("国语") || label.contains("普通话") || label.contains("中文")
                || label.contains("汉语") || label.contains("国配")
                || label.toLowerCase(Locale.ROOT).contains("mandarin")
                || label.toLowerCase(Locale.ROOT).contains("chinese")) return 0;
        if (lang.isEmpty() || lang.equals("und") || lang.equals("unknown")) {
            // 没标语言但标签写了外语的，按外语算，不冒充未标
            String l = label.toLowerCase(Locale.ROOT);
            if (label.contains("英语") || label.contains("英文") || label.contains("日语")
                    || label.contains("韩语") || label.contains("法语") || label.contains("德语")
                    || l.contains("english") || l.contains("japanese") || l.contains("korean")) {
                return 3;
            }
            return 2;
        }
        return 3;
    }

    /** AAC 认法与音轨菜单一致：codecs 的 mp4a/aac、mime 的 mp4a-latm/audio/aac。 */
    static boolean isAac(Format format) {
        String codecs = format.codecs == null ? ""
                : format.codecs.trim().toLowerCase(Locale.ROOT);
        String mime = format.sampleMimeType == null ? ""
                : format.sampleMimeType.trim().toLowerCase(Locale.ROOT);
        return codecs.startsWith("mp4a") || codecs.equals("aac") || codecs.contains("aac")
                || mime.contains("mp4a-latm") || mime.equals("audio/aac");
    }

    /** 评论/解说类轨靠后，正常主轨在前。 */
    static int roleRank(Format format) {
        int flags = format.roleFlags;
        return (flags & (C.ROLE_FLAG_COMMENTARY | C.ROLE_FLAG_DESCRIBES_VIDEO
                | C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND)) != 0 ? 1 : 0;
    }

    private static final class AudioCandidate implements Comparable<AudioCandidate> {
        final int rendererIndex;
        final int groupIndex;
        final TrackGroup group;
        final int trackIndex;
        final Format format;
        final boolean handled;
        final int languageRank;
        final boolean aac;
        final int roleRank;
        final boolean defaultFlag;
        final boolean withinConstraints;

        AudioCandidate(int rendererIndex, int groupIndex, TrackGroup group, int trackIndex,
                boolean handled, Parameters params) {
            this.rendererIndex = rendererIndex;
            this.groupIndex = groupIndex;
            this.group = group;
            this.trackIndex = trackIndex;
            this.format = group.getFormat(trackIndex);
            this.handled = handled;
            this.languageRank = languageRank(format);
            this.aac = isAac(format);
            this.roleRank = roleRank(format);
            this.defaultFlag = (format.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0;
            this.withinConstraints =
                    (format.bitrate == Format.NO_VALUE || format.bitrate <= params.maxAudioBitrate)
                            && (format.channelCount == Format.NO_VALUE
                                    || format.channelCount <= params.maxAudioChannelCount);
        }

        @Override
        public int compareTo(AudioCandidate other) {
            int c;
            if ((c = Boolean.compare(other.handled, handled)) != 0) return c;
            if ((c = Integer.compare(languageRank, other.languageRank)) != 0) return c;
            if ((c = Boolean.compare(other.aac, aac)) != 0) return c;
            if ((c = Integer.compare(roleRank, other.roleRank)) != 0) return c;
            if ((c = Boolean.compare(other.defaultFlag, defaultFlag)) != 0) return c;
            if ((c = Boolean.compare(other.withinConstraints, withinConstraints)) != 0) return c;
            if ((c = Integer.compare(value(other.format.channelCount),
                    value(format.channelCount))) != 0) return c;
            if ((c = Integer.compare(value(other.format.bitrate),
                    value(format.bitrate))) != 0) return c;
            if ((c = Integer.compare(value(other.format.sampleRate),
                    value(format.sampleRate))) != 0) return c;
            if ((c = Integer.compare(rendererIndex, other.rendererIndex)) != 0) return c;
            if ((c = Integer.compare(groupIndex, other.groupIndex)) != 0) return c;
            return Integer.compare(trackIndex, other.trackIndex);
        }

        private static int value(int v) {
            return v == Format.NO_VALUE ? 0 : v;
        }
    }

    @Override
    protected boolean isRendererAllowed(RendererCapabilities renderer, TrackGroup group) {
        int mode = group.type == C.TRACK_TYPE_VIDEO ? videoMode : audioMode;
        if (group.type != C.TRACK_TYPE_VIDEO && group.type != C.TRACK_TYPE_AUDIO) return true;
        boolean ffmpeg = isFfmpeg(renderer);
        boolean allowed;
        if (mode == PLATFORM) {
            allowed = !ffmpeg;
        } else {
            // Audio's existing FFmpeg option is a preference, retaining platform fallback.
            allowed = group.type != C.TRACK_TYPE_VIDEO || mode != SOFTWARE || ffmpeg;
        }
        recordDecision(renderer, group, allowed ? "allowed" : "blocked-by-mode");
        return allowed;
    }

    @Override
    protected boolean isPreferredRenderer(RendererCapabilities renderer, TrackGroup group, int support) {
        if (group.type != C.TRACK_TYPE_AUDIO && group.type != C.TRACK_TYPE_VIDEO) return false;
        if (renderer.getTrackType() != group.type) return false;
        int mode = group.type == C.TRACK_TYPE_VIDEO ? videoMode : audioMode;
        return shouldPreferRenderer(renderer.getName(), group.type, mode, support);
    }

    static boolean shouldPreferRenderer(String rendererName, int trackType, int mode, int support) {
        String suffix = trackType == C.TRACK_TYPE_VIDEO ? "VideoRenderer" : "AudioRenderer";
        if (mode == SOFTWARE) {
            return support >= C.FORMAT_EXCEEDS_CAPABILITIES && rendererName.equals("Ffmpeg" + suffix);
        }
        return support == C.FORMAT_HANDLED && rendererName.equals("MediaCodec" + suffix);
    }

    /** Appends one line per renderer/group decision; supportsFormat is queried lazily. */
    private void recordDecision(RendererCapabilities renderer, TrackGroup group, String verdict) {
        if (rendererDecisions.length() > 4096) return;
        String mime = group.getFormat(0) != null ? group.getFormat(0).sampleMimeType : null;
        @C.FormatSupport int support = C.FORMAT_UNSUPPORTED_TYPE;
        try {
            int capabilities = renderer.supportsFormat(group.getFormat(0));
            support = RendererCapabilities.getFormatSupport(capabilities);
        } catch (Exception ignored) {
        }
        rendererDecisions.append(renderer.getName()).append('/')
                .append(mime != null ? mime : "unknown").append(':').append(verdict)
                .append("(support=").append(supportName(support)).append(") ");
    }

    private static String supportName(@C.FormatSupport int support) {
        switch (support) {
            case C.FORMAT_HANDLED: return "HANDLED";
            case C.FORMAT_EXCEEDS_CAPABILITIES: return "EXCEEDS";
            case C.FORMAT_UNSUPPORTED_DRM: return "DRM";
            case C.FORMAT_UNSUPPORTED_SUBTYPE: return "SUBTYPE";
            case C.FORMAT_UNSUPPORTED_TYPE: return "TYPE";
            default: return String.valueOf(support);
        }
    }

    /** Renderer decision log for the diagnostic report; empty when nothing was evaluated. */
    public String describeRendererDecisions() {
        return rendererDecisions.toString().trim();
    }

    /** Clears the decision log; called per playback source so the report stays current. */
    public void resetDecisionLog() {
        rendererDecisions.setLength(0);
    }

    private static boolean isFfmpeg(RendererCapabilities renderer) {
        return renderer.getName().startsWith("Ffmpeg");
    }

    public boolean prefersRenderer(String name, int type) {
        return name.startsWith("Ffmpeg") == ((type == C.TRACK_TYPE_VIDEO ? videoMode : audioMode) == SOFTWARE);
    }

    public boolean allowsRenderer(String name, int type) {
        int mode = type == C.TRACK_TYPE_VIDEO ? videoMode : audioMode;
        if (mode == PLATFORM) return !name.startsWith("Ffmpeg");
        return type != C.TRACK_TYPE_VIDEO || mode != SOFTWARE || name.startsWith("Ffmpeg");
    }
}
