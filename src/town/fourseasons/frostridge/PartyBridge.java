package town.fourseasons.frostridge;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.Indyuce.mmocore.MMOCore;
import net.Indyuce.mmocore.api.player.PlayerData;
import net.Indyuce.mmocore.party.AbstractParty;
import net.Indyuce.mmocore.party.provided.MMOCorePartyModule;
import net.Indyuce.mmocore.party.provided.Party;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Reads the server's existing MMOCore party; it never creates or changes one. */
public final class PartyBridge {
    private final JavaPlugin plugin;
    private final MMOCore core;

    public PartyBridge(JavaPlugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        Plugin installed = plugin.getServer().getPluginManager().getPlugin("MMOCore");
        if (!(installed instanceof MMOCore mmocore) || !installed.isEnabled()) {
            throw new IllegalStateException("MMOCore 未启用，无法读取真实队伍。请检查服务器启动日志。");
        }
        core = mmocore;
        checkDependencies();
    }

    /**
     * Called on the main server thread when entering a dungeon for the first time.
     * The controller must reserve these member UUIDs until the instance closes:
     * native MMOCore removes players from parties when they disconnect.
     */
    public PartySnapshot snapshot(Player player) {
        Objects.requireNonNull(player, "player");
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("副本队伍读取必须在服务器主线程执行。");
        }
        if (!player.isOnline()) {
            throw new IllegalStateException("玩家已离线，无法进入副本。");
        }
        checkDependencies();
        try {
            if (!PlayerData.has(player)) {
                throw new IllegalStateException("MMOCore 玩家数据尚未加载，请稍后再进入副本。");
            }
            PlayerData data = PlayerData.get(player);
            if (data == null || !data.isSessionReady()) {
                throw new IllegalStateException("MMOCore 玩家数据尚未准备完成，请稍后再进入副本。");
            }
            AbstractParty existing = data.getParty();
            if (existing == null) {
                UUID id = player.getUniqueId();
                return new PartySnapshot("solo:" + id, id, Set.of(id));
            }
            if (!(existing instanceof Party nativeParty)) {
                throw new IllegalStateException("当前队伍来源为 " + existing.getClass().getSimpleName()
                        + "，此副本入口只支持服务器现有的 MMOCore 原生队伍。");
            }
            return nativeSnapshot(nativeParty, player.getUniqueId());
        } catch (LinkageError error) {
            throw new IllegalStateException("MMOCore 队伍 API 与副本插件不兼容；本插件按服务器 MMOCore 1.13.1 编译。", error);
        } catch (RuntimeException error) {
            if (error instanceof IllegalStateException) {
                throw error;
            }
            throw new IllegalStateException("读取 MMOCore 队伍失败，请检查日志中的具体错误。", error);
        }
    }

    private void checkDependencies() {
        if (MMOCore.plugin != core || !core.isEnabled()) {
            throw new IllegalStateException("MMOCore 已停止或被重新加载，请恢复插件后再进入副本。");
        }
        Plugin mythicLib = plugin.getServer().getPluginManager().getPlugin("MythicLib");
        if (mythicLib == null || !mythicLib.isEnabled()) {
            throw new IllegalStateException("MythicLib 未启用，无法读取 MMOCore 队伍。");
        }
        if (!(core.partyModule instanceof MMOCorePartyModule)) {
            throw new IllegalStateException("MMOCore 没有启用原生队伍模块；需要服务器现有的 party-plugin: MMOCORE 配置。");
        }
    }

    // Package visibility allows a regression probe to exercise the actual Party type.
    static PartySnapshot nativeSnapshot(Party party, UUID entrant) {
        UUID partyId = party.getUniqueId();
        PlayerData owner = party.getOwner();
        if (partyId == null || owner == null || owner.getUniqueId() == null) {
            throw new IllegalStateException("MMOCore 队伍缺少队伍 ID 或队长信息，请重新建立队伍。");
        }
        LinkedHashSet<UUID> members = new LinkedHashSet<>();
        for (PlayerData member : party.getMembers()) {
            if (member == null || member.getUniqueId() == null || !members.add(member.getUniqueId())) {
                throw new IllegalStateException("MMOCore 队伍成员数据无效，请重新建立队伍。");
            }
        }
        if (!members.contains(entrant) || !members.contains(owner.getUniqueId())
                || members.size() != party.countMembers()) {
            throw new IllegalStateException("MMOCore 队伍成员与队长信息不一致，请稍后重试。");
        }
        return new PartySnapshot("mmocore:" + partyId, owner.getUniqueId(), members);
    }

    public record PartySnapshot(String key, UUID leader, Set<UUID> members) {
        public PartySnapshot {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(leader, "leader");
            Objects.requireNonNull(members, "members");
            if (key.isBlank() || members.isEmpty() || !members.contains(leader)) {
                throw new IllegalArgumentException("队伍快照缺少队长或成员。");
            }
            members = Collections.unmodifiableSet(new LinkedHashSet<>(members));
        }
    }
}
