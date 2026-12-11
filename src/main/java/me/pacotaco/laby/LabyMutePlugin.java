package me.pacotaco.laby;

import net.labymod.serverapi.server.bukkit.event.LabyModInstalledAddonsUpdateEvent;
import net.labymod.serverapi.server.bukkit.event.LabyModPlayerJoinEvent;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class LabyMutePlugin extends JavaPlugin implements Listener {

    private static final String[] COMMANDS = {"labymute", "labyunmute", "labyhist", "labyprune", "labyreload"};
    private static final String STAFF_PERM = "labymute.use";

    private final String serverId = UUID.randomUUID().toString();
    private DatabaseManager db;
    private LabyVoiceManager voice;
    private DiscordWebhook discord;
    private MuteCommandHandler commandHandler;
    private volatile ZoneId displayZone = ZoneOffset.UTC;
    private volatile boolean onlineMode = true;
    private volatile IpHasher ipHasher;

    private final Set<UUID> activeMutes = ConcurrentHashMap.newKeySet();
    private final Set<UUID> muteNotified = ConcurrentHashMap.newKeySet();
    private final Set<UUID> initialSyncDone = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String> onlineIpHashes = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerMutationSeq = new ConcurrentHashMap<>();
    private final AtomicLong mutationSeq = new AtomicLong(0);
    private final AtomicLong lastSyncEventId = new AtomicLong(-1);
    private final AtomicBoolean syncing = new AtomicBoolean(false);
    private final AtomicBoolean warnedLoopback = new AtomicBoolean(false);

    @Override
    public void onEnable() {
        saveDefaultConfig();
        displayZone = parseDisplayZone(null);
        onlineMode = getConfig().getBoolean("online-mode", true);
        ipHasher = loadOrCreateHasher();

        db = new DatabaseManager(this);
        voice = new LabyVoiceManager(this);
        discord = new DiscordWebhook(this);
        discord.configure(
                getConfig().getBoolean("discord.enabled", false),
                getConfig().getString("discord.webhook-url", "")
        );
        commandHandler = new MuteCommandHandler(this, db, voice, discord);

        if (db.connect(readDbConfig())) {
            lastSyncEventId.set(db.getLatestSyncEventId());
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            cacheIpHash(player);
        }

        for (String name : COMMANDS) {
            PluginCommand cmd = getCommand(name);
            if (cmd != null) {
                cmd.setExecutor(commandHandler);
                cmd.setTabCompleter(commandHandler);
            } else {
                getLogger().severe("Command '/" + name + "' is missing from plugin.yml.");
            }
        }

        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::syncTick, 40L, 40L);
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, db::expireFinishedMutes, 1200L, 1200L);

        getLogger().info("LabyMute v" + getDescription().getVersion() + " enabled.");
    }

    @Override
    public void onDisable() {
        Bukkit.getScheduler().cancelTasks(this);
        activeMutes.clear();
        muteNotified.clear();
        initialSyncDone.clear();
        onlineIpHashes.clear();
        playerMutationSeq.clear();
        if (commandHandler != null) {
            commandHandler.close();
        }
        if (discord != null) {
            discord.close();
        }
        if (db != null) {
            db.close();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        cacheIpHash(event.getPlayer());
    }

    @EventHandler
    public void onLabyModJoin(LabyModPlayerJoinEvent event) {
        enforceMuteForPlayer(event.labyModPlayer().getPlayer());
    }

    @EventHandler
    public void onLabyModAddonsUpdate(LabyModInstalledAddonsUpdateEvent event) {
        enforceMuteForPlayer(event.labyModPlayer().getPlayer());
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        activeMutes.remove(uuid);
        muteNotified.remove(uuid);
        initialSyncDone.remove(uuid);
        onlineIpHashes.remove(uuid);
        playerMutationSeq.remove(uuid);
    }

    public void reload(CommandSender sender) {
        reloadConfig();
        displayZone = parseDisplayZone(sender);
        onlineMode = getConfig().getBoolean("online-mode", true);
        ipHasher = loadOrCreateHasher();
        discord.configure(
                getConfig().getBoolean("discord.enabled", false),
                getConfig().getString("discord.webhook-url", "")
        );
        DatabaseManager.DbConfig dbConfig = readDbConfig();

        for (Player player : Bukkit.getOnlinePlayers()) {
            cacheIpHash(player);
        }

        sender.sendMessage("§8[§6LabyMute§8] §7Reloading configuration and reconnecting to MySQL...");
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            boolean connected = db.connect(dbConfig);
            if (connected) {
                lastSyncEventId.set(db.getLatestSyncEventId());
            }
            runSync(() -> sender.sendMessage(connected
                    ? "§8[§6LabyMute§8] §aConfiguration reloaded and database reconnected."
                    : "§8[§6LabyMute§8] §cReconnect failed — continuing with previous connection."));
        });
    }

    public ZoneId getDisplayZone() {
        return displayZone;
    }

    public boolean isOnlineMode() {
        return onlineMode;
    }

    String getServerId() {
        return serverId;
    }

    void notifyStaff(String message) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission(STAFF_PERM)) {
                p.sendMessage(message);
            }
        }
        Bukkit.getConsoleSender().sendMessage(ChatColor.stripColor(message));
    }

    void runSync(Runnable task) {
        if (isEnabled()) {
            Bukkit.getScheduler().runTask(this, task);
        }
    }

    String getOnlineIpHash(UUID uuid) {
        return onlineIpHashes.get(uuid);
    }

    void markMuted(UUID uuid) {
        playerMutationSeq.put(uuid, mutationSeq.incrementAndGet());
        activeMutes.add(uuid);
        muteNotified.add(uuid);
    }

    void markMuteNotified(UUID uuid) {
        muteNotified.add(uuid);
    }

    void markUnmuted(UUID uuid) {
        playerMutationSeq.put(uuid, mutationSeq.incrementAndGet());
        activeMutes.remove(uuid);
        muteNotified.remove(uuid);
    }

    private void enforceMuteForPlayer(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        String ipHash = onlineIpHashes.get(uuid);
        if (ipHash == null) {
            ipHash = cacheIpHash(player);
        }

        long startSeq = mutationSeq.get();
        String finalIpHash = ipHash;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            DatabaseManager.ActiveMute mute = db.getActiveMute(uuid, finalIpHash);
            runSync(() -> {
                if (!player.isOnline()) {
                    return;
                }
                Long lastMut = playerMutationSeq.get(uuid);
                if (lastMut != null && lastMut > startSeq) {
                    return;
                }
                if (mute == null) {
                    initialSyncDone.add(uuid);
                } else if (voice.applyMuteIfNeeded(player, mute.reason(), mute.expiry())) {
                    activeMutes.add(uuid);
                    initialSyncDone.add(uuid);
                }
            });
        });
    }

    private void syncTick() {
        if (!syncing.compareAndSet(false, true)) {
            return;
        }

        long syncStartSeq = mutationSeq.get();
        List<UUID> online = new ArrayList<>();
        Set<String> ipHashes = new HashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            online.add(uuid);
            String hash = onlineIpHashes.get(uuid);
            if (hash != null) {
                ipHashes.add(hash);
            }
        }

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                // 1. Poll cross-server staff broadcasts (runs even when 0 players are online)
                List<String> remoteBroadcasts = new ArrayList<>();
                long cursor = lastSyncEventId.get();
                if (cursor < 0) {
                    long latest = db.getLatestSyncEventId();
                    if (latest >= 0) {
                        lastSyncEventId.set(latest);
                    }
                } else {
                    List<DatabaseManager.SyncEvent> events = db.pollSyncEvents(cursor);
                    if (events != null && !events.isEmpty()) {
                        long maxId = cursor;
                        for (DatabaseManager.SyncEvent event : events) {
                            if (event.id() > maxId) {
                                maxId = event.id();
                            }
                            if (!serverId.equals(event.serverId())) {
                                remoteBroadcasts.add(event.message());
                            }
                        }
                        lastSyncEventId.set(maxId);
                    }
                }

                // 2. Poll active mutes for online players (fail-closed if null)
                Map<UUID, DatabaseManager.ActiveMute> byUuid = null;
                Map<String, DatabaseManager.ActiveMute> byIp = null;
                if (!online.isEmpty()) {
                    List<DatabaseManager.ActiveMute> activeList = db.getActiveMutesForOnline(online, ipHashes);
                    if (activeList != null) {
                        byUuid = new HashMap<>();
                        byIp = new HashMap<>();
                        for (DatabaseManager.ActiveMute mute : activeList) {
                            byUuid.put(mute.uuid(), mute);
                            if (mute.ipHash() != null) {
                                byIp.merge(mute.ipHash(), mute,
                                        (existing, incoming) -> incoming.expiry().isAfter(existing.expiry()) ? incoming : existing);
                            }
                        }
                        for (UUID uuid : online) {
                            DatabaseManager.ActiveMute direct = byUuid.get(uuid);
                            String ipHash = onlineIpHashes.get(uuid);
                            if (direct != null && direct.ipHash() == null && ipHash != null) {
                                db.stampIpHash(uuid, ipHash);
                            }
                        }
                    }
                }

                if (remoteBroadcasts.isEmpty() && byUuid == null) {
                    syncing.set(false);
                    return;
                }
                if (!isEnabled()) {
                    syncing.set(false);
                    return;
                }

                Map<UUID, DatabaseManager.ActiveMute> finalByUuid = byUuid;
                Map<String, DatabaseManager.ActiveMute> finalByIp = byIp;
                Bukkit.getScheduler().runTask(this, () -> {
                    try {
                        for (String msg : remoteBroadcasts) {
                            notifyStaff(msg);
                        }
                        if (finalByUuid == null) {
                            return;
                        }
                        for (UUID uuid : online) {
                            Long lastMut = playerMutationSeq.get(uuid);
                            if (lastMut != null && lastMut > syncStartSeq) {
                                continue;
                            }
                            Player player = Bukkit.getPlayer(uuid);
                            if (player == null || !player.isOnline()) {
                                continue;
                            }

                            DatabaseManager.ActiveMute mute = finalByUuid.get(uuid);
                            if (mute == null) {
                                String ipHash = onlineIpHashes.get(uuid);
                                if (ipHash != null) {
                                    mute = finalByIp.get(ipHash);
                                }
                            }

                            boolean wasTracked = activeMutes.contains(uuid);
                            if (mute != null) {
                                if (voice.isVoiceReady(player) && voice.applyMuteIfNeeded(player, mute.reason(), mute.expiry())) {
                                    activeMutes.add(uuid);
                                    if (!wasTracked && initialSyncDone.contains(uuid) && muteNotified.add(uuid)) {
                                        player.sendMessage("§cYou have been muted from LabyMod VoiceChat for: §f" + mute.reason());
                                    }
                                    initialSyncDone.add(uuid);
                                }
                            } else {
                                muteNotified.remove(uuid);
                                if (activeMutes.remove(uuid) || voice.isMuted(player)) {
                                    voice.unmute(player);
                                    if (wasTracked) {
                                        player.sendMessage("§aYour LabyMod VoiceChat mute has been lifted.");
                                    }
                                }
                                initialSyncDone.add(uuid);
                            }
                        }
                    } finally {
                        syncing.set(false);
                    }
                });
            } catch (Exception e) {
                syncing.set(false);
                getLogger().severe("Error during mute sync: " + e.getMessage());
            }
        });
    }

    private String cacheIpHash(Player player) {
        InetSocketAddress socketAddr = player.getAddress();
        if (socketAddr == null || socketAddr.getAddress() == null) {
            return null;
        }
        InetAddress addr = socketAddr.getAddress();
        if (addr.isLoopbackAddress()) {
            if (warnedLoopback.compareAndSet(false, true)) {
                getLogger().warning("Detected loopback player IP (" + addr.getHostAddress()
                        + "). Skipping IP hashing — enable bungeecord/IP-forwarding if behind a proxy.");
            }
            return null;
        }
        String hash = ipHasher.hash(addr.getHostAddress());
        if (hash != null) {
            onlineIpHashes.put(player.getUniqueId(), hash);
        }
        return hash;
    }

    private DatabaseManager.DbConfig readDbConfig() {
        return new DatabaseManager.DbConfig(
                getConfig().getString("mysql.host", "localhost"),
                getConfig().getInt("mysql.port", 3306),
                getConfig().getString("mysql.database", "voicemute"),
                getConfig().getString("mysql.username", "root"),
                getConfig().getString("mysql.password", ""),
                getConfig().getBoolean("mysql.ssl", false)
        );
    }

    private IpHasher loadOrCreateHasher() {
        String secret = getConfig().getString("ip-hash-secret", "");
        if (secret == null || secret.isBlank()) {
            secret = IpHasher.generateSecret();
            getConfig().set("ip-hash-secret", secret);
            persistSecretPreservingComments(secret);
            getLogger().info("Generated new ip-hash-secret in config.yml. Copy this value to all servers on your network.");
        }
        return new IpHasher(secret);
    }

    private void persistSecretPreservingComments(String secret) {
        Path configPath = getDataFolder().toPath().resolve("config.yml");
        try {
            if (Files.exists(configPath)) {
                String content = Files.readString(configPath, StandardCharsets.UTF_8);
                String updated = content.replaceFirst("(?m)^ip-hash-secret:.*$", "ip-hash-secret: \"" + secret + "\"");
                if (!updated.equals(content)) {
                    Files.writeString(configPath, updated, StandardCharsets.UTF_8);
                    return;
                }
            }
        } catch (IOException ignored) {
            // Fall back to Bukkit saveConfig below
        }
        saveConfig();
    }

    private ZoneId parseDisplayZone(CommandSender notify) {
        String configured = getConfig().getString("timezone");
        if (configured == null || configured.isBlank()) {
            configured = getConfig().getString("display-timezone", "UTC");
        }
        try {
            return ZoneId.of(configured);
        } catch (DateTimeException e) {
            String warning = "Invalid timezone '" + configured + "' in config.yml — falling back to UTC.";
            getLogger().warning(warning);
            if (notify != null) {
                notify.sendMessage("§8[§6LabyMute§8] §e" + warning);
            }
            return ZoneOffset.UTC;
        }
    }
}
