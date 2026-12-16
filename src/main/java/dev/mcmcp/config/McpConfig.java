package dev.mcmcp.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

public final class McpConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcmcp");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "mcmcp.json";

    public boolean enabled = true;
    public String host = "127.0.0.1";
    public int port = 25580;
    public String authToken = "";
    public boolean requireAuth = true;
    public boolean allowScripts = true;
    public boolean allowInputSimulation = true;
    public boolean allowReflection = true;
    public boolean allowUiControl = true;
    public boolean writeDiscoveryFile = true;
    public String instanceName = "";
    public boolean showHudStatus = false;
    public int mainThreadTimeoutMs = 5000;
    public int scriptInstructionLimit = 2_000_000;
    public int scriptTimeoutMs = 2000;
    public boolean capturePacketFieldsByDefault = false;
    public int logBufferSize = 2000;
    public int packetBufferSize = 2000;
    public int eventBufferSize = 2000;
    public int chatBufferSize = 200;
    public boolean freezeWatchdogEnabled = true;
    public int freezeWatchdogThresholdMs = 3000;

    public static Path getConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    public static McpConfig load() {
        Path path = getConfigPath();
        McpConfig config = new McpConfig();
        boolean dirty = false;

        if (Files.exists(path)) {
            try {
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                McpConfig loaded = GSON.fromJson(raw, McpConfig.class);
                if (loaded != null) {
                    config = loaded;
                }
            } catch (Exception e) {
                LOGGER.warn("[mcmcp] Failed to parse {}, regenerating defaults: {}", path, e.getMessage());
                dirty = true;
            }
        } else {
            dirty = true;
        }

        // Enforce localhost binding for safety
        if (config.host == null || (!"127.0.0.1".equals(config.host) && !"localhost".equals(config.host) && !"::1".equals(config.host))) {
            LOGGER.warn("[mcmcp] Non-loopback host '{}' overridden to 127.0.0.1 for security.", config.host);
            config.host = "127.0.0.1";
            dirty = true;
        }

        if (config.port < 1024 || config.port > 65535) {
            config.port = 25580;
            dirty = true;
        }

        if (config.authToken == null || config.authToken.isBlank()) {
            config.authToken = generateToken();
            dirty = true;
        }

        if (dirty) {
            config.save();
        }
        return config;
    }

    public void save() {
        Path path = getConfigPath();
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[mcmcp] Failed to save config {}: {}", path, e.getMessage());
        }
    }

    public String regenerateToken() {
        this.authToken = generateToken();
        save();
        return this.authToken;
    }

    private static String generateToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return "mcmcp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}