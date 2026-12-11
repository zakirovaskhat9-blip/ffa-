
package ffa;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.Comparator;
import java.lang.reflect.Method;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.*;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.*;

public final class Arena extends JavaPlugin implements Listener {
    private record Pos(int x,int y,int z) {}
    private World arena, baseline;
    private Method auth;
    private Object authApi;
    private NamespacedKey kitGiven, kitPotionKey, kitBuffKey;
    private final Set<UUID> joined=new HashSet<>(), firstFall=new HashSet<>();
    private final Set<Pos> dirty=new HashSet<>();
    private final Set<Pos> pending=new HashSet<>();
    private List<Pos> work;
    private int cursor, ticks;
    private boolean lifted, loadingChunks;
    private Path journal;

    private record RequiredPack(UUID id, String url, byte[] hash) {}
    private final Map<UUID, Set<UUID>> loadedPacks = new HashMap<>();
    private List<RequiredPack> requiredPacks = List.of();

    private List<RequiredPack> readRequiredPacks() {
        List<RequiredPack> packs = new ArrayList<>();
        Set<UUID> ids = new HashSet<>();
        for (var entry : getConfig().getMapList("required-resource-packs")) {
            String url = Objects.toString(entry.get("url"), "").trim();
            String sha = Objects.toString(entry.get("sha1"), "").trim();
            var uri = java.net.URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || !sha.matches("[a-fA-F0-9]{40}")) {
                throw new IllegalArgumentException("Required pack needs a direct HTTPS ZIP URL and a 40-character SHA-1");
            }
            byte[] hash = HexFormat.of().parseHex(sha);
            UUID id = UUID.nameUUIDFromBytes(hash);
            if (!ids.add(id)) throw new IllegalArgumentException("Duplicate required resource pack");
            packs.add(new RequiredPack(id, uri.toASCIIString(), hash));
        }
        return List.copyOf(packs);
    }

    private void requestPacks(Player player) {
        if (requiredPacks.isEmpty()) return;
        UUID playerId = player.getUniqueId();
        Set<UUID> loaded = new HashSet<>();
        loadedPacks.put(playerId, loaded);
        for (RequiredPack pack : requiredPacks) {
            player.addResourcePack(pack.id(), pack.url(), pack.hash(), "Для FFA КБ нужны ресурс-паки сервера.", true);
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && loadedPacks.get(playerId)==loaded && loaded.size()!=requiredPacks.size()) {
                player.kickPlayer("Ресурс-паки FFA КБ не загрузились. Переподключись и разреши их загрузку.");
            }
        }, 2400L);
    }

    @EventHandler public void packStatus(PlayerResourcePackStatusEvent event) {
        Set<UUID> loaded = loadedPacks.get(event.getPlayer().getUniqueId());
        if (loaded==null || requiredPacks.stream().noneMatch(pack -> pack.id().equals(event.getID()))) return;
        switch (event.getStatus()) {
            case SUCCESSFULLY_LOADED -> loaded.add(event.getID());
            case ACCEPTED, DOWNLOADED -> { }
            default -> event.getPlayer().kickPlayer("Для входа в FFA КБ нужно принять и загрузить ресурс-паки сервера.");
        }
    }

    @EventHandler(ignoreCancelled=true) public void waitForPacks(PlayerMoveEvent event) {
        if (!requiredPacks.isEmpty() && !joined.contains(event.getPlayer().getUniqueId())
                && event.hasChangedPosition()) event.setCancelled(true);
    }


    @Override public void onEnable() {
        saveDefaultConfig();
        try {
            requiredPacks = readRequiredPacks();
            Class<?> api=Class.forName("fr.xephi.authme.api.v3.AuthMeApi");
            auth=api.getMethod("isAuthenticated",Player.class);
            authApi=Objects.requireNonNull(api.getMethod("getInstance").invoke(null));
            arena=Objects.requireNonNull(Bukkit.getWorld("world"));
            if(!Files.isRegularFile(Bukkit.getWorldContainer().toPath().resolve("ffa_baseline/level.dat")))
                throw new IOException("Missing ffa_baseline");
            baseline=Objects.requireNonNull(Bukkit.createWorld(new WorldCreator("ffa_baseline")));
            baseline.setAutoSave(false); baseline.setGameRule(GameRule.RANDOM_TICK_SPEED,0); baseline.setGameRule(GameRule.DO_MOB_SPAWNING,false);
            arena.getWorldBorder().setCenter(0,0);
            arena.getWorldBorder().setSize(400);
            arena.setSpawnLocation(0,274,0,180);
            arena.setGameRule(GameRule.RANDOM_TICK_SPEED,0);
            arena.setGameRule(GameRule.DO_MOB_SPAWNING,false);
            journal=getDataFolder().toPath().resolve("dirty.txt");
            if(Files.exists(journal))for(String line:Files.readAllLines(journal)){
                String[] t=line.split(" ");
                if(t.length==3)dirty.add(new Pos(Integer.parseInt(t[0]),Integer.parseInt(t[1]),Integer.parseInt(t[2])));
            }
        } catch(Exception error) {
            getLogger().severe("FFA startup failed: "+error);
            Bukkit.shutdown();
            return;
        }
        kitGiven=new NamespacedKey(this,"kit_given");
        kitPotionKey=new NamespacedKey(this,"kit_potion");
        kitBuffKey=new NamespacedKey(this,"kit_buff");
        Bukkit.getPluginManager().registerEvents(this,this);
        Bukkit.getScheduler().runTaskTimer(this,this::admit,10L,10L);
        Bukkit.getScheduler().runTaskTimer(this,this::checkFirstLandings,1L,1L);
        Bukkit.getScheduler().runTaskTimer(this,this::flush,100L,100L);
        long intervalNanos=java.util.concurrent.TimeUnit.MINUTES.toNanos(
                Math.max(2,getConfig().getInt("reset-interval-minutes",15)));
        Bukkit.getScheduler().runTaskTimer(this,new Runnable(){
            private long deadline=System.nanoTime()+intervalNanos;
            @Override public void run(){
                long now=System.nanoTime();
                if(now-deadline<0 || work!=null)return;
                startReset();
                deadline=now+intervalNanos;
            }
        },20L,20L);
        if(!dirty.isEmpty())Bukkit.getScheduler().runTaskLater(this,this::startReset,100L);
    }
    private boolean authenticated(Player p) {
        try {return (boolean)auth.invoke(authApi,p);}
        catch(ReflectiveOperationException ex) {return false;}
    }
    private Location spawn(){return new Location(arena,.5,274,.5,180,0);}
    private void admit(){
        for(Player p:Bukkit.getOnlinePlayers()){
            if(joined.contains(p.getUniqueId())||!authenticated(p))continue;
            if (!requiredPacks.isEmpty() && loadedPacks.getOrDefault(p.getUniqueId(), Set.of()).size()!=requiredPacks.size()) continue;
            joined.add(p.getUniqueId());
            p.teleport(spawn());
            p.setGameMode(GameMode.SURVIVAL);
            clearFallProtection(p);
            if(!p.getPersistentDataContainer().has(kitGiven,PersistentDataType.BYTE))giveKit(p);
            else upgradeKitPotions(p);
        }
    }
    @EventHandler public void join(PlayerJoinEvent e){
        requestPacks(e.getPlayer());
        e.getPlayer().sendMessage("���� �室: /reg <��஫�>. ��� ��ॣ����஢��: /login <��஫�>.");
    }
    @EventHandler public void quit(PlayerQuitEvent e){
        loadedPacks.remove(e.getPlayer().getUniqueId());
        joined.remove(e.getPlayer().getUniqueId());firstFall.remove(e.getPlayer().getUniqueId());
    }
    private void giveKit(Player p){
        PlayerInventory inv=p.getInventory();
        inv.clear();
        inv.setArmorContents(new ItemStack[]{ench(Material.DIAMOND_BOOTS,Enchantment.PROTECTION,3),
            ench(Material.DIAMOND_LEGGINGS,Enchantment.PROTECTION,3),
            ench(Material.DIAMOND_CHESTPLATE,Enchantment.PROTECTION,3),
            ench(Material.DIAMOND_HELMET,Enchantment.PROTECTION,3)});
        inv.setItemInOffHand(new ItemStack(Material.TOTEM_OF_UNDYING));
        inv.addItem(ench(Material.DIAMOND_SWORD,Enchantment.SHARPNESS,5),tool(Material.DIAMOND_PICKAXE),
            tool(Material.DIAMOND_AXE),new ItemStack(Material.GOLDEN_APPLE,64),new ItemStack(Material.GOLDEN_APPLE,64),
            new ItemStack(Material.COBWEB,24),new ItemStack(Material.FLINT_AND_STEEL),new ItemStack(Material.BUCKET,8),
            new ItemStack(Material.OAK_LOG,64),new ItemStack(Material.COBBLESTONE,64),new ItemStack(Material.ENDER_PEARL));
        for(int i=0;i<4;i++)inv.addItem(new ItemStack(Material.WATER_BUCKET));
        inv.addItem(kitPotion(8));
        var health=Objects.requireNonNull(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH));
        health.setBaseValue(40);p.setHealth(health.getValue());
        p.getPersistentDataContainer().set(kitGiven,PersistentDataType.BYTE,(byte)1);
        String skin=getConfig().getString("skin-name","");
        if(skin.matches("[A-Za-z0-9_]{1,32}")&&Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer"))
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(),"skin set "+skin+" "+p.getName());
    }
    private static final List<PotionEffectType> KIT_EFFECTS=List.of(PotionEffectType.STRENGTH,PotionEffectType.SPEED);

    private ItemStack kitPotion(int amount) {
        ItemStack item=new ItemStack(Material.SPLASH_POTION,amount);
        PotionMeta meta=(PotionMeta)item.getItemMeta();
        meta.displayName(net.kyori.adventure.text.Component.translatable("effect.minecraft.strength")
                .append(net.kyori.adventure.text.Component.text(" I + "))
                .append(net.kyori.adventure.text.Component.translatable("effect.minecraft.speed"))
                .append(net.kyori.adventure.text.Component.text(" I")));
        meta.setMaxStackSize(8);
        for (PotionEffectType type:KIT_EFFECTS) {
            meta.addCustomEffect(new PotionEffect(type,PotionEffect.INFINITE_DURATION,0),true);
        }
        meta.getPersistentDataContainer().set(kitPotionKey,PersistentDataType.BYTE,(byte)1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean legacyKitPotion(ItemStack item) {
        if(item==null || item.getType()!=Material.SPLASH_POTION
                || !(item.getItemMeta() instanceof PotionMeta meta)
                || !meta.hasMaxStackSize() || meta.getMaxStackSize()!=8
                || meta.getPersistentDataContainer().has(kitPotionKey,PersistentDataType.BYTE)) return false;
        return meta.getCustomEffects().size()==KIT_EFFECTS.size() &&
                KIT_EFFECTS.stream().allMatch(type->meta.getCustomEffects().stream()
                        .anyMatch(effect->effect.getType().equals(type)&&effect.getAmplifier()==0));
    }

    private void upgradeKitPotions(Player player) {
        PlayerInventory inventory=player.getInventory();
        for(int slot=0;slot<inventory.getSize();slot++){
            ItemStack item=inventory.getItem(slot);
            if(legacyKitPotion(item))inventory.setItem(slot,kitPotion(item.getAmount()));
        }
    }

    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void kitSplash(PotionSplashEvent event) {
        ItemStack item=event.getPotion().getItem();
        if(event.getEntity().getWorld()!=arena || !(item.getItemMeta() instanceof PotionMeta meta)
                || !meta.getPersistentDataContainer().has(kitPotionKey,PersistentDataType.BYTE) && !legacyKitPotion(item)) return;
        for(LivingEntity target:List.copyOf(event.getAffectedEntities())){
            double intensity=event.getIntensity(target);
            event.setIntensity(target,0);
            if(intensity<=0 || !(target instanceof Player player) || !joined.contains(player.getUniqueId())
                    || safe(player.getLocation())) continue;
            player.getPersistentDataContainer().set(kitBuffKey,PersistentDataType.BYTE,(byte)1);
            for(PotionEffectType type:KIT_EFFECTS) {
                player.addPotionEffect(new PotionEffect(type,PotionEffect.INFINITE_DURATION,0));
            }
        }
    }

    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void keepKitBuffOnMilk(EntityPotionEffectEvent event) {
        if(event.getCause()!=EntityPotionEffectEvent.Cause.MILK || !(event.getEntity() instanceof Player player)
                || player.getWorld()!=arena || !player.getPersistentDataContainer().has(kitBuffKey,PersistentDataType.BYTE)) return;
        PotionEffect old=event.getOldEffect();
        if(old!=null && old.isInfinite() && KIT_EFFECTS.contains(old.getType()))event.setCancelled(true);
    }

    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void clearKitBuffOnTotem(EntityResurrectEvent event) {
        if(!(event.getEntity() instanceof Player player) || player.getWorld()!=arena || event.getHand()==null
                || !player.getPersistentDataContainer().has(kitBuffKey,PersistentDataType.BYTE))return;
        player.getPersistentDataContainer().remove(kitBuffKey);
        for(PotionEffectType type:KIT_EFFECTS) {
            PotionEffect effect=player.getPotionEffect(type);
            if(effect!=null&&effect.isInfinite())player.removePotionEffect(type);
        }
    }

    private static ItemStack ench(Material m,Enchantment e,int level){ItemStack i=new ItemStack(m);i.addEnchantment(e,level);return i;}
    private static ItemStack tool(Material m){ItemStack i=ench(m,Enchantment.EFFICIENCY,4);i.addEnchantment(Enchantment.UNBREAKING,3);return i;}
    @EventHandler public void death(PlayerDeathEvent e){
        if(e.getEntity().getWorld()==arena){
            e.getEntity().getPersistentDataContainer().remove(kitBuffKey);
            e.setKeepInventory(false);e.getDrops().clear();
        }
    }
    @EventHandler public void respawn(PlayerRespawnEvent e){
        if(e.getPlayer().getWorld()!=arena)return;
        e.setRespawnLocation(spawn());
        Bukkit.getScheduler().runTask(this,()->{
            Player p=e.getPlayer();
            if(p.isOnline()&&authenticated(p)){
                clearFallProtection(p);
                giveKit(p);
            }
        });
    }
    private boolean safe(Location l){
        return l.getWorld()==arena && l.getY()>=259&&Math.abs(l.getX())<=31&&Math.abs(l.getZ())<=25;
    }
    @EventHandler(priority = EventPriority.HIGHEST) public void damage(EntityDamageEvent e){
        if(!(e.getEntity() instanceof Player p)||p.getWorld()!=arena)return;
        if(!joined.contains(p.getUniqueId())||safe(p.getLocation())){e.setCancelled(true);return;}
        if(e instanceof EntityDamageByEntityEvent attack){
            Entity source=attack.getDamager();
            if(source instanceof Projectile arrow&&arrow.getShooter() instanceof Player shooter)source=shooter;
            if(source instanceof Player attacker&&(safe(attacker.getLocation())||!joined.contains(attacker.getUniqueId())))e.setCancelled(true);
        }
        if(e.getCause()==EntityDamageEvent.DamageCause.FALL&&firstFall.remove(p.getUniqueId()))e.setCancelled(true);
    }
    private void clearFallProtection(Player player) {
        firstFall.remove(player.getUniqueId());
        player.setFallDistance(0);
        player.removePotionEffect(PotionEffectType.SLOW_FALLING);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void leaveSpawn(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent || !joined.contains(event.getPlayer().getUniqueId())) return;
        Location to = event.getTo();
        if (to == null || to.getWorld() != arena || !safe(event.getFrom()) || safe(to)) return;
        firstFall.add(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void clearProtectionOnTeleport(PlayerTeleportEvent event) {
        firstFall.remove(event.getPlayer().getUniqueId());
    }

    private void checkFirstLandings() {
        for (Iterator<UUID> it = firstFall.iterator(); it.hasNext();) {
            Player player = Bukkit.getPlayer(it.next());
            if (player == null || player.getWorld() != arena || player.isDead()) {
                it.remove();
                continue;
            }
            if (safe(player.getLocation())) continue;
            if (player.isInWater()) {
                it.remove();
                continue;
            }
            // Let the damage event consume the protection for a damaging landing.
            // A harmless landing consumes it only once the server resets fall distance.
            if (player.getFallDistance() > 0) continue;
            var box = player.getBoundingBox();
            var feet = new org.bukkit.util.BoundingBox(
                box.getMinX()+0.02, box.getMinY()-0.04, box.getMinZ()+0.02,
                box.getMaxX()-0.02, box.getMinY(), box.getMaxZ()-0.02);
            if (arena.hasCollisionsIn(feet)) it.remove();
        }
    }

    @EventHandler(ignoreCancelled=true) public void interact(PlayerInteractEvent e){
        if(!safe(e.getPlayer().getLocation()))return;
        if(e.getClickedBlock()==null||e.getClickedBlock().getType()!=Material.ENDER_CHEST)e.setCancelled(true);
    }
    private void record(Block b){
        if(b==null||b.getWorld()!=arena)return;
        if(b.getX()<-200||b.getX()>199||b.getZ()<-200||b.getZ()>199||b.getY()<=48)return;
        Pos pos=new Pos(b.getX(),b.getY(),b.getZ());
        if(dirty.add(pos))pending.add(pos);
    }
    private void change(Player p,Block b,Cancellable e){
        if(b.getWorld()!=arena)return;
        if(work!=null||b.getType()==Material.BEDROCK||safe(b.getLocation())||safe(p.getLocation())
            ||!joined.contains(p.getUniqueId()))e.setCancelled(true);
        else record(b);
    }
    private void natural(Block b,Cancellable e){
        if(b.getWorld()!=arena)return;
        if(work!=null||safe(b.getLocation()))e.setCancelled(true);else record(b);
    }
    @EventHandler(ignoreCancelled=true) public void place(BlockPlaceEvent e){
        change(e.getPlayer(),e.getBlock(),e);
        if(!e.isCancelled()&&e instanceof BlockMultiPlaceEvent multi)multi.getReplacedBlockStates().forEach(b->record(b.getBlock()));
    }
    @EventHandler(ignoreCancelled=true) public void broken(BlockBreakEvent e){change(e.getPlayer(),e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void bucket(PlayerBucketEmptyEvent e){change(e.getPlayer(),e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void bucket(PlayerBucketFillEvent e){change(e.getPlayer(),e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void flow(BlockFromToEvent e){natural(e.getToBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void fire(BlockBurnEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void ignite(BlockIgniteEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void form(BlockFormEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void grow(BlockGrowEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void fade(BlockFadeEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void spread(BlockSpreadEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void leaf(LeavesDecayEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void entity(EntityChangeBlockEvent e){natural(e.getBlock(),e);}
    @EventHandler(ignoreCancelled=true) public void physics(BlockPhysicsEvent e){record(e.getBlock());}
    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){
        for(Block b:e.getBlocks()){natural(b,e);natural(b.getRelative(e.getDirection()),e);}
        natural(e.getBlock().getRelative(e.getDirection()),e);
    }
    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonRetractEvent e){
        for(Block b:e.getBlocks()){natural(b,e);natural(b.getRelative(e.getDirection()),e);}
        natural(e.getBlock().getRelative(e.getDirection()),e);
    }
    private void explode(List<Block> blocks){
        blocks.removeIf(b->b.getWorld()==arena&&(work!=null||safe(b.getLocation())||b.getType()==Material.BEDROCK));
        blocks.forEach(this::record);
    }
    @EventHandler(ignoreCancelled=true) public void explode(EntityExplodeEvent e){explode(e.blockList());}
    @EventHandler(ignoreCancelled=true) public void explode(BlockExplodeEvent e){explode(e.blockList());}
    @EventHandler(ignoreCancelled=true) public void inventory(InventoryOpenEvent e){
        Location l=e.getInventory().getLocation();
        if(l!=null&&l.getWorld()==arena){
            if(work!=null)e.setCancelled(true);
            else if(e.getInventory().getHolder() instanceof DoubleChest chest){
                if(chest.getLeftSide() instanceof BlockState side)record(side.getBlock());
                if(chest.getRightSide() instanceof BlockState side)record(side.getBlock());
            }else record(l.getBlock());
        }
    }
    private void flush(){
        if(journal==null||pending.isEmpty())return;
        try(BufferedWriter out=Files.newBufferedWriter(journal,StandardOpenOption.CREATE,StandardOpenOption.APPEND)){
            for(Pos p:pending){out.write(p.x+" "+p.y+" "+p.z);out.newLine();}
            pending.clear();
        }catch(IOException ex){getLogger().warning("Reset journal: "+ex);}
    }
    @Override public void onDisable(){flush();}
    private void startReset(){
        if(work!=null)return;
        flush();work=new ArrayList<>(dirty);work.sort(Comparator.comparingInt(Pos::y).reversed());
        cursor=0;ticks=0;lifted=false;
        for(Player p:arena.getPlayers()){p.closeInventory();p.sendMessage("�७� ���������� ᢥ��� ����.");}
        new org.bukkit.scheduler.BukkitRunnable(){
            @Override public void run(){if(resetTick())cancel();}
        }.runTaskTimer(this,1L,1L);
    }
    private boolean resetTick(){
        ticks++;
        int target=(int)Math.min(work.size(),Math.ceil(work.size()*ticks/1200.0));
        long until=System.nanoTime()+2_000_000L;
        while(cursor<target&&System.nanoTime()<until){
            Pos p=work.get(cursor);
            if(!lifted&&p.y<70){lift();lifted=true;}
            int cx=p.x>>4,cz=p.z>>4;
            if(!arena.isChunkLoaded(cx,cz)||!baseline.isChunkLoaded(cx,cz)){
                if(!loadingChunks){
                    loadingChunks=true;
                    java.util.concurrent.CompletableFuture.allOf(arena.getChunkAtAsync(cx,cz),baseline.getChunkAtAsync(cx,cz))
                        .whenComplete((ok,error)->Bukkit.getScheduler().runTask(this,()->{
                            loadingChunks=false;
                            if(error!=null)getLogger().warning("Chunk loading: "+error);
                        }));
                }
                return false;
            }
            Block src=baseline.getBlockAt(p.x,p.y,p.z),dst=arena.getBlockAt(p.x,p.y,p.z);
            BlockData data=src.getBlockData();
            dst.setBlockData(data,false);
            if(src.getState() instanceof Container original&&dst.getState() instanceof Container live){
                live.getSnapshotInventory().setContents(original.getSnapshotInventory().getContents());
                live.update(true,false);
            }
            cursor++;
        }
        if(cursor<work.size())return false;
        if(!lifted)lift();
        for(Player p:arena.getPlayers())if(!safe(p.getLocation())&&(!p.getLocation().getBlock().isPassable()||!p.getEyeLocation().getBlock().isPassable()))surface(p);
        arena.save();
        dirty.clear();pending.clear();work=null;
        try{Files.deleteIfExists(journal);}catch(IOException ex){getLogger().warning("Reset journal: "+ex);}
        for(Player p:arena.getPlayers())p.sendMessage("�७� ���������.");
        return true;
    }
    private void lift(){for(Player p:arena.getPlayers())if(joined.contains(p.getUniqueId()))surface(p);}
    private void surface(Player p){
        int x=Math.clamp(p.getLocation().getBlockX(),-199,198), z=Math.clamp(p.getLocation().getBlockZ(),-199,198);
        for(int radius=0;radius<=8;radius++)for(int dx=-radius;dx<=radius;dx++)for(int dz=-radius;dz<=radius;dz++){
            if(Math.max(Math.abs(dx),Math.abs(dz))!=radius||Math.abs(x+dx)>=200||Math.abs(z+dz)>=200)continue;
            for(int y=245;y>48;y--){
                Block ground=arena.getBlockAt(x+dx,y,z+dz);
                var m=ground.getType();
                if(!m.isSolid()||m==Material.MAGMA_BLOCK||m==Material.CACTUS||m==Material.POWDER_SNOW)continue;
                if(ground.getRelative(0,1,0).getType().isAir()&&ground.getRelative(0,2,0).getType().isAir()){
                    p.teleport(new Location(arena,x+dx+.5,y+1,z+dz+.5,p.getLocation().getYaw(),0));p.setFallDistance(0);firstFall.remove(p.getUniqueId());return;
                }
            }
        }
        p.teleport(spawn());
        clearFallProtection(p);
    }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args){startReset();return true;}
}



