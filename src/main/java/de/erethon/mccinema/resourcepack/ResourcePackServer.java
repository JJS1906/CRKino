package de.erethon.mccinema.resourcepack;

import de.erethon.mccinema.MCCinema;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

public class ResourcePackServer {

    private final MCCinema plugin;
    private HttpServer server;
    private final Map<String, File> resourcePacks = new ConcurrentHashMap<>();
    private final Map<String, byte[]> packHashes = new ConcurrentHashMap<>();

    private String serverAddress;
    private int port;
    private String bindAddress = "";
    private String publicUrl = "";
    // CRKino: zufälliger Pfad je Serverstart – Pakete (Ton = Filminhalt) sind ohne aktuellen Link nicht abrufbar
    private final String secret = java.util.HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(16));

    /** CRKino: z. B. bind 127.0.0.1 + https://kino.example.de (Reverse-Proxy/Tunnel davor). */
    public void setPublicEndpoint(String bindAddress, String publicUrl) {
        this.bindAddress = bindAddress == null ? "" : bindAddress.trim();
        String url = publicUrl == null ? "" : publicUrl.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        this.publicUrl = url;
    }

    public ResourcePackServer(MCCinema plugin, String address, int port) {
        this.plugin = plugin;
        this.serverAddress = address;
        this.port = port;
    }

    public void start() {
        try {
            server = HttpServer.create(bindAddress.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(bindAddress, port), 0);
            server.createContext("/", new ResourcePackHandler());
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.start();

            plugin.getLogger().info("Resource pack server started on " + (bindAddress.isEmpty() ? "*" : bindAddress) + ":" + port
                    + (publicUrl.isEmpty() ? "" : " (public " + publicUrl + ")"));
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to start resource pack server: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            plugin.getLogger().info("Resource pack server stopped");
        }
    }

    public void registerResourcePack(String videoId, File packFile) {
        if (!packFile.exists()) {
            plugin.getLogger().warning("Resource pack file does not exist: " + packFile.getName());
            return;
        }

        try {
            byte[] hash = calculateSHA1(packFile);
            resourcePacks.put(videoId, packFile);
            packHashes.put(videoId, hash);

            plugin.getLogger().info("Registered resource pack for video: " + videoId);
            plugin.getLogger().info("  URL: " + getResourcePackUrl(videoId));
            plugin.getLogger().info("  Hash: " + bytesToHex(hash));
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to register resource pack: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public String getResourcePackUrl(String videoId) {
        byte[] hash = packHashes.get(videoId);
        String version = hash == null ? "" : "?sha1=" + bytesToHex(hash);
        String base = publicUrl.isEmpty() ? "http://" + serverAddress + ":" + port : publicUrl;
        return base + "/" + secret + "/" + videoId + ".zip" + version;
    }

    public byte[] getResourcePackHash(String videoId) {
        return packHashes.get(videoId);
    }

    private byte[] calculateSHA1(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = fis.read(buffer)) != -1) {
                digest.update(buffer, 0, bytesRead);
            }
        }
        return digest.digest();
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) {
            result.append(String.format("%02x", b));
        }
        return result.toString();
    }

    private class ResourcePackHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();

            // CRKino: nur "/<secret>/<id>.zip" ist gültig, alles andere 404 ohne Details
            String prefix = "/" + secret + "/";
            if (path == null || !path.startsWith(prefix) || !path.endsWith(".zip")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            String videoId = path.substring(prefix.length(), path.length() - 4);

            plugin.getLogger().info("Resource pack request for: " + videoId + " from " +
                exchange.getRemoteAddress().getAddress().getHostAddress());

            File packFile = resourcePacks.get(videoId);

            if (packFile == null || !packFile.exists()) {
                plugin.getLogger().warning("Resource pack not found: " + videoId);
                String response = "Resource pack not found";
                exchange.sendResponseHeaders(404, response.length());
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(response.getBytes());
                }
                return;
            }

            try {
                byte[] fileContent = Files.readAllBytes(packFile.toPath());

                exchange.getResponseHeaders().add("Content-Type", "application/zip");
                exchange.getResponseHeaders().add("Content-Disposition",
                    "attachment; filename=\"" + packFile.getName() + "\"");
                exchange.sendResponseHeaders(200, fileContent.length);

                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(fileContent);
                }

                plugin.getLogger().info("Successfully served resource pack: " + videoId +
                    " (" + fileContent.length + " bytes)");
            } catch (IOException e) {
                plugin.getLogger().severe("Error serving resource pack: " + e.getMessage());
                exchange.sendResponseHeaders(500, 0);
                exchange.close();
            }
        }
    }
}

