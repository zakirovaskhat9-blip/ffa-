package ffa;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.*;
import org.bukkit.permissions.PermissionAttachment;
import static ffa.Ranks.Rank.*;

final class Staff implements Listener, CommandExecutor {
    private final Arena plugin;
    private final Ranks ranks;
    private final Map<UUID, PermissionAttachment> permissions = new HashMap<>();
    private final Set<UUID> hidden = new HashSet<>();
    private final Set<UUID> flying = new HashSet<>();
    private final Map<UUID, Check> checks = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> inspecting = new HashMap<>();
    private record Check(UUID reviewer) {}

    Staff(Arena plugin, Ranks ranks) {
        this.plugin = plugin;
        this.ranks = ranks;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (String command : List.of("help","gm","vanish","staff","coins","invsee","tp","kick","ban","check","uncheck"))
            Objects.requireNonNull(plugin.getCommand(command)).setExecutor(this);
        Bukkit.getScheduler().runTaskTimer(plugin, () -> Bukkit.getOnlinePlayers().forEach(this::sync), 10, 10);
    }

    private Ranks.Rank role(Player player) {
        return plugin.authenticated(player) ? ranks.resolve(player) : null;
    }

    boolean creator(Player player) { return role(player) == CREATOR; }

    private boolean staff(Ranks.Rank rank) {
        return rank == CREATOR || rank == MOD || rank == JRMOD;
    }

    void sync(Player player) {
        UUID id = player.getUniqueId();
        var rank = role(player);
        if (rank == CREATOR && !permissions.containsKey(id)) {
            var attachment = player.addAttachment(plugin);
            permissions.put(id, attachment);
            for (var permission : Bukkit.getPluginManager().getPermissions()) {
                String name = permission.getName();
                if (name.startsWith("minecraft.command.") && !name.startsWith("minecraft.command.ban")
                        && !name.equals("minecraft.command.op") && !name.equals("minecraft.command.deop"))
                    attachment.setPermission(name, true);
            }
            attachment.setPermission("ffa.reset", true);
            player.updateCommands();
        }
        if (rank != CREATOR && permissions.containsKey(id)) revoke(player);
        if (rank != MOD && flying.contains(id)) flight(player, false);
        if (rank != CREATOR && rank != MOD && hidden.contains(id)) vanish(player, false);
        if (staff(rank)) release(id);
        if (!staff(rank)) releaseReviewedBy(id);
    }

    private void revoke(Player player) {
        var attachment = permissions.remove(player.getUniqueId());
        if (attachment == null) return;
        attachment.remove();
        player.setGameMode(GameMode.SURVIVAL);
        player.updateCommands();
        if (inspecting.containsKey(player.getUniqueId())) player.closeInventory();
    }

    private void flight(Player player, boolean enable) {
        UUID id = player.getUniqueId();
        if (enable) flying.add(id);
        else flying.remove(id);
        player.setGameMode(GameMode.SURVIVAL);
        if (!enable) player.setFlying(false);
        player.setAllowFlight(enable);
        if (enable) player.setFlying(true);
        player.setInvulnerable(enable);
        player.setFallDistance(0);
    }

