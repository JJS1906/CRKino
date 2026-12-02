package de.erethon.mccinema.voice;

import de.erethon.mccinema.MCCinema;
import de.erethon.mccinema.screen.Screen;
import de.erethon.mccinema.video.VideoPlayer;
import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.VolumeCategory;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CRKino: Kino-Ton live über Simple Voice Chat.
 * Läuft für jede Leinwand, die OHNE --audio (Ressourcenpaket) spielt – also auch Livestreams.
 * Nur Spieler, die den Saal sehen dürfen (Screen#canView), hören den Lautsprecher.
 * Diese Klasse wird nur geladen, wenn das Plugin "voicechat" installiert ist.
 */
public final class VoiceSupport implements VoicechatPlugin {

    public static final String CATEGORY = "kino";

    private final MCCinema plugin;
    private volatile VoicechatServerApi api;
    private final Map<UUID, VoiceAudioSession> sessions = new ConcurrentHashMap<>();
    private BukkitTask task;
    private final Map<UUID, String> lastReason = new ConcurrentHashMap<>();
    private final Map<UUID, Long> retryAt = new ConcurrentHashMap<>();

    private VoiceSupport(MCCinema plugin) {
        this.plugin = plugin;
    }

    public static VoiceSupport enable(MCCinema plugin) {
        BukkitVoicechatService service = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            plugin.getLogger().warning("Voice Chat gefunden, aber kein BukkitVoicechatService – Kino-Ton über Voice Chat aus.");
            return null;
        }
        VoiceSupport support = new VoiceSupport(plugin);
        service.registerPlugin(support);
        support.task = Bukkit.getScheduler().runTaskTimer(plugin, support::tick, 40L, 10L);
        plugin.getLogger().info("Kino-Ton über Simple Voice Chat aktiv.");
        return support;
    }

    @Override
    public String getPluginId() {
        return "crkino";
    }

    @Override
    public void initialize(VoicechatApi voicechatApi) {
        if (voicechatApi instanceof VoicechatServerApi serverApi) setApi(serverApi);
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> setApi(event.getVoicechat()));
    }

    private void setApi(VoicechatServerApi serverApi) {
        if (serverApi == null || api == serverApi) return;
        api = serverApi;
        plugin.getLogger().info("Kino-Ton: Voice-Chat-API verbunden.");
        VolumeCategory category = serverApi.volumeCategoryBuilder()
            .setId(CATEGORY).setName("Kino").setDescription("Ton der Kino-Leinwände").build();
        serverApi.registerVolumeCategory(category);
    }

    /** Hauptthread, alle 10 Ticks: Sessions an den Zustand der Videoplayer anpassen. */
    boolean debug() {
        return plugin.getConfig().getBoolean("voicechat.debug", false);
    }

    void debug(String msg) {
        if (debug()) plugin.getLogger().info("[Ton-Debug] " + msg);
    }

    private void reason(Screen screen, String why) {
        if (!why.equals(lastReason.put(screen.getId(), why))) debug(screen.getName() + ": " + why);
    }

    private void tick() {
        VoicechatServerApi serverApi = api;
        if (serverApi == null) {
            if (debug() && !"noapi".equals(lastReason.put(new UUID(0, 0), "noapi")))
                debug("Voice-Chat-API noch nicht verbunden (initialize/ServerStarted kam nicht)");
            return;
        }
        int distance = plugin.getConfig().getInt("voicechat.distance", 48);
        for (Screen screen : plugin.getScreenManager().getAllScreens()) {
            VideoPlayer player = plugin.getVideoPlayer(screen);
            VoiceAudioSession session = sessions.get(screen.getId());
            boolean wanted = player != null
                && player.getState() == VideoPlayer.State.PLAYING
                && player.getAudioManager() == null      // --audio (Ressourcenpaket) hat Vorrang
                && screen.hasValidOrigin();
            reason(screen, player == null ? "kein Player" : player.getState() != VideoPlayer.State.PLAYING ? "Status " + player.getState()
                : player.getAudioManager() != null ? "Ressourcenpaket-Ton aktiv (--audio)" : !screen.hasValidOrigin() ? "Leinwand ohne gültige Welt"
                : session == null ? "starte Ton-Session" : "Ton-Session läuft");
            if (!wanted) {
                if (session != null) {
                    // Pause/Stopp: Ton anhalten; Position merkt sich das Video selbst
                    sessions.remove(screen.getId()).close();
                }
                continue;
            }
            if (session != null && (session.player() != player || session.isDead()
                    || (!player.isLiveStream() && Math.abs(session.positionMs() - player.getCurrentTimeMs()) > 1200))) {
                // anderer Film, Quelle zu Ende/kaputt oder gespult → neu ansetzen
                // ohne Ton gescheitert → nicht im Halbsekundentakt neu probieren
                if (session.player() == player && session.failedEarly()) retryAt.put(screen.getId(), System.currentTimeMillis() + 15000);
                sessions.remove(screen.getId()).close();
                session = null;
            }
            if (session == null && System.currentTimeMillis() < retryAt.getOrDefault(screen.getId(), 0L)) continue;
            if (session == null) {
                session = VoiceAudioSession.start(plugin, this, serverApi, screen, player, distance);
                if (session != null) sessions.put(screen.getId(), session);
                else reason(screen, "Session-Start fehlgeschlagen (Mitte/Kanal null)");
            }
        }
        sessions.keySet().removeIf(id -> {
            boolean gone = plugin.getScreenManager().getAllScreens().stream().noneMatch(s -> s.getId().equals(id));
            if (gone) sessions.get(id).close();
            return gone;
        });
    }

    /** Bereit, sobald die Ton-Session für diesen Player Daten hat (oder endgültig gescheitert ist). */
    public java.util.function.BooleanSupplier gate(Screen screen, VideoPlayer player) {
        if (api == null || player.getAudioManager() != null) return null;
        return () -> {
            VoiceAudioSession s = sessions.get(screen.getId());
            return s != null && s.player() == player && (s.hasAudio() || s.isDead());
        };
    }

    public void disable() {
        if (task != null) task.cancel();
        sessions.values().forEach(VoiceAudioSession::close);
        sessions.clear();
    }
}
