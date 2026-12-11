package me.pacotaco.laby;

import net.labymod.serverapi.integration.voicechat.VoiceChatPlayer;
import net.labymod.serverapi.integration.voicechat.model.VoiceChatMute;
import net.labymod.serverapi.server.bukkit.LabyModPlayer;
import net.labymod.serverapi.server.bukkit.LabyModProtocolService;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.util.Objects;

public class LabyVoiceManager {

    private final LabyMutePlugin plugin;

    public LabyVoiceManager(LabyMutePlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isVoiceReady(Player player) {
        return getVoicePlayer(player) != null;
    }

    public boolean isMuted(Player player) {
        VoiceChatPlayer voicePlayer = getVoicePlayer(player);
        return voicePlayer != null && voicePlayer.isMuted();
    }

    /** Applies or updates the LabyMod mute if it is missing or differs in reason/expiry. */
    public boolean applyMuteIfNeeded(Player player, String reason, Instant expiry) {
        VoiceChatPlayer voicePlayer = getVoicePlayer(player);
        if (voicePlayer == null) {
            return false;
        }

        boolean permanent = TimeUtil.isPermanent(expiry);
        long expectedEnd = permanent ? 0L : expiry.toEpochMilli();
        VoiceChatMute current = voicePlayer.getMute();
        if (current != null
                && current.isPermanent() == permanent
                && current.getEnd() == expectedEnd
                && Objects.equals(current.getReason(), reason)) {
            return true;
        }

        try {
            VoiceChatMute mute = permanent
                    ? VoiceChatMute.create(player.getUniqueId(), reason)
                    : VoiceChatMute.create(player.getUniqueId(), reason, expectedEnd);
            voicePlayer.mute(mute);
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("LabyMod mute failed for " + player.getName() + ": " + e.getMessage());
            return false;
        }
    }

    public void unmute(Player player) {
        VoiceChatPlayer voicePlayer = getVoicePlayer(player);
        if (voicePlayer == null) {
            return;
        }
        try {
            voicePlayer.unmute();
        } catch (Exception e) {
            plugin.getLogger().warning("LabyMod unmute failed for " + player.getName() + ": " + e.getMessage());
        }
    }

    private VoiceChatPlayer getVoicePlayer(Player player) {
        LabyModProtocolService service = LabyModProtocolService.get();
        if (service == null) {
            return null;
        }
        LabyModPlayer labyPlayer = service.getPlayer(player.getUniqueId());
        return labyPlayer != null ? labyPlayer.getIntegrationPlayer(VoiceChatPlayer.class) : null;
    }
}
