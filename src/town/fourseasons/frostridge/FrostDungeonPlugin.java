package town.fourseasons.frostridge;

import com.ticxo.modelengine.api.ModelEngineAPI;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormats;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.session.ClipboardHolder;
import com.sk89q.worldedit.function.operation.Operations;
import io.lumine.mythic.bukkit.MythicBukkit;
import io.lumine.mythic.core.mobs.ActiveMob;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.player.*;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/** Templates are never battle instances. Each team owns one disposable world. */
public final class FrostDungeonPlugin extends JavaPlugin implements Listener,TabCompleter {
    public NamespacedKey ownerKey;
    private InstanceWorldStore worlds;
    private PartyBridge parties;
    private CompletionLimiter completions;
    private final Map<String,DungeonDefinition> definitions=new LinkedHashMap<>();
    private final Map<UUID,Reservation> reservations=new LinkedHashMap<>();
    private final Map<String,Reservation> byParty=new HashMap<>();
    private final Map<UUID,Reservation> byMember=new HashMap<>();
    private final Map<UUID,Reservation> byWorld=new HashMap<>();
    private final Set<String> pendingWorlds=new LinkedHashSet<>();
    private final Set<String> retiringNow=new HashSet<>();
    private final Set<String> editing=new HashSet<>();
    private final Map<UUID,ReturnPoint> returnPoints=new LinkedHashMap<>();
    private final Map<UUID,Location[]> portalSelection=new HashMap<>();
    private final Map<String,Portal> portals=new LinkedHashMap<>();
    private final Map<UUID,Long> portalCooldown=new HashMap<>();
    private final Set<UUID> recoveryTeleports=new HashSet<>();
    private File stateFile,portalFile;
    private boolean shuttingDown;
    private static final class Reservation {
        final UUID id;String key;final UUID leader;final int initialPartySize;final DungeonDefinition definition;final Set<UUID> members;
        final Map<UUID,Player> waiting=new LinkedHashMap<>();DungeonRun run;World world;
        Reservation(UUID id,String key,UUID leader,int initialPartySize,DungeonDefinition def,Set<UUID> members){this.id=id;this.key=key;this.leader=leader;this.initialPartySize=initialPartySize;definition=def;this.members=new LinkedHashSet<>(members);}
    }
    private record ReturnPoint(String world,double x,double y,double z,float yaw,float pitch){
        static ReturnPoint of(Location l){return new ReturnPoint(l.getWorld().getName(),l.getX(),l.getY(),l.getZ(),l.getYaw(),l.getPitch());}
        Location resolve(){World w=Bukkit.getWorld(world);return w==null?null:new Location(w,x,y,z,yaw,pitch);}
    }
    private record Portal(String name,String dungeon,String world,int x0,int x1,int y0,int y1,int z0,int z1){
        boolean inside(Location l){return l!=null&&l.getWorld().getName().equals(world)&&l.getX()>=x0&&l.getX()<x1+1&&l.getY()>=y0&&l.getY()<y1+1&&l.getZ()>=z0&&l.getZ()<z1+1;}
    }
    @Override public void onEnable(){
        saveDefaultConfig();migrateAdmissionDefaults();migrateCapacityDefaults();ownerKey=new NamespacedKey(this,"run_owner");
        stateFile=new File(getDataFolder(),"instances-state.yml");portalFile=new File(getDataFolder(),"entrances.yml");
        loadCompletionLimiter();
        worlds=new InstanceWorldStore(this);
        Bukkit.getPluginManager().registerEvents(this,this);Objects.requireNonNull(getCommand("frdungeon")).setTabCompleter(this);
        installMobs();loadDefinitions();loadPortals();loadState();recoverLegacyRun();
        Bukkit.getScheduler().runTaskTimer(this,this::tick,20,20);
        Bukkit.getScheduler().runTaskLater(this,this::retirePending,100);
        getLogger().info("Dungeon instances: "+definitions.size()+" templates, independent MMOCore teams, capacity="+capacityDescription()+".");
    }
    @Override public void onDisable(){
        shuttingDown=true;for(Reservation r:List.copyOf(reservations.values()))if(r.run!=null)r.run.stop("服务器停止，副本已中止，返回入场前位置。");
        saveState();if(worlds!=null)worlds.close();
    }
    @Override public ChunkGenerator getDefaultWorldGenerator(String name,String id){return InstanceWorldStore.isTemplateName(name)||InstanceWorldStore.isInstanceName(name)?InstanceWorldStore.voidGenerator():null;}
    private void installMobs(){
        File file=new File(Objects.requireNonNull(Bukkit.getPluginManager().getPlugin("MythicMobs")).getDataFolder(),"Mobs/frd_frost_ridge.yml");
        if(file.exists())return;
        try{Files.createDirectories(file.toPath().getParent());try(InputStream in=Objects.requireNonNull(getResource("frd_mobs.yml"))){Files.copy(in,file.toPath());}getLogger().warning("Installed FRD mobs; run /mm reload before first entry.");}catch(IOException e){throw new IllegalStateException(e);}
    }
    private void loadDefinitions(){
        File folder=new File(getDataFolder(),"dungeons");folder.mkdirs();File defaultMap=new File(folder,"frost_ridge.yml");if(!defaultMap.exists())saveResource("dungeons/frost_ridge.yml",false);
        YamlConfiguration global=new YamlConfiguration();try{global.loadFromString(getConfig().saveToString());}catch(Exception e){throw new IllegalStateException(e);}
        Map<String,DungeonDefinition> found=new LinkedHashMap<>();
        File[] files=folder.listFiles((f,n)->n.endsWith(".yml"));if(files==null)throw new IllegalStateException("Cannot read dungeon definitions");
        Arrays.sort(files,Comparator.comparing(File::getName));
        for(File file:files)try{String id=file.getName().substring(0,file.getName().length()-4);DungeonDefinition def=new DungeonDefinition(id,file,global);worlds.protectTemplateRegistration(def.template());found.put(id,def);}catch(Exception e){getLogger().log(Level.SEVERE,"Dungeon definition not enabled: "+file.getName(),e);}
        definitions.clear();definitions.putAll(found);
    }
    public DungeonDefinition getDefinition(String id){return definitions.get(id);}
    public InstanceWorldStore getWorldStore(){return worlds;}
    private void migrateAdmissionDefaults(){
        File file=new File(getDataFolder(),"config.yml");
        YamlConfiguration stored=YamlConfiguration.loadConfiguration(file);
        if(stored.getInt("party.entry-schema",0)>=1)return;
        try{if(file.exists())Files.copy(file.toPath(),file.toPath().resolveSibling("config-before-entry-2.0.2-"+System.currentTimeMillis()+".yml"));}
        catch(IOException e){throw new IllegalStateException("无法备份副本人数配置，已停止自动修改。",e);}
        getConfig().set("party.minimum",1);getConfig().set("party.maximum",5);getConfig().set("party.allow-solo",true);
        getConfig().set("completion.auto-reset",true);getConfig().set("completion.reset-delay-seconds",300);
        getConfig().set("limits.enabled",true);getConfig().set("limits.completions-per-hour",4);
        getConfig().set("party.entry-schema",1);saveConfig();
        getLogger().info("副本入口已更新为1–5人；原人数配置已备份，其他设置保留。");
    }
    private void migrateCapacityDefaults(){
        YamlConfiguration stored=YamlConfiguration.loadConfiguration(new File(getDataFolder(),"config.yml"));
        if(stored.getInt("instances.capacity-schema",0)<1){getConfig().set("instances.max-active",0);getConfig().set("instances.capacity-schema",1);saveConfig();}
    }
    public int getInstanceCapacity(){return Math.max(0,getConfig().getInt("instances.max-active",0));}
    private String capacityDescription(){int n=getInstanceCapacity();return n==0?"无固定上限":String.valueOf(n);}
    public void setInstanceCapacity(int n){if(n<0)throw new IllegalArgumentException("上限须为非负整数，0表示无上限");getConfig().set("instances.max-active",n);getConfig().set("instances.capacity-schema",1);saveConfig();}
    public UUID getInstanceFor(UUID player){Reservation r=byMember.get(player);return r==null?null:r.id;}
    private void loadCompletionLimiter(){completions=new CompletionLimiter(new File(getDataFolder(),"completion-history.yml"),getConfig().getInt("limits.completions-per-hour",4),3600000);}
    public void recordCompletion(UUID run,Collection<UUID> members){if(getConfig().getBoolean("limits.enabled",true))completions.record(run,members,System.currentTimeMillis());}
    private void checkCompletionLimit(Player player){
        if(!getConfig().getBoolean("limits.enabled",true))return;
        long wait=completions.retryAfter(player.getUniqueId(),System.currentTimeMillis());
        if(wait>0)throw new IllegalStateException("你已爆本：1小时内最多通关 "+getConfig().getInt("limits.completions-per-hour",4)+" 次，请 "+((wait+59999)/60000)+" 分钟后再试。");
    }
    public DungeonRun getRun(UUID id){Reservation r=reservations.get(id);return r==null?null:r.run;}
    public String getDungeonLocation(Player player){
        Reservation r=byWorld.get(player.getWorld().getUID());
        if(r!=null&&r.run!=null)return r.run.locationName(player.getLocation());
        for(DungeonDefinition def:definitions.values())if(def.template().equals(player.getWorld().getName()))return def.locationName(player.getLocation(),def.x(),def.y(),def.z());
        return null;
    }
    private boolean eligible(Player p){return p.isOnline()&&!p.isDead()&&(p.getGameMode()==GameMode.SURVIVAL||p.getGameMode()==GameMode.ADVENTURE)&&p.hasPermission("fourseasons.frostdungeon.play");}
    private void enter(Player player,String id){
        DungeonDefinition def=definitions.get(id);if(def==null){player.sendMessage("未知副本："+id);return;}
        Reservation existing=byMember.get(player.getUniqueId());if(existing!=null){joinReserved(player,def,existing);return;}
        try{if(parties==null)parties=new PartyBridge(this);enterWithSnapshot(player,id,parties.snapshot(player));}
        catch(Throwable e){player.sendMessage("§c"+message(e));getLogger().log(Level.WARNING,"Entry refused: "+player.getName(),e);}
    }
    void enterWithSnapshot(Player player,String id,PartyBridge.PartySnapshot snapshot){
        DungeonDefinition def=definitions.get(id);if(def==null)throw new IllegalArgumentException("未知副本 "+id);
        if(shuttingDown||!eligible(player))throw new IllegalStateException("请以生存或冒险模式进入；玩家需在线、存活且拥有副本权限。");
        Reservation existing=byMember.get(player.getUniqueId());if(existing!=null){joinReserved(player,def,existing);return;}
        checkCompletionLimit(player);
        if(!snapshot.members().contains(player.getUniqueId()))throw new IllegalArgumentException("队伍快照中没有入场玩家");
        String key=id+"|"+snapshot.key();Reservation same=byParty.get(key);
        if(same==null&&snapshot.key().startsWith("mmocore:")){
            Reservation leaderRun=byMember.get(snapshot.leader());
            if(leaderRun!=null&&leaderRun.definition.id().equals(id)
                    &&leaderRun.leader.equals(snapshot.leader())&&leaderRun.key.equals(id+"|solo:"+snapshot.leader()))same=leaderRun;
        }
        if(same!=null){admitLateParty(same,key,snapshot,player);joinReserved(player,def,same);return;}
        int minimum=getConfig().getBoolean("party.allow-solo",true)?1:getConfig().getInt("party.minimum",1),maximum=getConfig().getInt("party.maximum",5);
        if(snapshot.members().size()<minimum)throw new IllegalStateException("此副本需要 "+minimum+"–"+maximum+" 人组队；当前 "+snapshot.members().size()+" 人。");
        int capacity=getInstanceCapacity();if(capacity>0&&reservations.size()>=capacity)throw new IllegalStateException("副本实例已满，请稍后进入。");
        if(editing.contains(def.template()))throw new IllegalStateException("管理员正在保存模板，请稍后进入。");
        Reservation leaderRun=byMember.get(snapshot.leader());if(leaderRun!=null)throw new IllegalStateException("队长已有其他进行中的副本，请先完成或退出原副本。");
        Reservation r=new Reservation(UUID.randomUUID(),key,snapshot.leader(),Math.min(maximum,snapshot.members().size()),def,Set.of(player.getUniqueId()));r.waiting.put(player.getUniqueId(),player);
        reservations.put(r.id,r);byParty.put(key,r);for(UUID member:r.members)byMember.put(member,r);
        pendingWorlds.add(InstanceWorldStore.instanceName(r.id));saveState();player.sendMessage("§b正在准备 "+def.name()+" 的独立实例，请留在入口等待。");
        worlds.createInstance(def.template(),r.id).whenComplete((world,error)->onMain(()->{
            if(shuttingDown||!reservations.containsKey(r.id)){if(world!=null)pendingWorlds.add(world.getName());saveState();return;}
            if(error!=null){failReservation(r,"副本准备失败："+message(error),error);return;}
            r.world=world;byWorld.put(world.getUID(),r);
            try{
                Player first=r.waiting.values().stream().filter(this::eligible).findFirst().orElseThrow(()->new IllegalStateException("所有等待入场的玩家已离线"));
                r.run=new DungeonRun(this,def,r.id,world,r.members,r.initialPartySize);r.run.begin(first);
                for(Player waiting:List.copyOf(r.waiting.values()))if(waiting!=first&&eligible(waiting))r.run.joinPlayer(waiting);
                r.waiting.clear();saveState();
            }catch(Throwable failure){failReservation(r,"副本启动失败："+message(failure),failure);}
        }));
    }
    private void admitLateParty(Reservation r,String key,PartyBridge.PartySnapshot snapshot,Player entrant){
        int maximum=getConfig().getInt("party.maximum",5);
        Set<UUID> additions=new LinkedHashSet<>();if(!r.members.contains(entrant.getUniqueId()))additions.add(entrant.getUniqueId());
        boolean arrived=r.run!=null&&r.run.hasEntered(entrant.getUniqueId());
        int occupied=r.run==null?r.waiting.size():r.run.memberCount();
        if(!arrived&&occupied>=maximum)throw new IllegalStateException("副本已满，本轮最多 "+maximum+" 人。");
        Reservation other=byMember.get(entrant.getUniqueId());if(other!=null&&other!=r)throw new IllegalStateException("你已有另一局副本，请先退出原队副本。");
        if(!additions.isEmpty()&&r.run!=null&&!r.run.canAdmitNewMembers())throw new IllegalStateException("本轮已通关或结束，新队员请下一轮进入。");
        // All checks happen before rekeying a solo run or reserving new members.
        if(!key.equals(r.key)){byParty.remove(r.key,r);r.key=key;byParty.put(key,r);}
        if(!additions.isEmpty()){
            if(r.run!=null)r.run.admitMembers(additions);
            r.members.addAll(additions);for(UUID member:additions)byMember.put(member,r);
        }
        saveState();
    }
    private void joinReserved(Player p,DungeonDefinition def,Reservation r){
        if(!eligible(p)){p.sendMessage("请以生存或冒险模式入场。");return;}
        if(!r.definition.id().equals(def.id())){p.sendMessage("你已经属于 "+r.definition.name()+" 的实例，请先退出。");return;}
        if(r.run!=null&&!r.run.hasEntered(p.getUniqueId())&&r.run.memberCount()>=getConfig().getInt("party.maximum",5)){
            p.sendMessage("§c副本已满，本轮最多 "+getConfig().getInt("party.maximum",5)+" 人。");return;
        }
        if(r.run!=null&&!r.run.hasEntered(p.getUniqueId())&&!r.run.isComplete()){
            try{checkCompletionLimit(p);}catch(IllegalStateException error){p.sendMessage("§c"+error.getMessage());return;}
        }
        if(r.run==null){r.waiting.put(p.getUniqueId(),p);p.sendMessage("同队实例正在准备，你会加入同一个副本。");return;}
        if(!r.run.joinPlayer(p))p.sendMessage("无法加入原实例，请查看状态或稍后重试。");
    }
    private void failReservation(Reservation r,String text,Throwable error){
        for(Player p:r.waiting.values())p.sendMessage("§c"+text);getLogger().log(Level.WARNING,text,error);
        if(r.run!=null&&!r.run.isFinished())r.run.stop(text);else release(r);saveState();
    }
    public void runFinished(DungeonRun run){Reservation r=reservations.get(run.getInstanceId());if(r!=null)release(r);}
    private void release(Reservation r){
        reservations.remove(r.id);byParty.remove(r.key,r);for(UUID id:r.members)byMember.remove(id,r);if(r.world!=null)byWorld.remove(r.world.getUID(),r);
        pendingWorlds.add(InstanceWorldStore.instanceName(r.id));saveState();if(!shuttingDown)Bukkit.getScheduler().runTaskLater(this,this::retirePending,20);
    }
    public void rememberReturn(UUID id,Location at){returnPoints.put(id,ReturnPoint.of(at));saveState();}
    public void forgetReturn(UUID id){if(returnPoints.remove(id)!=null)saveState();}
    private void onMain(Runnable action){if(shuttingDown||!isEnabled())return;if(Bukkit.isPrimaryThread())action.run();else Bukkit.getScheduler().runTask(this,action);}
    private void tick(){
        for(Reservation r:List.copyOf(reservations.values()))if(r.run!=null)r.run.tick();
        if(!pendingWorlds.isEmpty()&&Bukkit.getCurrentTick()%100==0)retirePending();
    }
    private void retirePending(){
        if(shuttingDown)return;
        Set<String> active=new HashSet<>();for(Reservation r:reservations.values())active.add(InstanceWorldStore.instanceName(r.id));
        for(String name:List.copyOf(pendingWorlds)){
            if(active.contains(name)||retiringNow.contains(name))continue;
            if(!worlds.isOwned(name)){if(!new File(Bukkit.getWorldContainer(),name).exists()){pendingWorlds.remove(name);saveState();}continue;}
            World world=Bukkit.getWorld(name);
            if(world!=null){for(Player p:List.copyOf(world.getPlayers()))returnOrFallback(p);if(!world.getPlayers().isEmpty())continue;purgeWorld(world);}
            retiringNow.add(name);worlds.retireOwned(name).whenComplete((ok,error)->onMain(()->{retiringNow.remove(name);if(error==null&&Boolean.TRUE.equals(ok))pendingWorlds.remove(name);else getLogger().log(Level.WARNING,"Instance retained for safe cleanup: "+name,error);saveState();}));
        }
    }
    private void purgeWorld(World world){for(Entity e:List.copyOf(world.getEntities()))if(!(e instanceof Player))removeEntity(e);}
    private void removeEntity(Entity e){
        try{var modeled=ModelEngineAPI.getModeledEntity(e.getUniqueId());if(modeled!=null)modeled.destroy();ModelEngineAPI.removeModeledEntity(e.getUniqueId());}catch(Throwable error){getLogger().warning("Model cleanup "+e.getUniqueId()+": "+message(error));}
        try{MythicBukkit.inst().getMobManager().getActiveMob(e.getUniqueId()).ifPresent(ActiveMob::remove);}catch(Throwable ignored){}
        if(e.isValid())e.remove();
    }
    private void returnOrFallback(Player player){
        ReturnPoint point=returnPoints.get(player.getUniqueId());Location to=point==null?null:point.resolve();
        if(to==null)to=Bukkit.getWorlds().stream().filter(w->!InstanceWorldStore.isInstanceName(w.getName())&&!InstanceWorldStore.isTemplateName(w.getName())).findFirst().map(World::getSpawnLocation).orElse(null);
        if(to!=null&&!player.isDead()){recoveryTeleports.add(player.getUniqueId());try{if(player.teleport(to))forgetReturn(player.getUniqueId());}finally{recoveryTeleports.remove(player.getUniqueId());}}
    }
    private void saveState(){
        if(stateFile==null)return;YamlConfiguration data=new YamlConfiguration();data.set("version",2);data.set("pending-worlds",List.copyOf(pendingWorlds));
        for(var e:returnPoints.entrySet()){String s="returns."+e.getKey()+".";ReturnPoint p=e.getValue();data.set(s+"world",p.world);data.set(s+"x",p.x);data.set(s+"y",p.y);data.set(s+"z",p.z);data.set(s+"yaw",p.yaw);data.set(s+"pitch",p.pitch);}
        for(Reservation r:reservations.values()){String s="reservations."+r.id+".";data.set(s+"dungeon",r.definition.id());data.set(s+"key",r.key);data.set(s+"leader",r.leader.toString());data.set(s+"members",r.members.stream().map(UUID::toString).toList());data.set(s+"world",InstanceWorldStore.instanceName(r.id));}
        try{getDataFolder().mkdirs();Path temp=stateFile.toPath().resolveSibling(stateFile.getName()+".tmp");data.save(temp.toFile());try{Files.move(temp,stateFile.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException e){Files.move(temp,stateFile.toPath(),StandardCopyOption.REPLACE_EXISTING);}}
        catch(IOException e){getLogger().log(Level.SEVERE,"Cannot save instance recovery state",e);}
    }
    private void loadState(){
        if(!stateFile.exists())return;YamlConfiguration data=YamlConfiguration.loadConfiguration(stateFile);pendingWorlds.addAll(data.getStringList("pending-worlds"));
        var section=data.getConfigurationSection("returns");if(section!=null)for(String raw:section.getKeys(false))try{String s=raw+".";returnPoints.put(UUID.fromString(raw),new ReturnPoint(section.getString(s+"world"),section.getDouble(s+"x"),section.getDouble(s+"y"),section.getDouble(s+"z"),(float)section.getDouble(s+"yaw"),(float)section.getDouble(s+"pitch")));}catch(Exception e){getLogger().warning("Skipped invalid return point "+raw);}
        var saved=data.getConfigurationSection("reservations");if(saved!=null)for(String id:saved.getKeys(false)){String name=saved.getString(id+".world");if(InstanceWorldStore.isInstanceName(name))pendingWorlds.add(name);}
        saveState(); // Interrupted runs are aborted; rewards and bosses are never restarted from a saved clock.
    }
    private void recoverLegacyRun(){
        File old=new File(getDataFolder(),"state.yml");if(!old.exists())return;YamlConfiguration data=YamlConfiguration.loadConfiguration(old);if(data.getInt("version",1)!=1||data.getString("migrated-to-instances")!=null)return;
        try{
            File backup=new File(getDataFolder(),"state-v1-before-instances.yml");if(!backup.exists())Files.copy(old.toPath(),backup.toPath());
            for(String section:List.of("returns","pending-returns")){var locations=data.getConfigurationSection(section);if(locations!=null)for(String raw:locations.getKeys(false))try{Location l=locations.getLocation(raw);if(l!=null&&l.getWorld()!=null)returnPoints.put(UUID.fromString(raw),ReturnPoint.of(l));}catch(Exception ignored){}}
            String oldRun=data.getString("run");
            for(World w:Bukkit.getWorlds())for(Entity e:List.copyOf(w.getEntities()))if(oldRun!=null&&oldRun.equals(e.getPersistentDataContainer().get(ownerKey,PersistentDataType.STRING)))removeEntity(e);
            for(Map<?,?> gate:data.getMapList("gates")){World w=Bukkit.getWorld(UUID.fromString(gate.get("world").toString()));if(w!=null)w.getBlockAt(((Number)gate.get("x")).intValue(),((Number)gate.get("y")).intValue(),((Number)gate.get("z")).intValue()).setBlockData(Bukkit.createBlockData(gate.get("data").toString()),false);}
            data.set("migrated-to-instances",true);data.save(old);saveState();
        }catch(Exception e){getLogger().log(Level.WARNING,"Legacy run state preserved for manual recovery",e);}
    }
    private void loadPortals(){if(!portalFile.exists())return;YamlConfiguration d=YamlConfiguration.loadConfiguration(portalFile);var s=d.getConfigurationSection("portals");if(s==null)return;for(String n:s.getKeys(false)){String q=n+".";portals.put(n,new Portal(n,s.getString(q+"dungeon"),s.getString(q+"world"),s.getInt(q+"x0"),s.getInt(q+"x1"),s.getInt(q+"y0"),s.getInt(q+"y1"),s.getInt(q+"z0"),s.getInt(q+"z1")));}}
    private void savePortals(){YamlConfiguration d=new YamlConfiguration();for(Portal p:portals.values()){String s="portals."+p.name+".";d.set(s+"dungeon",p.dungeon);d.set(s+"world",p.world);d.set(s+"x0",p.x0);d.set(s+"x1",p.x1);d.set(s+"y0",p.y0);d.set(s+"y1",p.y1);d.set(s+"z0",p.z0);d.set(s+"z1",p.z1);}try{d.save(portalFile);}catch(IOException e){throw new IllegalStateException(e);}}
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args){
        String sub=args.length==0?"status":args[0].toLowerCase(Locale.ROOT);
        try{
            if(sub.equals("enter")){if(!(sender instanceof Player p)){sender.sendMessage("请玩家执行 /frdungeon enter <副本ID>");return true;}if(args.length!=2){p.sendMessage("/frdungeon enter frost_ridge");return true;}enter(p,args[1]);return true;}
            if(Set.of("leave","rejoin","claim","return").contains(sub)){if(sender instanceof Player p){Reservation r=byMember.get(p.getUniqueId());if(r!=null&&r.run!=null)r.run.playerCommand(p,sub);else p.sendMessage("你没有正在进行的副本。");}return true;}
            if(sub.equals("status")&&!sender.hasPermission("fourseasons.frostdungeon.admin")){if(sender instanceof Player p){Reservation r=byMember.get(p.getUniqueId());p.sendMessage(r==null?"没有正在进行的副本":r.run==null?"实例准备中":r.run.status());}return true;}
            if(!sender.hasPermission("fourseasons.frostdungeon.admin")){sender.sendMessage("没有管理权限。");return true;}
            switch(sub){
                case "status" -> {sender.sendMessage("独立实例 "+reservations.size()+"；新实例上限 "+capacityDescription()+"；待清理 "+pendingWorlds.size());for(Reservation r:reservations.values())sender.sendMessage(r.id+" "+(r.run==null?"正在准备 "+r.definition.name():r.run.status()));}
                case "capacity" -> {if(args.length==1){sender.sendMessage("新实例上限："+capacityDescription());break;}if(args.length!=2)throw new IllegalArgumentException("/frdungeon capacity unlimited|0|正整数");String value=args[1].toLowerCase(Locale.ROOT);int n=Set.of("unlimited","不限","无上限").contains(value)?0:Integer.parseInt(value);setInstanceCapacity(n);sender.sendMessage("新实例上限已设为 "+capacityDescription()+"；运行中的副本继续保留。");}
                case "reload" -> {if(!reservations.isEmpty())throw new IllegalStateException("请等运行中实例结束后再重载地图配置。");reloadConfig();loadCompletionLimiter();loadDefinitions();loadPortals();sender.sendMessage("副本定义、人数、通关次数与入口已重载。");}
                case "reset" -> {if(args.length!=2)throw new IllegalArgumentException("/frdungeon reset <实例UUID>");Reservation r=reservations.get(UUID.fromString(args[1]));if(r==null)throw new IllegalArgumentException("实例不存在");if(r.run!=null)r.run.stop("管理员已重置本实例。");else failReservation(r,"管理员取消了实例准备",new IllegalStateException("cancelled"));}
                case "start" -> {if(args.length<3)throw new IllegalArgumentException("/frdungeon start <副本ID> <玩家1> [玩家2...]");List<Player> players=new ArrayList<>();for(int i=2;i<args.length;i++){Player p=Bukkit.getPlayerExact(args[i]);if(p==null||!eligible(p))throw new IllegalArgumentException("不可入场玩家 "+args[i]);players.add(p);}startPlayers(args[1],players);}
                case "template" -> templateCommand(sender,args);
                case "portal" -> portalCommand(sender,args);
                default -> sender.sendMessage("/frdungeon enter <ID> | status | capacity unlimited|正整数 | template create/build/tp <ID> | portal pos1/pos2/create | reset <UUID> | leave | rejoin | claim | return");
            }
        }catch(Throwable e){sender.sendMessage("§c"+message(e));getLogger().log(Level.WARNING,"Dungeon command refused",e);}return true;
    }
    private void startPlayers(String id,List<Player> players){
        if(players.isEmpty())throw new IllegalArgumentException("至少指定一名玩家。");
        int maximum=getConfig().getInt("party.maximum",5);if(players.size()>maximum)throw new IllegalStateException("副本已满，本轮最多 "+maximum+" 人。");
        LinkedHashSet<UUID> ids=new LinkedHashSet<>();
        for(Player player:players){if(!eligible(player)||!ids.add(player.getUniqueId()))throw new IllegalArgumentException("入场名单包含无效或重复玩家。");if(byMember.containsKey(player.getUniqueId()))throw new IllegalStateException("名单中有玩家正在其他副本，请先退出。");checkCompletionLimit(player);}
        PartyBridge.PartySnapshot snapshot=new PartyBridge.PartySnapshot("admin:"+UUID.randomUUID(),players.getFirst().getUniqueId(),ids);
        for(Player player:players)enterWithSnapshot(player,id,snapshot);
    }
    private void templateCommand(CommandSender sender,String[] args){
        if(args.length!=3)throw new IllegalArgumentException("/frdungeon template create|build|tp <副本ID>");DungeonDefinition def=definitions.get(args[2]);if(def==null)throw new IllegalArgumentException("先配置 dungeons/"+args[2]+".yml 的地图和战斗流程。");
        switch(args[1]){
            case "create" -> {World w=worlds.createTemplate(def.template());sender.sendMessage("空模板已创建 "+w.getName()+"；执行 /frdungeon template build "+def.id()+" 导入矿城地图。");}
            case "tp" -> {if(!(sender instanceof Player p))throw new IllegalArgumentException("模板传送需要玩家执行");World w=worlds.loadTemplate(def.template());Location camp=new Location(w,def.x()+85.5,def.y()+17,def.z()+196.5);p.teleport(camp.getBlock().isPassable()&&!camp.clone().subtract(0,1,0).getBlock().isPassable()?camp:w.getSpawnLocation());}
            case "build" -> buildTemplate(sender,def);
            default -> throw new IllegalArgumentException("模板操作 create、build 或 tp");
        }
    }
    private void buildTemplate(CommandSender sender,DungeonDefinition def){
        if(reservations.values().stream().anyMatch(r->r.definition.id().equals(def.id())))throw new IllegalStateException("此副本仍有实例运行，请先等其结束。");
        World world=worlds.loadTemplate(def.template());if(!world.getPlayers().isEmpty())throw new IllegalStateException("请所有人离开模板世界后再导入。");if(!editing.add(def.template()))throw new IllegalStateException("模板正在导入。");
        File file=new File(Bukkit.getPluginManager().getPlugin("FastAsyncWorldEdit").getDataFolder(),"schematics/"+def.schematic());
        if(!file.isFile()){editing.remove(def.template());throw new IllegalArgumentException("缺少地图文件 "+file);}
        if(world.getPersistentDataContainer().has(new NamespacedKey(this,"template_built"))){editing.remove(def.template());throw new IllegalStateException("模板已有导入记录，已保护你的修改；要重建请使用一个新的模板世界名称。");}
        sender.sendMessage("正在导入矿城地图，完成前请勿进入模板世界。");
        CompletableFuture.runAsync(()->{try{var format=ClipboardFormats.findByFile(file);if(format==null)throw new IOException("Unknown schematic format");try(var in=new FileInputStream(file);var reader=format.getReader(in);var edit=WorldEdit.getInstance().newEditSession(BukkitAdapter.adapt(world))){var clipboard=reader.read();try(var holder=new ClipboardHolder(clipboard)){Operations.complete(holder.createPaste(edit).to(BlockVector3.at(0,def.pasteY(),0)).ignoreAirBlocks(false).build());}edit.flushSession();}}catch(Exception e){throw new IllegalStateException(e);}}).whenComplete((v,error)->onMain(()->{
            editing.remove(def.template());if(error!=null){sender.sendMessage("导入失败："+message(error));getLogger().log(Level.SEVERE,"Template paste failed",error);return;}
            world.getPersistentDataContainer().set(new NamespacedKey(this,"template_built"),PersistentDataType.BYTE,(byte)1);world.setSpawnLocation(new Location(world,def.x()+85.5,def.y()+17,def.z()+196.5,180,0));world.save();
            sender.sendMessage("模板地图已导入并保存。可进入MMOCore队伍后 /frdungeon enter "+def.id()+"；入口只传送到队伍实例。");
        }));
    }
    private void portalCommand(CommandSender sender,String[] args){
        if(!(sender instanceof Player p))throw new IllegalArgumentException("入口框选需要玩家执行");if(args.length<2)throw new IllegalArgumentException("/frdungeon portal pos1|pos2|create <入口名> <副本ID>|remove <入口名>");
        if(args[1].equals("pos1")||args[1].equals("pos2")){Location[] points=portalSelection.computeIfAbsent(p.getUniqueId(),u->new Location[2]);points[args[1].equals("pos1")?0:1]=p.getLocation().getBlock().getLocation();p.sendMessage("已记录 "+args[1]+" "+p.getLocation().getBlockX()+","+p.getLocation().getBlockY()+","+p.getLocation().getBlockZ());return;}
        if(args[1].equals("remove")&&args.length==3){portals.remove(args[2]);savePortals();p.sendMessage("入口已移除");return;}
        if(!args[1].equals("create")||args.length!=4||!args[2].matches("[a-z0-9_-]{1,40}")||!definitions.containsKey(args[3]))throw new IllegalArgumentException("/frdungeon portal create <入口英文名> <副本ID>");
        Location[] q=portalSelection.get(p.getUniqueId());if(q==null||q[0]==null||q[1]==null||q[0].getWorld()!=q[1].getWorld())throw new IllegalArgumentException("先在同一个世界记录入口区域pos1/pos2");
        if(InstanceWorldStore.isInstanceName(q[0].getWorld().getName())||InstanceWorldStore.isTemplateName(q[0].getWorld().getName()))throw new IllegalArgumentException("入口应放在主城或副本大厅");
        Portal portal=new Portal(args[2],args[3],q[0].getWorld().getName(),Math.min(q[0].getBlockX(),q[1].getBlockX()),Math.max(q[0].getBlockX(),q[1].getBlockX()),Math.min(q[0].getBlockY(),q[1].getBlockY()),Math.max(q[0].getBlockY(),q[1].getBlockY()),Math.min(q[0].getBlockZ(),q[1].getBlockZ()),Math.max(q[0].getBlockZ(),q[1].getBlockZ()));
        long size=(long)(portal.x1-portal.x0+1)*(portal.y1-portal.y0+1)*(portal.z1-portal.z0+1);if(size>4096)throw new IllegalArgumentException("入口框选过大，最多4096格");portals.put(portal.name,portal);savePortals();p.sendMessage("入口已绑定 "+definitions.get(portal.dungeon).name()+"；按队伍分配独立实例。");
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void portalMove(PlayerMoveEvent event){
        if(event.getTo()==null||event.getFrom().getBlockX()==event.getTo().getBlockX()&&event.getFrom().getBlockY()==event.getTo().getBlockY()&&event.getFrom().getBlockZ()==event.getTo().getBlockZ())return;
        Player p=event.getPlayer();if(!eligible(p))return;long now=System.currentTimeMillis();if(now<portalCooldown.getOrDefault(p.getUniqueId(),0L))return;
        for(Portal portal:portals.values())if(portal.inside(event.getTo())&&!portal.inside(event.getFrom())){portalCooldown.put(p.getUniqueId(),now+5000);Bukkit.getScheduler().runTask(this,()->{if(eligible(p)&&portal.inside(p.getLocation()))enter(p,portal.dungeon);});return;}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void blockVanillaPortal(PlayerPortalEvent event){
        for(Portal portal:portals.values())if(portal.inside(event.getFrom())||portal.inside(event.getPlayer().getLocation())){event.setCancelled(true);return;}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void privateWorldEntry(PlayerTeleportEvent event){
        if(event.getTo()==null||recoveryTeleports.contains(event.getPlayer().getUniqueId())||event.getPlayer().hasPermission("fourseasons.frostdungeon.admin"))return;
        World target=event.getTo().getWorld();String name=target.getName();
        if(InstanceWorldStore.isTemplateName(name)){event.setCancelled(true);event.getPlayer().sendMessage("地图模板只供管理员编辑，请从副本入口进入。");return;}
        if(InstanceWorldStore.isInstanceName(name)){Reservation r=byWorld.get(target.getUID());if(r==null||!r.members.contains(event.getPlayer().getUniqueId())){event.setCancelled(true);event.getPlayer().sendMessage("这是另一支队伍的独立实例。");}else if(r.run==null||!r.run.hasEntered(event.getPlayer().getUniqueId())){event.setCancelled(true);event.getPlayer().sendMessage("请从副本入口加入，不能绕过入场人数检查。");}}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void naturalSpawn(CreatureSpawnEvent event){
        String name=event.getLocation().getWorld().getName();if(!InstanceWorldStore.isTemplateName(name)&&!worlds.isOwned(name))return;
        switch(event.getSpawnReason()){case NATURAL,CHUNK_GEN,PATROL,RAID,REINFORCEMENTS,NETHER_PORTAL,SPAWNER,TRAP,INFECTION,VILLAGE_DEFENSE,VILLAGE_INVASION -> event.setCancelled(true);default->{}}
    }
    @EventHandler public void joined(PlayerJoinEvent event){Bukkit.getScheduler().runTaskLater(this,()->{Player p=event.getPlayer();Reservation r=byMember.get(p.getUniqueId());if(r!=null&&r.run!=null&&r.run.hasEntered(p.getUniqueId()))r.run.joinPlayer(p);else if(returnPoints.containsKey(p.getUniqueId()))returnOrFallback(p);},20);}
    @EventHandler(priority=EventPriority.HIGHEST) public void respawn(PlayerRespawnEvent event){if(byMember.containsKey(event.getPlayer().getUniqueId()))return;ReturnPoint p=returnPoints.get(event.getPlayer().getUniqueId());if(p!=null&&p.resolve()!=null){event.setRespawnLocation(p.resolve());forgetReturn(event.getPlayer().getUniqueId());}}
    @EventHandler public void quit(PlayerQuitEvent event){portalSelection.remove(event.getPlayer().getUniqueId());portalCooldown.remove(event.getPlayer().getUniqueId());}
    private static String message(Throwable t){while(t.getCause()!=null&&t.getCause()!=t)t=t.getCause();return t.getMessage()==null?t.getClass().getSimpleName():t.getMessage();}
    @Override public List<String> onTabComplete(CommandSender sender,Command command,String alias,String[] args){if(args.length==1)return List.of("enter","status","capacity","leave","rejoin","claim","return","template","portal","start","reset","reload").stream().filter(s->s.startsWith(args[0])).toList();if(args.length==2&&args[0].equals("capacity"))return List.of("unlimited","0","10","20");if(args.length==2&&(args[0].equals("enter")||args[0].equals("start")))return List.copyOf(definitions.keySet());if(args.length==2&&args[0].equals("template"))return List.of("create","build","tp");if(args.length==3&&args[0].equals("template"))return List.copyOf(definitions.keySet());return List.of();}
}
