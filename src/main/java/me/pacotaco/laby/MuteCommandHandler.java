package me.pacotaco.laby;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public class MuteCommandHandler implements CommandExecutor, TabCompleter {

    private static final String STAFF_PERM = "labymute.use";
    private static final String ADMIN_PERM = "labymute.admin";
    private static final int MAX_REASON_LENGTH = 512;
    private static final int PAGE_SIZE = 8;
    private static final List<String> DURATION_PRESETS = List.of("10m", "30m", "1h", "1d", "7d", "30d", "perm");
    private static final Gson GSON = new Gson();

    private final LabyMutePlugin plugin;
    private final DatabaseManager db;
    private final LabyVoiceManager voice;
    private final DiscordWebhook discord;
    private final HttpClient mojangClient;

    public MuteCommandHandler(LabyMutePlugin plugin, DatabaseManager db,
                              LabyVoiceManager voice, DiscordWebhook discord) {
        this.plugin = plugin;
        this.db = db;
        this.voice = voice;
        this.discord = discord;
        this.mojangClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public void close() {
        mojangClient.shutdownNow();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = cmd.getName().toLowerCase();
        String perm = requiredPermission(name);
        if (perm != null && !sender.hasPermission(perm)) {
            sender.sendMessage("§cNo permission.");
            return true;
        }
        return switch (name) {
            case "labymute"   -> handleMute(sender, args);
            case "labyunmute" -> handleUnmute(sender, args);
            case "labyhist"   -> handleHistory(sender, args);
            case "labyprune"  -> handlePrune(sender, args);
            case "labyreload" -> handleReload(sender);
            default           -> false;
        };
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        String name = cmd.getName().toLowerCase();
        String perm = requiredPermission(name);
        if (perm != null && !sender.hasPermission(perm)) {
            return Collections.emptyList();
        }
        if (args.length == 1 && !name.equals("labyreload")) {
            return matchPrefix(onlinePlayerNames(sender), args[0]);
        }
        if (args.length == 2 && name.equals("labymute")) {
            return matchPrefix(DURATION_PRESETS, args[1]);
        }
        return Collections.emptyList();
    }

    private static String requiredPermission(String cmdName) {
        return switch (cmdName) {
            case "labyprune", "labyreload" -> ADMIN_PERM;
            case "labymute", "labyunmute", "labyhist" -> STAFF_PERM;
            default -> null;
        };
    }

    private boolean handleReload(CommandSender sender) {
        plugin.reload(sender);
        return true;
    }

    private boolean handleMute(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("§cUsage: /labymute <player> <duration|perm> <reason>");
            return true;
        }

        String reason = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim();
        if (reason.isEmpty()) {
            sender.sendMessage("§cA reason is required.");
            return true;
        }
        if (reason.length() > MAX_REASON_LENGTH) {
            sender.sendMessage("§cReason is too long (max " + MAX_REASON_LENGTH + " characters).");
            return true;
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String durationInput = args[1].toLowerCase();
        Instant expiry;
        boolean isPerm;
        if (durationInput.equals("perm")) {
            isPerm = true;
            expiry = TimeUtil.PERMANENT_EXPIRY;
        } else {
            expiry = TimeUtil.parseExpiry(durationInput, now);
            if (expiry == null) {
                sender.sendMessage("§cInvalid duration format (examples: 30m, 7d, 2w, perm).");
                return true;
            }
            Instant oneYearFromNow = now.atZone(ZoneOffset.UTC).plusYears(1).toInstant();
            if (!expiry.isBefore(oneYearFromNow)) {
                isPerm = true;
                expiry = TimeUtil.PERMANENT_EXPIRY;
                sender.sendMessage("§eNote: 1 year or more defaults to permanent.");
            } else {
                isPerm = false;
            }
        }

        Instant finalExpiry = expiry;
        String input = args[0];
        UUID inputUuid = tryParseUuid(input);
        Player onlineTarget = inputUuid != null ? Bukkit.getPlayer(inputUuid) : Bukkit.getPlayerExact(input);
        boolean onlineMode = plugin.isOnlineMode();
        String staffName = sender.getName();
        String displayTime = isPerm ? "Permanent" : durationInput;

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            UUID targetUuid;
            String targetName;
            String ipHash = null;

            if (onlineTarget != null) {
                targetUuid = onlineTarget.getUniqueId();
                targetName = onlineTarget.getName();
                ipHash = plugin.getOnlineIpHash(targetUuid);
            } else if (inputUuid != null) {
                targetUuid = inputUuid;
                String knownName = db.findKnownName(inputUuid);
                targetName = knownName != null ? knownName : "Unknown";
            } else {
                if (!input.matches("[A-Za-z0-9_]{1,16}")) {
                    runSync(() -> sender.sendMessage("§cInvalid player name '" + input + "'."));
                    return;
                }
                UUID knownUuid = db.findKnownUuid(input);
                if (knownUuid != null) {
                    targetUuid = knownUuid;
                    targetName = input;
                } else if (!onlineMode) {
                    targetUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + input).getBytes(StandardCharsets.UTF_8));
                    targetName = input;
                } else {
                    MojangLookup lookup = fetchMojangProfile(input);
                    if (lookup.status() == MojangStatus.NOT_FOUND) {
                        runSync(() -> sender.sendMessage("§cPlayer '" + input + "' not found."));
                        return;
                    }
                    if (lookup.status() == MojangStatus.ERROR) {
                        runSync(() -> sender.sendMessage("§cCould not reach Mojang API — try again or pass the player's UUID."));
                        return;
                    }
                    targetUuid = lookup.uuid();
                    targetName = lookup.name();
                }
            }

            if (!db.createMute(targetUuid, targetName, staffName, reason, finalExpiry, now, ipHash)) {
                runSync(() -> sender.sendMessage("§cDatabase error while saving mute."));
                return;
            }

            UUID finalTargetUuid = targetUuid;
            String finalTargetName = targetName;
            String staffMsg = "§c" + staffName + " §7Laby-muted §c" + finalTargetName
                    + " §7(§c" + displayTime + "§7): §c" + reason;
            db.publishSyncEvent(plugin.getServerId(), staffMsg);

            runSync(() -> {
                if (onlineTarget != null && onlineTarget.isOnline()) {
                    boolean applied = voice.applyMuteIfNeeded(onlineTarget, reason, finalExpiry);
                    if (applied) {
                        plugin.markMuted(finalTargetUuid);
                    } else {
                        plugin.markMuteNotified(finalTargetUuid);
                        sender.sendMessage("§8[§6LabyMute§8] §7Note: §f" + finalTargetName
                                + " §7is not using LabyMod voice chat — mute saved to DB.");
                    }
                    onlineTarget.sendMessage("§cYou have been muted from LabyMod VoiceChat for: §f" + reason);
                }
                plugin.notifyStaff(staffMsg);
            });

            discord.sendMute(finalTargetName, staffName, displayTime, reason);
        });
        return true;
    }

    private boolean handleUnmute(CommandSender sender, String[] args) {
        if (args.length < 1) {
            sender.sendMessage("§cUsage: /labyunmute <player> [reason]");
            return true;
        }

        String unmuteReason = args.length > 1
                ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim()
                : "No reason specified";
        if (unmuteReason.length() > MAX_REASON_LENGTH) {
            sender.sendMessage("§cReason is too long (max " + MAX_REASON_LENGTH + " characters).");
            return true;
        }

        String input = args[0];
        UUID inputUuid = tryParseUuid(input);
        Player onlineTarget = inputUuid != null ? Bukkit.getPlayer(inputUuid) : Bukkit.getPlayerExact(input);
        UUID resolvedUuid = onlineTarget != null ? onlineTarget.getUniqueId() : inputUuid;
        String onlineIpHash = onlineTarget != null ? plugin.getOnlineIpHash(onlineTarget.getUniqueId()) : null;
        boolean onlineMode = plugin.isOnlineMode();
        String staffName = sender.getName();

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            DatabaseManager.UnmuteResult result = db.unmute(resolvedUuid, input, staffName, unmuteReason);

            // Offline username change fallback: resolve via Mojang API if name lookup found no active mute
            if (result.status() == DatabaseManager.UnmuteStatus.NOT_MUTED
                    && resolvedUuid == null
                    && onlineMode
                    && input.matches("[A-Za-z0-9_]{1,16}")) {
                MojangLookup lookup = fetchMojangProfile(input);
                if (lookup.status() == MojangStatus.FOUND) {
                    result = db.unmute(lookup.uuid(), lookup.name(), staffName, unmuteReason);
                }
            }

            DatabaseManager.UnmuteResult finalResult = result;
            switch (finalResult.status()) {
                case NOT_MUTED -> {
                    DatabaseManager.ActiveMute linked = (onlineTarget != null && onlineIpHash != null)
                            ? db.getActiveMuteByIpHash(onlineIpHash, onlineTarget.getUniqueId())
                            : null;
                    runSync(() -> sender.sendMessage(linked != null
                            ? "§cTarget has no direct mute, but is linked to §f" + linked.targetName() + "§c. Unmute that account instead."
                            : "§cTarget is not currently laby-muted."));
                }
                case ERROR -> runSync(() -> sender.sendMessage("§cDatabase error while attempting to unmute."));
                case UNMUTED -> {
                    String staffMsg = "§c" + staffName + " §7Laby-unmuted §c" + finalResult.displayName();
                    db.publishSyncEvent(plugin.getServerId(), staffMsg);
                    runSync(() -> {
                        if (onlineTarget != null && onlineTarget.isOnline()) {
                            plugin.markUnmuted(onlineTarget.getUniqueId());
                            voice.unmute(onlineTarget);
                            onlineTarget.sendMessage("§aYour LabyMod VoiceChat mute has been lifted.");
                        }
                        plugin.notifyStaff(staffMsg);
                    });
                    discord.sendUnmute(finalResult.displayName(), staffName, unmuteReason);
                }
            }
        });
        return true;
    }

    private boolean handleHistory(CommandSender sender, String[] args) {
        if (args.length < 1) {
            sender.sendMessage("§cUsage: /labyhist <player> [page]");
            return true;
        }

        String target = args[0];
        int page = 1;
        if (args.length >= 2) {
            try {
                page = Math.max(1, Integer.parseInt(args[1]));
            } catch (NumberFormatException ignored) {
                page = 1;
            }
        }

        int finalPage = page;
        UUID inputUuid = tryParseUuid(target);
        Player onlineTarget = inputUuid != null ? Bukkit.getPlayer(inputUuid) : Bukkit.getPlayerExact(target);
        UUID onlineUuid = onlineTarget != null ? onlineTarget.getUniqueId() : null;
        String onlineName = onlineTarget != null ? onlineTarget.getName() : null;
        String onlineIpHash = onlineUuid != null ? plugin.getOnlineIpHash(onlineUuid) : null;
        String lookupKey = onlineUuid != null ? onlineUuid.toString() : target;

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            DatabaseManager.HistoryPage history = db.getHistory(lookupKey, finalPage, PAGE_SIZE);
            if (history == null) {
                runSync(() -> sender.sendMessage("§cDatabase error while loading history."));
                return;
            }

            DatabaseManager.ActiveMute activeIpMute = (finalPage == 1 && onlineUuid != null && onlineIpHash != null)
                    ? db.getActiveMuteByIpHash(onlineIpHash, onlineUuid)
                    : null;

            if (history.total() == 0 && activeIpMute == null) {
                runSync(() -> sender.sendMessage("§cNo history found for " + target + "."));
                return;
            }
            if (history.total() > 0 && history.entries().isEmpty()) {
                int maxPage = (int) Math.ceil((double) history.total() / PAGE_SIZE);
                runSync(() -> sender.sendMessage("§cPage " + finalPage + " does not exist. Max page: " + maxPage + "."));
                return;
            }

            String displayName = history.total() > 0 ? history.displayName() : (onlineName != null ? onlineName : target);
            List<String> lines = formatHistory(displayName, history, activeIpMute, finalPage);
            runSync(() -> lines.forEach(sender::sendMessage));
        });
        return true;
    }

    private boolean handlePrune(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /labyprune <player> <id>");
            return true;
        }

        int entryId;
        try {
            entryId = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§cInvalid ID — must be a positive number.");
            return true;
        }
        if (entryId <= 0) {
            sender.sendMessage("§cInvalid ID — must be a positive number.");
            return true;
        }

        String target = args[0];
        UUID inputUuid = tryParseUuid(target);
        Player onlineTarget = inputUuid != null ? Bukkit.getPlayer(inputUuid) : Bukkit.getPlayerExact(target);
        String lookupKey = onlineTarget != null ? onlineTarget.getUniqueId().toString() : target;
        String staffName = sender.getName();

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            int result = db.pruneEntry(entryId, lookupKey);
            if (result > 0) {
                String staffMsg = "§c" + staffName + " §7pruned LabyMute entry §c#" + entryId + " §7for §c" + target;
                db.publishSyncEvent(plugin.getServerId(), staffMsg);
                runSync(() -> plugin.notifyStaff(staffMsg));
            } else if (result == 0) {
                runSync(() -> sender.sendMessage("§cNo entry found for #" + entryId));
            } else {
                runSync(() -> sender.sendMessage("§cDatabase error while attempting to prune #" + entryId));
            }
        });
        return true;
    }

    private List<String> formatHistory(String displayName, DatabaseManager.HistoryPage history,
                                       DatabaseManager.ActiveMute activeIpMute, int page) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        List<String> lines = new ArrayList<>();
        lines.add("§2§lLabyMod History: §a" + displayName + " §7(" + history.total() + " entries)");

        if (activeIpMute != null) {
            String status = TimeUtil.isPermanent(activeIpMute.expiry())
                    ? "§4[Permanent]"
                    : "§c[Active] §8(§e" + TimeUtil.formatDuration(now, activeIpMute.expiry()) + " left§8)";
            lines.add("§8§m--------------------------------------\n"
                    + "§cCurrently muted (linked to §f" + activeIpMute.targetName() + "§c)  " + status + "\n"
                    + "§7Staff: §f" + activeIpMute.staffName() + "\n"
                    + "§7Reason: §f" + activeIpMute.reason());
        }

        for (DatabaseManager.MuteRecord entry : history.entries()) {
            String status;
            String remaining = "";
            if (entry.unmutedBy() != null) {
                status = entry.unmutedBy().startsWith("Overwritten") ? "§c[Overwritten]" : "§7[Unmuted]";
            } else if (TimeUtil.isPermanent(entry.expiry())) {
                status = "§4[Permanent]";
            } else if (!now.isBefore(entry.expiry())) {
                status = "§8[Expired]";
            } else {
                status = "§c[Active]";
                remaining = " §8(§e" + TimeUtil.formatDuration(now, entry.expiry()) + " left§8)";
            }

            String dateStr = TimeUtil.formatTimestamp(entry.createdAt(), plugin.getDisplayZone());
            String ageStr = TimeUtil.formatDuration(entry.createdAt(), now) + " ago";

            StringBuilder block = new StringBuilder();
            block.append("§8§m--------------------------------------\n")
                 .append("§6ID: #").append(entry.id()).append("  ").append(status).append(remaining)
                 .append(" §7Staff: ").append(entry.staffName()).append("\n")
                 .append("§7Reason: §f").append(entry.reason()).append("\n")
                 .append("§7Date: §f").append(dateStr).append(" §8(").append(ageStr).append(")");

            if (!TimeUtil.isPermanent(entry.expiry())) {
                block.append("\n§7Length: §f").append(TimeUtil.formatDuration(entry.createdAt(), entry.expiry()));
            }
            if (entry.unmutedBy() != null && !entry.unmutedBy().startsWith("Overwritten")) {
                block.append("\n§7Unmuted by: §f").append(entry.unmutedBy());
                if (entry.unmuteReason() != null && !entry.unmuteReason().isBlank()) {
                    block.append(" §8(§7").append(entry.unmuteReason()).append("§8)");
                }
            }
            lines.add(block.toString());
        }

        lines.add("§8§m--------------------------------------");
        if ((long) page * PAGE_SIZE < history.total()) {
            lines.add("§7View more: §f/labyhist " + displayName + " " + (page + 1));
        }
        return lines;
    }

    private enum MojangStatus { FOUND, NOT_FOUND, ERROR }

    private record MojangLookup(MojangStatus status, UUID uuid, String name) {}

    private MojangLookup fetchMojangProfile(String username) {
        try {
            String encoded = URLEncoder.encode(username, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.mojang.com/users/profiles/minecraft/" + encoded))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = mojangClient.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code == 204 || code == 404) {
                return new MojangLookup(MojangStatus.NOT_FOUND, null, null);
            }
            if (code != 200) {
                return new MojangLookup(MojangStatus.ERROR, null, null);
            }
            JsonObject json = GSON.fromJson(response.body(), JsonObject.class);
            if (json == null || !json.has("id") || !json.has("name")) {
                return new MojangLookup(MojangStatus.ERROR, null, null);
            }
            String rawId = json.get("id").getAsString();
            String canonicalName = json.get("name").getAsString();
            UUID uuid = UUID.fromString(rawId.replaceFirst(
                    "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)",
                    "$1-$2-$3-$4-$5"));
            return new MojangLookup(MojangStatus.FOUND, uuid, canonicalName);
        } catch (Exception e) {
            return new MojangLookup(MojangStatus.ERROR, null, null);
        }
    }

    private static UUID tryParseUuid(String input) {
        try {
            return UUID.fromString(input);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void runSync(Runnable task) {
        plugin.runSync(task);
    }

    private static List<String> onlinePlayerNames(CommandSender sender) {
        Player viewer = (sender instanceof Player p) ? p : null;
        List<String> names = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (viewer == null || viewer.canSee(p)) {
                names.add(p.getName());
            }
        }
        return names;
    }

    private static List<String> matchPrefix(List<String> options, String prefix) {
        String lower = prefix.toLowerCase();
        List<String> matches = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase().startsWith(lower)) {
                matches.add(option);
            }
        }
        return matches;
    }
}
