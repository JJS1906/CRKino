package de.erethon.mccinema.voice;

import de.erethon.mccinema.MCCinema;
import de.erethon.mccinema.screen.Screen;
import de.erethon.mccinema.video.VideoPlayer;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoderMode;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;

import java.io.File;
import java.nio.ShortBuffer;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** CRKino: eine laufende Ton-Ausgabe (48 kHz mono, 20-ms-Pakete) für eine Leinwand. */
final class VoiceAudioSession {

    private static final int FRAME = 960; // 20 ms bei 48 kHz
    private static final short[] END = new short[0];

    private final MCCinema plugin;
    private final VoiceSupport support;
    private final String name;
    private final AtomicLong silent = new AtomicLong();
    private final VideoPlayer player;
    private final BlockingQueue<short[]> queue = new ArrayBlockingQueue<>(100); // ~2 s Puffer
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean dead = new AtomicBoolean();
    private final AtomicLong framesPlayed = new AtomicLong();
    private final long startMs;
    private volatile AudioPlayer audioPlayer;
    private volatile OpusEncoder encoder;
    private Thread decoder;
    private final java.util.Set<UUID> filterLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private VoiceAudioSession(MCCinema plugin, VoiceSupport support, String name, VideoPlayer player, long startMs) {
        this.plugin = plugin;
        this.support = support;
        this.name = name;
        this.player = player;
        this.startMs = startMs;
    }

    static VoiceAudioSession start(MCCinema plugin, VoiceSupport support, VoicechatServerApi api, Screen screen, VideoPlayer player, int distance) {
        Location center = screen.getCenterLocation();
        if (center == null || center.getWorld() == null) return null;
        long startMs = player.isLiveStream() ? 0 : Math.max(0, player.getCurrentTimeMs());
        VoiceAudioSession session = new VoiceAudioSession(plugin, support, screen.getName(), player, startMs);
        support.debug(screen.getName() + ": Lautsprecher bei " + center.getWorld().getName() + " "
            + center.getBlockX() + "/" + center.getBlockY() + "/" + center.getBlockZ() + ", Reichweite " + distance
            + ", live=" + player.isLiveStream() + ", start=" + startMs + " ms");

        LocationalAudioChannel channel = api.createLocationalAudioChannel(UUID.randomUUID(),
            api.fromServerLevel(center.getWorld()), api.createPosition(center.getX(), center.getY(), center.getZ()));
        if (channel == null) {
            support.debug(screen.getName() + ": createLocationalAudioChannel lieferte null");
            return null;
        }
        channel.setCategory(VoiceSupport.CATEGORY);
        channel.setDistance(distance);
        // Privater Saal: nur Berechtigte hören den Lautsprecher
        channel.setFilter(sp -> {
            boolean ok = sp.getPlayer() instanceof Player p && screen.canView(p);
            if (support.debug() && session.filterLogged.add(sp.getUuid()))
                support.debug(screen.getName() + ": Hörer " + sp.getUuid() + " darf hören=" + ok);
            return ok;
        });

        session.encoder = api.createEncoder(OpusEncoderMode.AUDIO);
        session.audioPlayer = api.createAudioPlayer(channel, session.encoder, session::nextFrame);
        session.decoder = Thread.ofVirtual().name("CRKino-VoiceDecoder-" + screen.getName()).start(session::decodeLoop);
        session.audioPlayer.startPlaying();
        return session;
    }

    VideoPlayer player() {
        return player;
    }

    boolean hasAudio() {
        return !queue.isEmpty() || framesPlayed.get() > 0;
    }

    boolean failedEarly() {
        return dead.get() && framesPlayed.get() == 0;
    }

    boolean isDead() {
        return dead.get();
    }

    long positionMs() {
        return startMs + framesPlayed.get() * 20L;
    }

