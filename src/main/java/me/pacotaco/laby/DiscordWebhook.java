package me.pacotaco.laby;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import java.util.Set;

public class DiscordWebhook {

    private static final int COLOR_MUTE = 0xFFAA00;
    private static final int COLOR_UNMUTE = 0x55FF55;
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "discord.com", "discordapp.com", "ptb.discord.com", "canary.discord.com"
    );

    private final LabyMutePlugin plugin;
    private final HttpClient httpClient;
    private volatile URI webhookUri;

    public DiscordWebhook(LabyMutePlugin plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public void configure(boolean enabled, String url) {
        if (!enabled || url == null || url.isBlank()) {
            this.webhookUri = null;
            return;
        }
        try {
            URI parsed = URI.create(url.trim());
            String host = parsed.getHost() != null ? parsed.getHost().toLowerCase() : "";
            String path = parsed.getPath() != null ? parsed.getPath() : "";
            if (!"https".equalsIgnoreCase(parsed.getScheme())
                    || !ALLOWED_HOSTS.contains(host)
                    || !path.startsWith("/api/webhooks/")) {
                plugin.getLogger().warning("Discord webhook URL must be a valid https://discord.com/api/webhooks/... URL — webhooks disabled.");
                this.webhookUri = null;
                return;
            }
            this.webhookUri = parsed;
        } catch (IllegalArgumentException e) {
            plugin.getLogger().warning("Invalid Discord webhook URL: " + e.getMessage());
            this.webhookUri = null;
        }
    }

    public void close() {
        httpClient.shutdownNow();
    }

    public void sendMute(String target, String staff, String duration, String reason) {
        URI uri = this.webhookUri;
        if (uri == null) {
            return;
        }
        String payload = buildPayload(
                "Voice Muted - " + target,
                COLOR_MUTE,
                field("Staff", staff, true),
                field("Duration", duration, true),
                field("Reason", reason, false)
        );
        post(uri, payload);
    }

    public void sendUnmute(String target, String staff, String reason) {
        URI uri = this.webhookUri;
        if (uri == null) {
            return;
        }
        String payload = buildPayload(
                "Voice Unmuted - " + target,
                COLOR_UNMUTE,
                field("Unmuted by", staff, true),
                field("Reason", reason, false)
        );
        post(uri, payload);
    }

    private void post(URI uri, String json) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenAccept(response -> {
                    int code = response.statusCode();
                    if (code < 200 || code >= 300) {
                        plugin.getLogger().warning("Discord webhook returned HTTP " + code);
                    }
                })
                .exceptionally(e -> {
                    plugin.getLogger().warning("Failed to send Discord webhook: " + e.getMessage());
                    return null;
                });
    }

    static String buildPayload(String title, int color, JsonObject... fields) {
        JsonObject embed = new JsonObject();
        embed.addProperty("title", title);
        embed.addProperty("color", color);
        embed.addProperty("timestamp", Instant.now().toString());

        JsonArray fieldArray = new JsonArray();
        for (JsonObject field : fields) {
            fieldArray.add(field);
        }
        embed.add("fields", fieldArray);

        JsonArray embeds = new JsonArray();
        embeds.add(embed);

        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());

        JsonObject root = new JsonObject();
        root.add("embeds", embeds);
        root.add("allowed_mentions", allowedMentions);
        return root.toString();
    }

    static JsonObject field(String name, String value, boolean inline) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("value", (value == null || value.isBlank()) ? "-" : value);
        obj.addProperty("inline", inline);
        return obj;
    }
}
