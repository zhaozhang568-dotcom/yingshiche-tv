package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.media.MediaCodecInfo.CodecProfileLevel;
import androidx.annotation.Keep;
import androidx.annotation.Nullable;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.extractor.iso.bdmv.BdmvTsExtractor.Profile7Policy;

@Keep
final class DiscDolbyVision implements Profile7Policy {
    private final Context context;
    private final int outputPolicy;

    DiscDolbyVision(Context context, int outputPolicy) {
        this.context = context.getApplicationContext();
        this.outputPolicy = outputPolicy;
    }

    @Override
    public Mode select(Format base, int level) {
        Mode mode = chooseMode(base, level);
        return mode;
    }

    private Mode chooseMode(Format base, int level) {
        if (!DolbyVisionOutputPolicy.isNativeOutputAllowed(context, outputPolicy)) return Mode.HDR10;
        try {
            boolean profile8 = false;
            for (MediaCodecInfo decoder : MediaCodecSelector.DEFAULT.getDecoderInfos(
                    MimeTypes.VIDEO_DOLBY_VISION, false, false)) {
                if (!decoder.hardwareAccelerated) continue;
                if (base.width > 0 && base.height > 0 && !decoder.isVideoSizeAndRateSupported(
                        base.width, base.height, base.frameRate)) continue;
                for (CodecProfileLevel capability : decoder.getProfileLevels()) {
                    if (level > 0 && level <= 13 && capability.level < (1 << (level - 1))) continue;
                    if (capability.profile == CodecProfileLevel.DolbyVisionProfileDvheDtb) return Mode.NATIVE;
                    if (capability.profile == CodecProfileLevel.DolbyVisionProfileDvheSt) profile8 = true;
                }
            }
            if (profile8) {
                System.loadLibrary("koreDovi");
                return Mode.PROFILE_81;
            }
        } catch (MediaCodecUtil.DecoderQueryException | LinkageError | RuntimeException error) {
        }
        return Mode.HDR10;
    }

    @Override @Nullable
    public byte[] convert(byte[] enhancement) {
        byte[] result = convertRpu(enhancement);
        return result;
    }

    @Nullable static native byte[] convertRpu(byte[] enhancement);
}