    /** Wird vom Voice-Chat-Thread alle 20 ms aufgerufen. */
    private short[] nextFrame() {
        if (closed.get()) return null;
        // Erst wenn das Bild läuft: Ton zurückhalten (Puffer bleibt), damit beides gleichzeitig startet
        if (!player.isPresenting()) return new short[FRAME];
        try {
            short[] frame = queue.poll(15, TimeUnit.MILLISECONDS);
            if (frame == END) {
                dead.set(true);
                return null;
            }
            if (frame == null) {
                long n = silent.incrementAndGet();
                if (n == 50 || n % 1500 == 0) support.debug(name + ": Puffer leer, " + n + " Stille-Pakete (Quelle liefert nichts)");
                return new short[FRAME]; // Puffer leer (Stream hängt) → Stille statt Abbruch
            }
            long played = framesPlayed.incrementAndGet();
            if (played == 1 || played % 1500 == 0) support.debug(name + ": " + played + " Ton-Pakete gesendet");
            return frame;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void decodeLoop() {
        FFmpegFrameGrabber grabber = null;
        try {
            support.debug(name + ": öffne Tonquelle …");
            grabber = openSource();
            if (grabber == null) {
                support.debug(name + ": keine Tonquelle – nächster Versuch in 15 s");
                dead.set(true);
                return;
            }
            short[] pending = new short[FRAME];
            int filled = 0;
            while (!closed.get()) {
                Frame frame = grabber.grabSamples();
                if (frame == null) break;
                if (frame.samples == null || frame.samples.length == 0) continue;
                ShortBuffer buffer = (ShortBuffer) frame.samples[0];
                while (buffer.hasRemaining() && !closed.get()) {
                    int n = Math.min(FRAME - filled, buffer.remaining());
                    buffer.get(pending, filled, n);
                    filled += n;
                    if (filled == FRAME) {
                        queue.put(pending);
                        pending = new short[FRAME];
                        filled = 0;
                    }
                }
            }
            support.debug(name + ": Tonquelle zu Ende");
            if (!closed.get()) queue.put(END);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            plugin.getLogger().warning("Kino-Ton (Voice Chat) Fehler: " + e.getMessage());
            dead.set(true);
        } finally {
            if (grabber != null) {
                try {
                    grabber.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private FFmpegFrameGrabber openSource() throws Exception {
        if (!player.isLiveStream()) {
            File input = player.getMediaInput() != null ? player.getMediaInput() : player.getVideoFile();
            if (input == null || input.isDirectory()) return null; // DCP-Ordner: nur Ressourcenpaket-Ton
            return startGrabber(new FFmpegFrameGrabber(input), input.getName());
        }
        String url = VoiceStreamResolver.resolveAudioUrl(plugin, player);
        logUrl(url);
        FFmpegFrameGrabber grabber = url == null ? null : startGrabber(liveGrabber(url), "Stream");
        if (grabber == null && VideoPlayer.isHls(url)) {
            // YouTube-HLS ist oft nur Bild → reine Tonspur über yt-dlp holen
            String audio = VoiceStreamResolver.resolveBestAudio(plugin, player);
            support.debug(name + ": HLS ohne Ton → yt-dlp bestaudio");
            logUrl(audio);
            if (audio != null && !audio.equals(url)) grabber = startGrabber(liveGrabber(audio), "bestaudio");
        }
        return grabber;
    }

    private void logUrl(String url) {
        support.debug(name + ": Ton-URL " + (url == null ? "null" : url.substring(0, Math.min(90, url.length())) + "… (hls=" + VideoPlayer.isHls(url) + ")"));
    }

    private FFmpegFrameGrabber liveGrabber(String url) {
        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(url);
        Map<String, String> headers = player.getLiveStreamHeaders();
        if (headers != null && !headers.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            headers.forEach((k, v) -> sb.append(k).append(": ").append(v).append("\r\n"));
            grabber.setOption("headers", sb.toString());
        }
        if (VideoPlayer.isHls(url)) {
            grabber.setOption("extension_picky", "0");
            grabber.setOption("live_start_index", "-3");
        } else {
            grabber.setOption("reconnect", "1");
            grabber.setOption("reconnect_streamed", "1");
            grabber.setOption("reconnect_delay_max", "5");
        }
        grabber.setOption("rw_timeout", "15000000");
        return grabber;
    }

    /** Startet den Grabber; null, wenn die Quelle keine echte Tonspur hat. */
    private FFmpegFrameGrabber startGrabber(FFmpegFrameGrabber grabber, String what) throws Exception {
        grabber.setSampleRate(48000);
        grabber.setAudioChannels(1);
        grabber.setSampleFormat(avutil.AV_SAMPLE_FMT_S16);
        grabber.start();
        if (grabber.getAudioStream() < 0 || grabber.getAudioCodec() == 0) {
            support.debug(name + ": " + what + " hat keine Tonspur");
            grabber.close();
            return null;
        }
        support.debug(name + ": " + what + " offen, Codec " + grabber.getAudioCodecName() + ", " + grabber.getSampleRate() + " Hz");
        if (startMs > 0) grabber.setAudioTimestamp(startMs * 1000L);
        return grabber;
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        AudioPlayer ap = audioPlayer;
        if (ap != null) ap.stopPlaying();
        if (decoder != null) decoder.interrupt();
        queue.clear();
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            OpusEncoder enc = encoder;
            if (enc != null) enc.close();
        }, 20L);
    }
}
