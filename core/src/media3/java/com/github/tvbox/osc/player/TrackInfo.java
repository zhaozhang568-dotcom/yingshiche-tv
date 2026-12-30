package com.github.tvbox.osc.player;

import java.util.ArrayList;
import java.util.List;

public class TrackInfo {
    private final List<TrackInfoBean> audio = new ArrayList<>();
    private final List<TrackInfoBean> video = new ArrayList<>();
    private final List<TrackInfoBean> subtitle = new ArrayList<>();

    public List<TrackInfoBean> getAudio() { return audio; }
    public List<TrackInfoBean> getVideo() { return video; }
    public List<TrackInfoBean> getSubtitle() { return subtitle; }
    public void addAudio(TrackInfoBean bean) { audio.add(bean); }
    public void addVideo(TrackInfoBean bean) { video.add(bean); }
    public void addSubtitle(TrackInfoBean bean) { subtitle.add(bean); }

    public int getSelected(List<TrackInfoBean> list, boolean fallbackFirst) {
        for (int i = 0; i < list.size(); i++) if (list.get(i).selected) return i;
        return fallbackFirst && !list.isEmpty() ? 0 : -1;
    }
    public int getAudioSelected(boolean fallbackFirst) { return getSelected(audio, fallbackFirst); }
    public int getVideoSelected(boolean fallbackFirst) { return getSelected(video, fallbackFirst); }
    public int getSubtitleSelected(boolean fallbackFirst) { return getSelected(subtitle, fallbackFirst); }
}
