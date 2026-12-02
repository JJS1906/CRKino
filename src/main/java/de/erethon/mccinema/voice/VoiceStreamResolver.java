package de.erethon.mccinema.voice;

import de.erethon.mccinema.MCCinema;
import de.erethon.mccinema.download.LivestreamResolver;
import de.erethon.mccinema.video.VideoPlayer;

/** CRKino: findet für einen gestreamten Film eine Quelle MIT Ton. */
final class VoiceStreamResolver {

    private VoiceStreamResolver() {
    }

    /** Reine Tonspur über yt-dlp (bestaudio) – für HLS-Quellen ohne Ton. */
    static String resolveBestAudio(MCCinema plugin, VideoPlayer player) {
        String page = player.getSourcePageUrl();
        if (page == null) return null;
        try {
            return new LivestreamResolver(plugin, plugin.getYoutubeDownloadManager()).resolveAudioUrl(page);
        } catch (Exception e) {
            plugin.getLogger().warning("Kino-Ton: Tonspur nicht auflösbar: " + e.getMessage());
            return null;
        }
    }

    static String resolveAudioUrl(MCCinema plugin, VideoPlayer player) {
        String videoUrl = player.getLiveStreamUrl();
        String page = player.getSourcePageUrl();
        // HLS (Livestreams) enthält Bild + Ton im selben Stream
        if (VideoPlayer.isHls(videoUrl)) return videoUrl;
        if (page == null || page.equals(videoUrl)) return videoUrl; // direkter Link (mp4 o. ä.)
        try {
            String audio = new LivestreamResolver(plugin, plugin.getYoutubeDownloadManager()).resolveAudioUrl(page);
            return audio != null ? audio : videoUrl;
        } catch (Exception e) {
            plugin.getLogger().warning("Kino-Ton: Tonspur nicht auflösbar: " + e.getMessage());
            return videoUrl;
        }
    }
}
