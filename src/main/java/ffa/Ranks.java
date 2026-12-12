package ffa;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scoreboard.Scoreboard;

final class Ranks implements Listener {
    private static final byte[] HASH = HexFormat.of().parseHex("7D8C0B78049BDA89B36F7957AD69A0D12C52987B");
    private static final UUID PACK = UUID.nameUUIDFromBytes(HASH);
    private static final String URL = "https://raw.githubusercontent.com/zakirovaskhat9-blip/ffa-/82b0053a85654826bc5ffc9bed0aeac5e324bffd/rank-icons.zip";
    private final NamespacedKey override;
    private final Predicate<Player> authenticated;
    private final Set<UUID> icons = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Rank> active = new ConcurrentHashMap<>();

    enum Rank {
        STRONG("Сильный", 0x72ED52, "a", "»"),
        PRIME("PRIME", 0xFFCA32, "b", "★"),
        MONSTER("MONSTER", 0xFF4747, "c", "♦"),
        JRMOD("Младший модер", 0x60E9FF, "d", "◇"),
        MOD("Модер", 0x519BFF, "e", "◆"),
        MEDIA("Медиа", 0xFF75B9, "b", "★"),
        CREATOR("Создатель", 0xD778FF, "f", "♛");

        final Component plain;
        final Component styled;

        Rank(String title, int rgb, String glyph, String symbol) {
            var color = TextColor.color(rgb);
            var label = Component.text(" " + title, color)
                    .append(Component.text(" | ", TextColor.color(0xAAAAAA)));
            plain = Component.text(symbol, color).append(label);
            styled = Component.empty().append(Component.text(glyph, color).font(Key.key("ltffa:rank"))).append(label);
        }

        static Rank automatic(int kills, int deaths) {
            double ratio = kills / (double) Math.max(1, deaths);
            if (ratio >= 5) return MONSTER;
            if (ratio >= 2) return PRIME;
            if (ratio >= 1.5) return STRONG;
            return null;
        }

        String team() { return "lt_" + name(); }
    }

    Ranks(Arena arena, Predicate<Player> authenticated) {
        this.authenticated = authenticated;
        override = new NamespacedKey(arena, "manual_rank");
        Bukkit.getPluginManager().registerEvents(this, arena);
        Objects.requireNonNull(arena.getCommand("rank")).setExecutor(this::command);
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        event.getPlayer().addResourcePack(PACK, URL, HASH, "Значки рангов LTFFA", false);
    }

    @EventHandler
    public void pack(PlayerResourcePackStatusEvent event) {
        if (!event.getID().equals(PACK)) return;
        UUID id = event.getPlayer().getUniqueId();
        if (event.getStatus() == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) icons.add(id);
        else icons.remove(id);
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        active.remove(id);
        icons.remove(id);
    }

    private java.util.function.Consumer<Player> changed;

    void onChange(java.util.function.Consumer<Player> listener) { changed = listener; }

    Rank resolve(Player player) {
        String manual = player.getPersistentDataContainer().get(override, PersistentDataType.STRING);
        if (manual != null) return Rank.valueOf(manual);
        return Rank.automatic(player.getStatistic(Statistic.PLAYER_KILLS), player.getStatistic(Statistic.DEATHS));
    }

    void refresh(Map<UUID, Scoreboard> boards) {
        Map<String, Rank> names = new HashMap<>();
        active.keySet().retainAll(boards.keySet());
        for (UUID id : boards.keySet()) {
            Player player = Bukkit.getPlayer(id);
            if (player == null) continue;
            Rank rank = resolve(player);
            if (rank == null) active.remove(id);
            else {
                active.put(id, rank);
                names.put(player.getName(), rank);
            }
        }
        boards.forEach((viewer, board) -> {
            for (Rank rank : Rank.values()) {
                var team = board.getTeam(rank.team());
                if (team == null) team = board.registerNewTeam(rank.team());
                Component prefix = icons.contains(viewer) ? rank.styled : rank.plain;
                if (!prefix.equals(team.prefix())) team.prefix(prefix);
                for (String name : team.getEntries()) {
                    if (names.get(name) != rank) team.removeEntry(name);
                }
            }
            names.forEach((name, rank) -> {
                var team = board.getTeam(rank.team());
                if (!team.hasEntry(name)) team.addEntry(name);
            });
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void chat(AsyncChatEvent event) {
        Rank rank = active.get(event.getPlayer().getUniqueId());
        if (rank == null) return;
        var original = event.renderer();
        event.renderer((sender, name, message, viewer) -> {
            Component prefix = viewer instanceof Player p && icons.contains(p.getUniqueId())
                    ? rank.styled : rank.plain;
            return original.render(sender, Component.empty().append(prefix).append(name), message, viewer);
        });
    }

    private boolean command(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) && !(sender instanceof RemoteConsoleCommandSender)
                && !(sender instanceof Player p && authenticated.test(p) && resolve(p) == Rank.CREATOR)) {
            sender.sendMessage("Выдавать ранги могут создатель и консоль.");
            return true;
        }
        if (args.length != 2) return false;
        Player target = Bukkit.getOnlinePlayers().stream()
                .filter(player -> player.getName().equalsIgnoreCase(args[0]))
                .findFirst().orElse(null);
        if (target == null) {
            sender.sendMessage("Игрок «" + args[0] + "» не найден. Укажи полный игровой ник без префикса.");
            if (!(sender instanceof Player)) {
                var names = Bukkit.getOnlinePlayers().stream().map(Player::getName).sorted().toList();
                sender.sendMessage(names.isEmpty() ? "Сейчас сервер пуст." : "В сети: " + String.join(", ", names));
            }
            return true;
        }
        if (!authenticated.test(target)) {
            sender.sendMessage("Игрок " + target.getName() + " в сети. AuthMe ещё не подтвердил вход через /login.");
            return true;
        }
        var data = target.getPersistentDataContainer();
        if (args[1].equalsIgnoreCase("auto")) {
            data.remove(override);
        } else {
            Rank rank;
            try {
                rank = Rank.valueOf(args[1].toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return false;
            }
            data.set(override, PersistentDataType.STRING, rank.name());
        }
        changed.accept(target);
        sender.sendMessage("Ранг " + target.getName() + " обновлён (" + args[1] + ").");
        return true;
    }
}