    private void vanish(Player player, boolean enable) {
        if (enable) hidden.add(player.getUniqueId());
        else hidden.remove(player.getUniqueId());
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer.equals(player)) continue;
            if (enable) viewer.hidePlayer(plugin, player);
            else viewer.showPlayer(plugin, player);
        }
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        for (UUID id : hidden) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) event.getPlayer().hidePlayer(plugin, player);
        }
    }

    private void release(UUID id) {
        Check check = checks.remove(id);
        if (check == null) return;
        Player player = Bukkit.getPlayer(id);
        if (player != null) player.sendMessage("Проверка завершена. Можно двигаться.");
    }

    private void releaseReviewedBy(UUID id) {
        checks.forEach((target, check) -> {
            if (check.reviewer().equals(id)) release(target);
        });
    }

    private void cleanup(Player player) {
        UUID id = player.getUniqueId();
        releaseReviewedBy(id);
        if (hidden.contains(id)) vanish(player, false);
        if (flying.contains(id)) flight(player, false);
        revoke(player);
        for (var entry : Map.copyOf(inspecting).entrySet()) {
            if (entry.getValue().equals(id)) {
                Player viewer = Bukkit.getPlayer(entry.getKey());
                if (viewer != null) viewer.closeInventory();
            }
        }
        inspecting.remove(id);
    }

    void shutdown() {
        checks.clear();
        Bukkit.getOnlinePlayers().forEach(this::cleanup);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        Check check = checks.remove(player.getUniqueId());
        if (check != null && !Bukkit.isStopping() && event.getReason() == PlayerQuitEvent.QuitReason.DISCONNECTED
                && !staff(ranks.resolve(player))) {
            player.ban("Выход с проверки", Duration.ofDays(15), "LTFFA", false);
            Player reviewer = Bukkit.getPlayer(check.reviewer());
            if (reviewer != null) reviewer.sendMessage(player.getName() + " вышел с проверки. Бан на 15 дней.");
        }
        cleanup(player);
    }

    private void startCheck(Player player, Player reviewer) {
        UUID id = player.getUniqueId();
        Check check = new Check(reviewer.getUniqueId());
        checks.put(id, check);
        player.leaveVehicle();
        player.closeInventory();
        player.sendMessage("Вас вызвали на проверку. Напишите свой ник Discord в чат в течение 5 минут. Ответ увидит только проверяющий. Выход с проверки — бан на 15 дней.");
        reviewer.sendMessage("Проверка " + player.getName() + " началась. Завершить — /uncheck " + player.getName());
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (checks.get(id) == check) {
                reviewer.sendMessage("Прошло 5 минут проверки " + player.getName() + ".");
                player.sendMessage("Прошло 5 минут. Дождитесь завершения проверки.");
            }
        }, 6000L);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void reply(AsyncChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Check check = checks.get(id);
        if (check == null) return;
        boolean cancelled = event.isCancelled();
        event.setCancelled(true);
        if (cancelled) return;
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player reviewer = Bukkit.getPlayer(check.reviewer());
            Player player = Bukkit.getPlayer(id);
            if (checks.get(id) != check || reviewer == null || player == null || !staff(role(reviewer))) return;
            reviewer.sendMessage(Component.text("[Проверка] " + player.getName() + ": " + message));
            player.sendMessage("Ответ передан проверяющему.");
        });
    }

    @EventHandler public void move(PlayerMoveEvent e) {
        if (checks.containsKey(e.getPlayer().getUniqueId()) && e.hasChangedPosition()) e.setCancelled(true);
    }
    @EventHandler public void teleport(PlayerTeleportEvent e) {
        if (checks.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }
    @EventHandler public void interact(PlayerInteractEvent e) {
        if (checks.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (checks.containsKey(player.getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        String message = event.getMessage();
        String label = message.substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (label.equals("help") || label.equals("ban") || label.equals("kick") || label.equals("tp")) {
            event.setMessage("/ffa-kb:" + message.substring(1));
        }
    }
    @EventHandler public void damage(EntityDamageEvent e) {
        UUID id = e.getEntity().getUniqueId();
        if (checks.containsKey(id) || flying.contains(id)) e.setCancelled(true);
    }
    @EventHandler public void attack(EntityDamageByEntityEvent e) {
        Entity source = e.getDamager();
        if (source instanceof Projectile shot && shot.getShooter() instanceof Player p) source = p;
        UUID id = source.getUniqueId();
        if (checks.containsKey(id) || flying.contains(id) || hidden.contains(id)) e.setCancelled(true);
    }
    @EventHandler public void close(InventoryCloseEvent e) {
        inspecting.remove(e.getPlayer().getUniqueId());
    }

    private void hint(CommandSender sender, String command, String details) {
        sender.sendMessage(Component.text(command, net.kyori.adventure.text.format.NamedTextColor.AQUA)
                .append(Component.text(" — " + details, net.kyori.adventure.text.format.NamedTextColor.GRAY)));
    }

    private void showHelp(CommandSender sender, Player actor, Ranks.Rank rank) {
        if (actor != null && !plugin.authenticated(actor)) {
            hint(sender, "/reg или /login", "войдите, чтобы увидеть возможности ранга");
            return;
        }
        Component title = actor == null ? Component.text("Консоль")
                : rank == null ? Component.text("Игрок") : rank.plain.append(Component.text(actor.getName()));
        sender.sendMessage(Component.text("LTFFA  •  ").append(title));
        if (actor != null) {
            hint(sender, "/spawn", "на остров через 3 с после последнего удара. Выход в бою — смерть");
            hint(sender, "На острове", "магазин и редактор кита. За убийство +20 монет");
            hint(sender, "Отделка брони", "держи броню в руке и используй ArmorTrimEdit");
            hint(sender, "К/Д", "от 1,5 — Сильный, от 2 — PRIME, от 5 — MONSTER");
            if (rank != null && !staff(rank))
                hint(sender, "Твой ранг", "цветной значок в чате и перед ником над игроком");
        }
        if (!staff(rank)) return;
        if (actor != null) {
            hint(sender, "/check Ник", "заморозить игрока. 5 мин на ответ, выход — бан на 15 дней");
            hint(sender, "/uncheck Ник", rank == CREATOR ? "завершить любую проверку" : "завершить свою проверку");
        } else {
            hint(sender, "uncheck Ник", "завершить проверку");
        }
        if (rank == JRMOD) return;
        if (actor != null) hint(sender, "/vanish", "скрыться или стать видимым");
        if (rank == MOD) {
            hint(sender, "/staff", "включить полёт и неуязвимость или вернуться в выживание");
            hint(sender, "/kick Ник [причина]", "исключить игрока, кроме сотрудников");
            hint(sender, "/ban Ник 1 [причина]", "бан на сутки, кроме сотрудников");
            return;
        }
        if (actor != null) {
            hint(sender, "/gm 0|1|2|3", "выживание, креатив, приключение, наблюдатель");
            hint(sender, "Строительство", "можно перестраивать спавн и ломать бедрок в креативе");
            hint(sender, "/tp Ник", "телепортироваться к игроку");
            hint(sender, "/invsee Ник", "открыть инвентарь игрока");
        }
        hint(sender, "/coins Ник число", "начислить монеты себе или другому игроку");
        hint(sender, "/rank Ник ранг", "выдать ранг. /donate делает то же самое");
        hint(sender, "Ранги", "strong, prime, monster, media, jrmod, mod, creator");
        hint(sender, "/rank Ник auto", "вернуть автоматический ранг по К/Д");
        hint(sender, "/kick Ник [причина]", "исключить игрока, кроме создателя");
        hint(sender, "/ban Ник дни [причина]", "заблокировать на указанный срок, кроме создателя");
        hint(sender, "/ffareset", "восстановить арену. /ffareset status — ход восстановления");
        if (actor != null) hint(sender, "/minecraft:help", "список доступных команд Minecraft");
    }

    private int number(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException ex) { return -1; }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String alias, String[] args) {
        Player actor = sender instanceof Player p ? p : null;
        if (actor == null && !(sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender)) return true;
        var rank = actor == null ? CREATOR : role(actor);
        String action = command.getName();
        if (action.equals("help")) {
            showHelp(sender, actor, rank);
            return true;
        }
        boolean review = action.equals("check") || action.equals("uncheck");
        boolean moderator = Set.of("vanish","staff","kick","ban").contains(action);
        if (!(rank == CREATOR || rank == MOD && (review || moderator) || rank == JRMOD && review)) {
            sender.sendMessage("Недостаточно прав.");
            return true;
        }
        if (actor == null && !Set.of("coins","kick","ban","uncheck").contains(action)) {
            sender.sendMessage("Эта команда доступна в игре.");
            return true;
        }
        if (action.equals("vanish")) {
            vanish(actor, !hidden.contains(actor.getUniqueId()));
            sender.sendMessage(hidden.contains(actor.getUniqueId()) ? "Вы скрыты." : "Вы видимы.");
            return true;
        }
        if (action.equals("staff")) {
            if (rank != MOD) return false;
            flight(actor, !flying.contains(actor.getUniqueId()));
            sender.sendMessage(flying.contains(actor.getUniqueId()) ? "Полёт и защита включены." : "Режим выживания.");
            return true;
        }
        if (action.equals("gm")) {
            if (args.length != 1) return false;
            GameMode mode = switch (args[0].toLowerCase(Locale.ROOT)) {
                case "0","survival" -> GameMode.SURVIVAL;
                case "1","creative" -> GameMode.CREATIVE;
                case "2","adventure" -> GameMode.ADVENTURE;
                case "3","spectator" -> GameMode.SPECTATOR;
                default -> null;
            };
            if (mode == null) return false;
            actor.setGameMode(mode);
            return true;
        }
        if (args.length == 0) return false;
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            sender.sendMessage("Укажи полный ник игрока в сети.");
            return true;
        }
        UUID id = target.getUniqueId();
        if (action.equals("coins")) {
            if (args.length != 2 || number(args[1]) <= 0) return false;
            plugin.grantCoins(target, number(args[1]));
            sender.sendMessage("Баланс " + target.getName() + " — " + plugin.coins(target));
            return true;
        }
        if (action.equals("tp")) {
            if (!actor.teleport(target)) actor.sendMessage("Телепортация отменена.");
            return true;
        }
        if (action.equals("invsee")) {
            if (actor.equals(target)) return false;
            if (actor.openInventory(target.getInventory()) != null) inspecting.put(actor.getUniqueId(), id);
            return true;
        }
        if (action.equals("uncheck")) {
            Check check = checks.get(id);
            if (check == null || rank != CREATOR && !check.reviewer().equals(actor.getUniqueId())) {
                sender.sendMessage("У тебя нет такой проверки.");
                return true;
            }
            release(id);
            sender.sendMessage("Проверка завершена.");
            return true;
        }
        var targetRole = ranks.resolve(target);
        if (targetRole == CREATOR || staff(targetRole) && (rank != CREATOR || review)) {
            sender.sendMessage("Этот игрок защищён.");
            return true;
        }
        if (action.equals("check")) {
            if (checks.containsKey(id) || !plugin.authenticated(target)) {
                sender.sendMessage("Игрок уже на проверке или ещё не вошёл.");
                return true;
            }
            startCheck(target, actor);
            return true;
        }
        if (action.equals("kick")) {
            release(id);
            target.kick(Component.text(args.length > 1 ? String.join(" ", Arrays.copyOfRange(args,1,args.length)) : "Исключён модератором"));
            return true;
        }
        if (action.equals("ban")) {
            int days = args.length == 1 ? 1 : number(args[1]);
            if (days < 1 || rank != CREATOR && days != 1) return false;
            String reason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args,2,args.length)) : "Нарушение правил";
            release(id);
            target.ban(reason, Duration.ofDays(days), sender.getName(), true);
            sender.sendMessage(target.getName() + " заблокирован на " + days + " дн.");
            return true;
        }
        return false;
    }
}
