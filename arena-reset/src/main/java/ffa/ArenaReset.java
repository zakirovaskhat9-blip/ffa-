package ffa;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.Comparator;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

public final class ArenaReset extends JavaPlugin implements Listener {
    private record Pos(int x,int y,int z) {}
    private World arena, baseline;
    private final Set<Pos> dirty=new HashSet<>();
    private final Set<Pos> pending=new HashSet<>();
    private List<Pos> work;
    private record ChunkPos(int x,int z) {}
    private final Set<Pos> scheduled=new HashSet<>(), journaled=new HashSet<>();
    private final Map<ChunkPos,Long> loading=new HashMap<>();
    private final Set<ChunkPos> failedChunks=new HashSet<>();
    private final LinkedHashMap<ChunkPos,Boolean> pinned=new LinkedHashMap<>(16,0.75f,true);
    private final ArrayDeque<UUID> relocation=new ArrayDeque<>();
    private int cursor;
    private long resetId;
    private boolean lifted, replacingBlock;
    private final Set<UUID> surfaceItems=new LinkedHashSet<>();
    private Path journal;

    private boolean ownsBaseline;
    private static final String ORIGINAL = "ffa_baseline";

    @Override public void onEnable() {
        saveDefaultConfig();
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("FFA-KB"))
                throw new IOException("FFA-KB already handles arena resets");
            arena = Bukkit.getWorld(getConfig().getString("world", "world"));
            if (arena == null || arena.getName().equalsIgnoreCase(ORIGINAL))
                throw new IOException("Check the arena world name in config.yml");
            Path folder = Bukkit.getWorldContainer().toPath().resolve(ORIGINAL);
            if (!Files.isRegularFile(folder.resolve("level.dat")) || !Files.isDirectory(folder.resolve("region")))
                throw new IOException("Missing ffa_baseline/level.dat or region");
            journal = getDataFolder().toPath().resolve("dirty.txt");
            Path legacy = getDataFolder().toPath().resolveSibling("FFA-KB").resolve("dirty.txt");
            Path input = Files.exists(journal) ? journal : legacy;
            if (Files.exists(input)) {
                for (String line : Files.readAllLines(input)) {
                    String[] fields = line.trim().split("\\s+");
                    if (fields.length != 3) continue;
                    try {
                        Pos pos = new Pos(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), Integer.parseInt(fields[2]));
                        if (inside(pos)) dirty.add(pos);
                    } catch (NumberFormatException ignored) {
                        getLogger().warning("Skipped malformed journal entry");
                    }
                }
            }
            checkpoint();
            if (Bukkit.getWorld(ORIGINAL) != null)
                throw new IOException("Exclude ffa_baseline from other world managers");
            baseline = Bukkit.createWorld(new WorldCreator(ORIGINAL));
            if (baseline == null || baseline == arena) throw new IOException("Cannot load separate baseline. Check uid.dat");
            ownsBaseline = true;
            baseline.setAutoSave(false);
            baseline.setGameRule(GameRule.RANDOM_TICK_SPEED, 0);
            baseline.setGameRule(GameRule.DO_MOB_SPAWNING, false);
            Bukkit.getPluginManager().registerEvents(this, this);
            var scheduler = Bukkit.getScheduler();
            scheduler.runTaskTimer(this, this::liftItems, 1, 1);
            scheduler.runTaskTimer(this, this::flush, 100, 100);
            long interval = Math.max(1, getConfig().getInt("reset-interval-minutes", 15)) * 1200L;
            scheduler.runTaskTimer(this, this::startReset, interval, interval);
        } catch (Exception error) {
            getLogger().severe("ArenaReset disabled: " + error);
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    private boolean inside(Pos p) {
        return p.x >= -200 && p.x < 200 && p.z >= -200 && p.z < 200 && p.y > 48 && p.y < 246;
    }

    private void checkpoint() throws IOException {
        Path tmp = journal.resolveSibling("dirty.tmp");
        try (BufferedWriter out = Files.newBufferedWriter(tmp)) {
            for (Pos p : dirty) {
                out.write(p.x + " " + p.y + " " + p.z);
                out.newLine();
            }
        }
        Files.move(tmp, journal, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        journaled.clear();
        journaled.addAll(dirty);
        pending.clear();
    }

    @Override public void onDisable() {
        flush();
        resetId++;
        if (ownsBaseline) {
            for (ChunkPos pos : List.copyOf(pinned.keySet())) unpin(pos);
            Bukkit.unloadWorld(baseline, false);
        }
    }

    @EventHandler(ignoreCancelled=true)
    public void protectReference(PlayerTeleportEvent event) {
        if (event.getTo() != null && event.getTo().getWorld() == baseline) event.setCancelled(true);
    }

    private void record(Block block) {
        if (block.getWorld() != arena) return;
        Pos pos = new Pos(block.getX(), block.getY(), block.getZ());
        if (!inside(pos)) return;
        dirty.add(pos);
        if (!journaled.contains(pos)) pending.add(pos);
    }

    private void change(Player player, Block block, Cancellable event) {
        if (block.getWorld() != arena) return;
        if (isRestoring(block)) {
            event.setCancelled(true);
            return;
        }
        record(block);
        for (BlockFace face : List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN)) {
            Block neighbor = block.getRelative(face);
            if (!neighbor.getType().isAir()) record(neighbor);
        }
    }

    private void natural(Block block, Cancellable event) {
        if (isRestoring(block)) event.setCancelled(true);
        else record(block);
    }

    private boolean isRestoring(Block block) {
        return block.getWorld() == arena && scheduled.contains(new Pos(block.getX(), block.getY(), block.getZ()));
    }

    private boolean safe(Location location) {
        return location.getY() >= 246;
    }

    @EventHandler(ignoreCancelled=true) public void place(BlockPlaceEvent e){
        change(e.getPlayer(),e.getBlock(),e);
        if(!e.isCancelled()&&!safe(e.getBlock().getLocation())&&e instanceof BlockMultiPlaceEvent multi)multi.getReplacedBlockStates().forEach(b->record(b.getBlock()));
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

    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){
        for(Block b:e.getBlocks()){natural(b,e);natural(b.getRelative(e.getDirection()),e);}
        natural(e.getBlock().getRelative(e.getDirection()),e);
    }
    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonRetractEvent e){
        for(Block b:e.getBlocks()){natural(b,e);natural(b.getRelative(e.getDirection()),e);}
        natural(e.getBlock().getRelative(e.getDirection()),e);
    }
    private void explode(List<Block> blocks){
        blocks.removeIf(this::isRestoring);
        blocks.forEach(this::record);
    }
    @EventHandler(ignoreCancelled=true) public void explode(EntityExplodeEvent e){explode(e.blockList());}
    @EventHandler(ignoreCancelled=true) public void explode(BlockExplodeEvent e){explode(e.blockList());}
    @EventHandler(ignoreCancelled=true) public void inventory(InventoryOpenEvent e){
        Location l=e.getInventory().getLocation();
        if(l!=null&&l.getWorld()==arena){
            if(isRestoring(l.getBlock()))e.setCancelled(true);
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
            journaled.addAll(pending);
            pending.clear();
        }catch(IOException ex){getLogger().warning("Reset journal: "+ex);}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void suppressRestoreDrops(ItemSpawnEvent event){
        if(replacingBlock&&event.getEntity().getWorld()==arena)event.setCancelled(true);
    }
    private void queueDroppedItems(){
        for(Item item:arena.getEntitiesByClass(Item.class)){
            Location l=item.getLocation();
            if(Math.abs(l.getX())<200&&Math.abs(l.getZ())<200&&l.getY()<246)surfaceItems.add(item.getUniqueId());
        }
    }

    private void liftItems(){
        long deadline=System.nanoTime()+1_500_000L;
        for(var it=surfaceItems.iterator();it.hasNext()&&System.nanoTime()<deadline;){
            Entity entity=Bukkit.getEntity(it.next());
            it.remove();
            if(!(entity instanceof Item item)||!item.isValid()||item.getWorld()!=arena)continue;
            Location target=surfaceLocation(item.getLocation());
            if(target==null)target=surfaceLocation(new Location(arena,117,74,-63));
            if(target!=null&&item.teleport(target.add(0,0.12,0))){
                item.setVelocity(new org.bukkit.util.Vector());
            }
        }
    }

    private void startReset() {
        if(work!=null)return;
        if(dirty.isEmpty()){queueDroppedItems();return;}
        flush();
        work=new ArrayList<>(dirty);
        work.sort(Comparator.comparingInt(Pos::y).reversed()
                .thenComparingInt(p->p.x>>4).thenComparingInt(p->p.z>>4));
        scheduled.addAll(work);
        cursor=0;
        lifted=false;
        resetId++;
        arena.getPlayers().forEach(p->p.sendMessage("Арена обновляется сверху вниз. Строить можно вне участков восстановления."));
        getLogger().info("Arena reset started: "+work.size()+" tracked blocks, "+arena.getPlayers().size()+" players online.");
        new org.bukkit.scheduler.BukkitRunnable(){
            @Override public void run(){
                try {if(resetTick())cancel();}
                catch(RuntimeException ex){getLogger().log(java.util.logging.Level.SEVERE,"Arena reset interrupted",ex);finishReset();cancel();}
            }
        }.runTaskTimer(this,1L,1L);
    }

    private void unpin(ChunkPos pos) {
        arena.removePluginChunkTicket(pos.x,pos.z,this);
        baseline.removePluginChunkTicket(pos.x,pos.z,this);
        pinned.remove(pos);
    }

    private boolean loadPair(ChunkPos pos) {
        if (pinned.get(pos) != null) return true;
        if (loading.containsKey(pos)) return false;
        if (!baseline.isChunkGenerated(pos.x,pos.z)) {
            failedChunks.add(pos);
            getLogger().warning("Missing reference chunk " + pos);
            return false;
        }
        if(!arena.isChunkLoaded(pos.x,pos.z) || !baseline.isChunkLoaded(pos.x,pos.z)){
            if(loading.size()<8){
                long started=System.nanoTime();
                loading.put(pos,started);
                long run=resetId;
                java.util.concurrent.CompletableFuture.allOf(
                        arena.getChunkAtAsync(pos.x,pos.z),baseline.getChunkAtAsync(pos.x,pos.z))
                        .whenComplete((ok,error)->Bukkit.getScheduler().runTask(this,()->{
                            if(work==null||run!=resetId||!loading.remove(pos,started))return;
                            if(error!=null){
                                failedChunks.add(pos);
                                getLogger().warning("Could not load arena chunk "+pos+": "+error);
                            }else if(arena.isChunkLoaded(pos.x,pos.z) && baseline.isChunkLoaded(pos.x,pos.z))pin(pos);
                        }));
            }
            return false;
        }
        pin(pos);
        return true;
    }

    private void pin(ChunkPos pos) {
        if(pinned.get(pos)!=null)return;
        if(pinned.size()>=48)unpin(pinned.keySet().iterator().next());
        arena.addPluginChunkTicket(pos.x,pos.z,this);
        baseline.addPluginChunkTicket(pos.x,pos.z,this);
        pinned.put(pos,true);
    }

    private ChunkPos chunkOf(Pos pos){return new ChunkPos(pos.x>>4,pos.z>>4);}

    private void restoreBlock(Pos p) {
        Block src=baseline.getBlockAt(p.x,p.y,p.z),dst=arena.getBlockAt(p.x,p.y,p.z);
        BlockData data=src.getBlockData();
        if(!data.equals(dst.getBlockData()))dst.setBlockData(data,false);
        switch(src.getType()){
            case CHEST, TRAPPED_CHEST, BARREL, FURNACE, BLAST_FURNACE, SMOKER, DISPENSER, DROPPER, HOPPER -> {
                if(src.getState() instanceof Container original && dst.getState() instanceof Container live){
                    ItemStack[] contents=original.getSnapshotInventory().getContents();
                    if(contents.length==live.getSnapshotInventory().getSize()){
                        live.getSnapshotInventory().setContents(contents);
                        live.update(true,false);
                    }
                }
            }
            default -> { }
        }
    }

    private boolean resetTick() {
        long now=System.nanoTime();
        loading.entrySet().removeIf(entry->{
            if(now-entry.getValue()<java.util.concurrent.TimeUnit.SECONDS.toNanos(10))return false;
            failedChunks.add(entry.getKey());
            getLogger().warning("Timed out loading arena chunk "+entry.getKey()+"; retrying next reset.");
            return true;
        });
        if(!relocation.isEmpty()){
            for(int count=0;count<4&&!relocation.isEmpty();count++){
                Player player=Bukkit.getPlayer(relocation.removeFirst());
                if(player!=null&&player.getWorld()==arena && !safe(player.getLocation()))surface(player);
            }
            return false;
        }
        double averageMs=Bukkit.getAverageTickTime();
        long budget=averageMs>=45?750_000L:averageMs>=35?1_500_000L:3_000_000L;
        long until=now+budget;
        for(int i=cursor;i<Math.min(work.size(),cursor+256)&&loading.size()<8&&System.nanoTime()<until;i++){
            ChunkPos pos=chunkOf(work.get(i));
            if(!failedChunks.contains(pos)&&!loading.containsKey(pos)&&(pinned.size()<48||i==cursor))loadPair(pos);
        }
        for(int changes=0;cursor<work.size()&&changes<256&&System.nanoTime()<until;changes++){
            Pos p=work.get(cursor);
            if(!lifted&&p.y<70){queueRelocation();lifted=true;return false;}
            ChunkPos chunk=chunkOf(p);
            if(failedChunks.contains(chunk)){cursor++;continue;}
            if(!loadPair(chunk))return false;
            replacingBlock=true;
            try{restoreBlock(p);}finally{replacingBlock=false;}
            scheduled.remove(p);
            dirty.remove(p);
            cursor++;
        }
        if(cursor<work.size())return false;
        if(!lifted){queueRelocation();lifted=true;return false;}
        finishReset();
        return true;
    }

    private void queueRelocation(){
        for(Player player:arena.getPlayers())
            if(!safe(player.getLocation()))relocation.add(player.getUniqueId());
    }

    private boolean stuck(Player player){
        return !safe(player.getLocation())&&(!player.getLocation().getBlock().isPassable()
                ||!player.getEyeLocation().getBlock().isPassable());
    }

    private void finishReset() {
        int left=scheduled.size();
        queueDroppedItems();
        try { checkpoint(); }
        catch (IOException error) { getLogger().warning("Journal: " + error); }
        scheduled.clear();loading.clear();failedChunks.clear();relocation.clear();
        for(ChunkPos pos:List.copyOf(pinned.keySet()))unpin(pos);
        work=null;
        flush();
        for(Player player:arena.getPlayers()){
            if(stuck(player))surface(player);
            player.sendMessage(left==0?"Арена обновлена.":"Цикл завершён. Оставшиеся блоки: "+left+". Они будут обработаны в следующем цикле.");
        }
        getLogger().info("Arena reset completed; "+left+" blocks deferred.");
    }
    private void surface(Player player){
        Location spot=surfaceLocation(player.getLocation());
        if (spot != null && player.teleport(spot)) player.setFallDistance(0);
    }

    private Location surfaceLocation(Location from){
        int x=Math.clamp(from.getBlockX(),-199,198), z=Math.clamp(from.getBlockZ(),-199,198);
        for(int radius=0;radius<=8;radius++)for(int dx=-radius;dx<=radius;dx++)for(int dz=-radius;dz<=radius;dz++){
            if(Math.max(Math.abs(dx),Math.abs(dz))!=radius||Math.abs(x+dx)>=200||Math.abs(z+dz)>=200)continue;
            if(!arena.isChunkLoaded((x+dx)>>4,(z+dz)>>4))continue;
            int highest=Math.min(245,arena.getHighestBlockYAt(x+dx,z+dz,HeightMap.MOTION_BLOCKING));
            for(int y=highest;y>48;y--){
                Block ground=arena.getBlockAt(x+dx,y,z+dz);
                var m=ground.getType();
                if(!m.isSolid()||m==Material.MAGMA_BLOCK||m==Material.CACTUS||m==Material.POWDER_SNOW)continue;
                if(ground.getRelative(0,1,0).getType().isAir()&&ground.getRelative(0,2,0).getType().isAir())
                    return new Location(arena,x+dx+.5,y+1,z+dz+.5,from.getYaw(),0);
            }
        }
        return null;
    }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args){
        if(args.length>0&&args[0].equalsIgnoreCase("status")){
            sender.sendMessage("Восстановление: "+(work==null?"ожидание":"активно")+", изменений: "+dirty.size()+", в очереди: "+scheduled.size());
            return true;
        }
        if(work!=null)sender.sendMessage("Восстановление уже идёт.");
        else if(dirty.isEmpty()){queueDroppedItems();sender.sendMessage("Изменённых блоков нет. Лежащие на арене предметы перенесутся на поверхность.");}
        else startReset();
        return true;
    }
}
