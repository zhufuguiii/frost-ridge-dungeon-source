package town.fourseasons.frostridge;

import com.ticxo.modelengine.api.ModelEngineAPI;
import io.lumine.mythic.bukkit.BukkitAdapter;
import io.lumine.mythic.bukkit.MythicBukkit;
import io.lumine.mythic.bukkit.events.MythicMobDeathEvent;
import io.lumine.mythic.bukkit.events.MythicMobSpawnEvent;
import io.lumine.mythic.core.mobs.ActiveMob;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.logging.Level;

/** One isolated world; membership extensions are authorised by the controller. */
public final class DungeonRun implements Listener {
    public enum Stage { IDLE, WAVE, FORGE_READY, CLOUD, CLOUD_CLEAR, YETI, COMPLETE }
    private enum Role { WAVE, CLOUD, YETI, AUX }
    private record GateBlock(UUID world, int x, int y, int z, String data) {}
    private record Actor(Role role, int x, int z) {}
    private Stage stage = Stage.IDLE;
    private World world;
    private int ox, oy, oz;
    private UUID runId;
    private final LinkedHashSet<UUID> party = new LinkedHashSet<>();
    private final Map<UUID,Actor> actors = new LinkedHashMap<>();
    private final Map<UUID,Location> returns = new LinkedHashMap<>();
    private final Map<UUID,Location> pendingReturns = new LinkedHashMap<>();
    private final Set<UUID> claimed = new HashSet<>();
    private final Set<UUID> completedMembers = new HashSet<>();
    private final Set<UUID> respawning = new HashSet<>();
    private final Set<UUID> teleports = new HashSet<>();
    private final List<GateBlock> gateSnapshot = new ArrayList<>();
    private final List<Chunk> tickets = new ArrayList<>();
    private NamespacedKey ownerKey;
    private long started, completedAt, emptySince, lastSave;
    private boolean resetting, mutating;
    private File stateFile;

    private final FrostDungeonPlugin plugin;
    private final DungeonDefinition definition;
    private final UUID instanceId;
    private final int initialPartySize;
    private final Set<UUID> enrolled;
    private final org.bukkit.configuration.file.YamlConfiguration settings;
    private boolean finished;

    public DungeonRun(FrostDungeonPlugin plugin,DungeonDefinition definition,UUID id,World world,Set<UUID> enrolled) {
        this(plugin,definition,id,world,enrolled,enrolled.size());
    }
    public DungeonRun(FrostDungeonPlugin plugin,DungeonDefinition definition,UUID id,World world,Set<UUID> enrolled,int initialPartySize) {
        this.plugin=plugin;this.definition=definition;this.instanceId=id;this.runId=id;this.world=world;
        this.enrolled=new LinkedHashSet<>(enrolled);this.settings=definition.runSettings();
        this.initialPartySize=initialPartySize;
        ox=settings.getInt("origin.x",0);oy=settings.getInt("origin.y",48);oz=settings.getInt("origin.z",0);
        ownerKey=plugin.ownerKey;
        stateFile=new File(plugin.getDataFolder(),"runs/"+id+".yml");
        Bukkit.getPluginManager().registerEvents(this,plugin);
    }
    private org.bukkit.configuration.file.YamlConfiguration getConfig(){return settings;}
    private java.util.logging.Logger getLogger(){return plugin.getLogger();}
    private File getDataFolder(){return plugin.getDataFolder();}
    public UUID getInstanceId(){return instanceId;}
    public World getWorld(){return world;}
    public String getDungeonId(){return definition.id();}
    public boolean hasEntered(UUID id){return party.contains(id)&&returns.containsKey(id);}
    public boolean isEnrolled(UUID id){return enrolled.contains(id);}
    public boolean isFinished(){return finished;}
    public boolean isComplete(){return stage==Stage.COMPLETE;}
    public int memberCount(){return party.size();}
    public boolean canAdmitNewMembers(){return !finished&&stage!=Stage.IDLE&&stage!=Stage.COMPLETE;}
    void admitMembers(Set<UUID> additions){
        if(!canAdmitNewMembers())throw new IllegalStateException("本轮已结束，不能增加成员。");
        enrolled.addAll(additions);saveState();
    }
    public String status(){return definition.name()+"："+stage+"；已入场 "+party.size()+" / "+getConfig().getInt("party.maximum",5)+"；本次实体 "+actors.size();}
    private boolean owned(Entity e){return instanceId.toString().equals(e.getPersistentDataContainer().get(ownerKey,PersistentDataType.STRING));}
    public void stop(String reason){resetRun(reason,true);}
    private Location at(double x, double designY, double z) {
        return new Location(world, ox + x + .5, oy + designY + 16, oz + z + .5);
    }
    private Location camp() { Location l = at(85, 1, 196); l.setYaw(180); return l; }
    private Location refuge() { return at(34, -3, 155); }
    private Location arenaEntry() { Location l = at(80, -7, 68); l.setYaw(180); return l; }
    private boolean inRegion(Location l) {
        return world != null && l != null && l.getWorld() == world && l.getX() >= ox+getConfig().getInt("region.offset-x",0) && l.getX() < ox+getConfig().getInt("region.offset-x",0) + getConfig().getInt("region.width",160)
            && l.getZ() >= oz+getConfig().getInt("region.offset-z",0) && l.getZ() < oz+getConfig().getInt("region.offset-z",0) + getConfig().getInt("region.depth",224)
            && l.getY() >= oy && l.getY() < oy + getConfig().getInt("region.height",96);
    }
    private boolean box(Location l, int x0, int x1, int z0, int z1, int designFloor) {
        return inRegion(l) && l.getX() >= ox+x0 && l.getX() < ox+x1+1 && l.getZ() >= oz+z0 && l.getZ() < oz+z1+1
            && l.getY() >= oy+designFloor+16 && l.getY() < oy+designFloor+24;
    }
    private boolean arena(Location l) { return box(l, 48,111,10,73,-8); }
    private boolean treasure(Location l) { return box(l,124,141,30,45,-8); }
    private boolean refugeArea(Location l) { return box(l,22,45,145,162,-4); }
    private boolean member(Player p) { return stage != Stage.IDLE && hasEntered(p.getUniqueId()); }
    private boolean bypass(Player p) { return p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR; }
    private boolean fight() { return stage == Stage.WAVE || stage == Stage.CLOUD || stage == Stage.YETI; }
    private void say(String message) { for (UUID id:party) { Player p=Bukkit.getPlayer(id); if (p!=null) p.sendMessage("§b["+definition.name()+"] §f"+message); } }
    public String preflight() {
        if (world == null) return "尚未注册有效地图世界。先执行 /frdungeon setorigin <world> <最小角x> <最小角y> <最小角z>。";
        if (oy < world.getMinHeight() || oy+getConfig().getInt("region.height",96) > world.getMaxHeight()) return "地图高度超出世界边界。";
        for (String key:List.of("cloud", "yeti")) {
            String adapter=getConfig().getString("bosses."+key+".adapter", "");
            if (!Bukkit.getPluginManager().isPluginEnabled(adapter)) return "缺少或未启用 Boss 适配插件 "+adapter+"；不会生成替代 Boss。";
            String id=getConfig().getString("bosses."+key+".id", "");
            if (MythicBukkit.inst().getMobManager().getMythicMob(id).isEmpty()) return "未加载 Mythic Boss "+id+"。请安装既有 Boss 覆盖包并 /mm reload。";
            String model=getConfig().getString("bosses."+key+".model", "");
            if (ModelEngineAPI.getBlueprint(model)==null) return "ModelEngine 未注册模型 "+model+"；请检查既有蓝图及资源包。";
        }
        for (String id:List.of("FRD_FrozenMiner", "FRD_IceArcher"))
            if (MythicBukkit.inst().getMobManager().getMythicMob(id).isEmpty()) return "缺少私有小怪 "+id+"，请 /mm reload。";
        for (Location l:List.of(camp(),refuge(),arenaEntry(),at(87,-7,126),at(80,-7,42),at(133,-7,38))) {
            if (!l.getBlock().isPassable() || !l.clone().add(0,1,0).getBlock().isPassable() || l.clone().subtract(0,1,0).getBlock().isPassable())
                return "地图出生点不安全或地图尚未粘贴："+l.getBlockX()+","+l.getBlockY()+","+l.getBlockZ()+"。原点必须是 schematic 的最小角。";
        }
        return null;
    }
    public void begin(Player first) {
        if(stage!=Stage.IDLE||finished)throw new IllegalStateException("Run already started");
        String issue=preflight();if(issue!=null)throw new IllegalStateException(issue);
        captureGates();loadTickets();started=System.currentTimeMillis();emptySince=0;claimed.clear();stage=Stage.WAVE;
        setGate(103,true);setGate(76,false);saveState();
        if(!joinPlayer(first))throw new IllegalStateException("Entry teleport denied for "+first.getName());
        int count=getConfig().getInt("combat.wave-base-count",8)+(initialPartySize-1)*getConfig().getInt("combat.wave-per-extra-player",2);
        count=Math.max(1,Math.min(40,count));
        for(int i=0;i<count;i++)spawn(i%3==0?"FRD_IceArcher":"FRD_FrozenMiner",at(60+(i%8)*7,1,157+(i/8)*5),Role.WAVE);
        say("进入废弃矿街，清除守卫后前往冻结熔炉。死亡回到避风矿所，可用 /frdungeon rejoin 返回战区。");saveState();
    }
    public boolean joinPlayer(Player p) {
        if(!enrolled.contains(p.getUniqueId())||finished||stage==Stage.IDLE||p.isDead()||bypass(p))return false;
        UUID id=p.getUniqueId();boolean newArrival=!party.contains(id);
        if(stage==Stage.COMPLETE&&!completedMembers.contains(id)){p.sendMessage("本轮已通关，请下一轮进入。");return false;}
        if(newArrival&&party.size()>=getConfig().getInt("party.maximum",5)){p.sendMessage("§c副本已满，本轮最多 "+getConfig().getInt("party.maximum",5)+" 人。");return false;}
        if(newArrival){party.add(id);returns.put(id,p.getLocation().clone());plugin.rememberReturn(id,returns.get(id));saveState();}
        Location destination=stage==Stage.YETI?refuge():stage==Stage.CLOUD?refuge():camp();
        if(!safeTeleport(p,destination)){if(newArrival){party.remove(id);returns.remove(id);plugin.forgetReturn(id);}saveState();return false;}
        emptySince=0;return true;
    }
    public boolean playerCommand(Player p,String sub) {
        if(!member(p)){p.sendMessage("你没有进入正在进行的副本。");return false;}
        switch(sub){
            case "leave" -> leave(p,true);
            case "rejoin" -> {if(stage==Stage.COMPLETE||p.isDead())p.sendMessage("当前不能返回战斗。");else if(!refugeArea(p.getLocation()))p.sendMessage("请在避风矿所检查点返回战区。");else safeTeleport(p,stage==Stage.YETI?arenaEntry():stage==Stage.CLOUD?at(80,-7,134):at(85,1,164));}
            case "claim" -> claim(p);
            case "return" -> {if(stage==Stage.COMPLETE)safeTeleport(p,camp());else p.sendMessage("通关后可返回营地，退出请用 /frdungeon leave。");}
            default -> {return false;}
        }return true;
    }
    public String locationName(Location at){return definition.locationName(at,ox,oy,oz);}
    private Entity spawn(String id,Location l,Role role) {
        var type=MythicBukkit.inst().getMobManager().getMythicMob(id).orElseThrow(()->new IllegalStateException("Missing Mythic mob "+id));
        l=resolveSpawn(l);
        ActiveMob mob=type.spawn(BukkitAdapter.adapt(l),getConfig().getDouble("combat.level",1));
        if(mob==null||mob.getEntity()==null||!mob.getEntity().isValid()) throw new IllegalStateException("Mythic spawn cancelled/failed for "+id);
        Entity e=mob.getEntity().getBukkitEntity();tag(e,role);e.setPersistent(true);
        if(e instanceof Mob m) closestTarget(m);
        return e;
    }
    private Location resolveSpawn(Location requested) {
        // Decorations may occupy a chosen wave tile. Find a nearby floor on the SAME level.
        for(int radius=0;radius<=5;radius++)for(int x=-radius;x<=radius;x++)for(int z=-radius;z<=radius;z++) {
            if(Math.max(Math.abs(x),Math.abs(z))!=radius)continue;
            Location l=requested.clone().add(x,0,z);
            if(inRegion(l)&&l.getBlock().isPassable()&&l.clone().add(0,1,0).getBlock().isPassable()&&!l.clone().subtract(0,1,0).getBlock().isPassable())return l;
        }
        throw new IllegalStateException("No safe spawn floor near "+requested);
    }
    private void tag(Entity e,Role role) {
        if(runId==null) return;
        e.getPersistentDataContainer().set(ownerKey,PersistentDataType.STRING,runId.toString());
        actors.put(e.getUniqueId(),new Actor(role,e.getLocation().getBlockX(),e.getLocation().getBlockZ()));
    }
    private void closestTarget(Mob m) {
        Player closest=null;double distance=Double.MAX_VALUE;
        for(UUID id:party) { Player p=Bukkit.getPlayer(id);if(p==null||p.isDead()||bypass(p)||!inRegion(p.getLocation())||(stage==Stage.YETI&&!arena(p.getLocation())))continue;
            double d=m.getLocation().distanceSquared(p.getLocation());if(d<distance){distance=d;closest=p;} }
        if(m.getTarget()!=closest)m.setTarget(closest);
    }
    private void enter(Player p) {
        if(!member(p)||p.isDead()||bypass(p))return;
        if(stage==Stage.FORGE_READY&&box(p.getLocation(),62,111,108,139,-8)) {
            stage=Stage.CLOUD;saveState();spawn(getConfig().getString("bosses.cloud.id"),at(87,-7,126),Role.CLOUD);saveState();
            say("冻结熔炉守卫苏醒。击败云巨人开启北侧霜门。");
        } else if(stage==Stage.CLOUD_CLEAR&&box(p.getLocation(),68,91,84,99,-8)) {
            stage=Stage.YETI;saveState();
            // Move the complete online party before closing the rear gate, including late followers.
            for(UUID id:party) { Player online=Bukkit.getPlayer(id);if(online!=null&&!online.isDead())if(!safeTeleport(online,arenaEntry()))throw new IllegalStateException("Arena entry cancelled for "+online.getName()); }
            setGate(76,true);spawn(getConfig().getString("bosses.yeti.id"),at(80,-7,42),Role.YETI);saveState();
            say("最终霜门封闭，雪人已苏醒。复活后在避风矿所使用 /frdungeon rejoin。");
        } else if(stage==Stage.COMPLETE&&treasure(p.getLocation())) claim(p);
    }
    private void actorDied(UUID id) {
        Actor a=actors.remove(id);if(a==null||resetting)return;
        if(a.role()==Role.WAVE&&stage==Stage.WAVE&&actors.values().stream().noneMatch(other->other.role()==Role.WAVE)) {
            stage=Stage.FORGE_READY;say("矿街已清理。沿矿轨前往冻结熔炉。检查点：避风矿所。");
        } else if(a.role()==Role.CLOUD&&stage==Stage.CLOUD) {
            stage=Stage.CLOUD_CLEAR;setGate(103,false);say("云巨人已击败，北侧霜门开启。进入霜门前厅开启最终战。");
        } else if(a.role()==Role.YETI&&stage==Stage.YETI) {
            stage=Stage.COMPLETE;completedAt=System.currentTimeMillis();setGate(76,false);
            completedMembers.addAll(party);
            try{plugin.recordCompletion(instanceId,completedMembers);}catch(RuntimeException error){getLogger().log(Level.SEVERE,"副本通关记录保存失败",error);resetRun("通关记录保存失败，副本已停止，请联系管理员检查磁盘与日志。",true);return;}
            for(var entry:List.copyOf(actors.entrySet())) removeActor(entry.getKey());actors.clear();
            long delay=getConfig().getLong("completion.reset-delay-seconds",300);String duration=delay%60==0?(delay/60)+"分钟":delay+"秒";
            say("雪人已击败！请进入东侧奖励矿库领奖、拾取掉落；"+duration+"后返回入口并重置副本。");
        }
        saveState();
    }
    public void tick() {
        if(stage==Stage.IDLE)return;
        try {
            long now=System.currentTimeMillis();int inside=0;
            for(UUID id:List.copyOf(party)) {
                Player p=Bukkit.getPlayer(id);if(p==null)continue;
                if(p.isDead()||respawning.contains(id)){inside++;continue;}
                if(p.getWorld()!=world) { leave(p,false);continue; }
                if(!inRegion(p.getLocation())) { inside++;continue; }
                inside++;enter(p);
            }
            if(stage==Stage.IDLE)return;
            if(inside==0) { if(emptySince==0)emptySince=now; }
            else emptySince=0;
            if(party.isEmpty()||(emptySince>0&&now-emptySince>getConfig().getLong("party.abandon-grace-seconds",60)*1000)) {
                resetRun("队伍已全部离开，副本已清理。",true);return;
            }
            long timeout=stage==Stage.COMPLETE&&getConfig().getBoolean("completion.auto-reset",true)?Math.max(0,getConfig().getLong("completion.reset-delay-seconds",300))*1000:getConfig().getLong(stage==Stage.COMPLETE?"party.completion-timeout-minutes":"party.run-timeout-minutes",stage==Stage.COMPLETE?10:60)*60000;
            if(now-(stage==Stage.COMPLETE?completedAt:started)>timeout){resetRun("副本时间已到，已返回入场前位置。",true);return;}
            for(var entry:List.copyOf(actors.entrySet())) {
                Entity e=Bukkit.getEntity(entry.getKey());
                if(e==null||!e.isValid()||e.isDead()) {
                    // A death event owns progression. Administrative removal or unload never respawns a Boss.
                    if(entry.getValue().role()!=Role.AUX) { resetRun("战斗实体意外消失；本次已停止，请管理员检查后重新 start。",true);return; }
                    actors.remove(entry.getKey());continue;
                }
                if(e instanceof Mob m) {
                    if(entry.getValue().role()==Role.YETI&&!arena(e.getLocation()))safeEntityTeleport(e,at(80,-7,42));
                    else if(entry.getValue().role()==Role.CLOUD&&!box(e.getLocation(),61,112,107,140,-8))safeEntityTeleport(e,at(87,-7,126));
                    else if(!inRegion(e.getLocation())) { if(entry.getValue().role()==Role.AUX){removeActor(entry.getKey());actors.remove(entry.getKey());continue;}safeEntityTeleport(e,at(85,1,164)); }
                    closestTarget(m);
                }
                actors.put(entry.getKey(),new Actor(entry.getValue().role(),e.getLocation().getBlockX(),e.getLocation().getBlockZ()));
            }
            if(now-lastSave>5000){lastSave=now;saveState();}
        } catch(Exception error) { getLogger().log(Level.SEVERE,"Dungeon tick stopped safely",error);resetRun("副本异常，已清理。",true); }
    }
    private boolean safeTeleport(Player p,Location to) {
        teleports.add(p.getUniqueId());try{return p.teleport(to);}finally{teleports.remove(p.getUniqueId());}
    }
    private void safeEntityTeleport(Entity e,Location to) { e.teleport(to); }
    private void leave(Player p,boolean teleport) {
        UUID id=p.getUniqueId();party.remove(id);respawning.remove(id);Location original=returns.remove(id);
        if(teleport&&original!=null) { if(p.isDead()||!safeTeleport(p,original)){pendingReturns.put(id,original);plugin.rememberReturn(id,original);}else plugin.forgetReturn(id); }
        p.sendMessage("§b[霜脊矿城] §f已退出本次副本。");saveState();
        if(party.isEmpty())resetRun("队伍全部离开，副本已清理。",true);
    }
    private void claim(Player p) {
        if(!member(p)||stage!=Stage.COMPLETE||!completedMembers.contains(p.getUniqueId())){p.sendMessage("需要参与击败最终 Boss 后领奖。");return;}
        if(getConfig().getBoolean("combat.claim-requires-treasure-room",true)&&!treasure(p.getLocation())) {p.sendMessage("请到东侧奖励矿库领奖。");return;}
        if(!claimed.add(p.getUniqueId()))return;
        saveState(); // At-most-once reward, including a process crash; never duplicate upon restart.
        ConfigurationSection items=getConfig().getConfigurationSection("rewards.items");
        if(items!=null)for(String key:items.getKeys(false)) {
            Material material=Material.matchMaterial(key);int count=Math.min(1024,Math.max(0,items.getInt(key)));
            if(material==null||!material.isItem()||count==0){getLogger().warning("Skipped invalid reward "+key);continue;}
            for(int remaining=count;remaining>0;) {
                int n=Math.min(remaining,material.getMaxStackSize());remaining-=n;
                var overflow=p.getInventory().addItem(new ItemStack(material,n));
                for(ItemStack stack:overflow.values()) { Item dropped=world.dropItemNaturally(p.getLocation(),stack);dropped.setOwner(p.getUniqueId());dropped.setPickupDelay(0); }
            }
        }
        for(String cmd:getConfig().getStringList("rewards.commands")) Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{player}",p.getName()));
        p.sendMessage("§b[霜脊矿城] §f本次奖励已领取。/frdungeon return 返回营地，leave 返回入场前位置。");
    }
    private void captureGates() {
        gateSnapshot.clear();for(int z:List.of(103,76))for(int x=76;x<=83;x++)for(int y=-7;y<=0;y++) {
            Block b=at(x,y,z).getBlock();gateSnapshot.add(new GateBlock(world.getUID(),b.getX(),b.getY(),b.getZ(),b.getBlockData().getAsString()));
        }saveState();
    }
    private void setGate(int z,boolean closed) {
        mutating=true;try{for(int x=76;x<=83;x++)for(int y=-7;y<=0;y++)at(x,y,z).getBlock().setType(closed?Material.PACKED_ICE:Material.AIR,false);}finally{mutating=false;}
    }
    private boolean restoreGates() {
        boolean restored=true;mutating=true;
        try { for(var it=gateSnapshot.iterator();it.hasNext();) {
            GateBlock b=it.next();World target=Bukkit.getWorld(b.world());if(target==null){restored=false;continue;}
            try { target.getBlockAt(b.x(),b.y(),b.z()).setBlockData(Bukkit.createBlockData(b.data()),false);it.remove(); }
            catch(Exception error) {restored=false;getLogger().warning("Cannot restore gate block "+b+": "+error);}
        }}finally{mutating=false;}return restored;
    }
    private void loadTickets() {
        int width=getConfig().getInt("region.width",160),depth=getConfig().getInt("region.depth",224),xmin=ox+getConfig().getInt("region.offset-x",0),zmin=oz+getConfig().getInt("region.offset-z",0);
        for(int x=xmin>>4;x<=(xmin+width-1)>>4;x++)for(int z=zmin>>4;z<=(zmin+depth-1)>>4;z++) {
            Chunk chunk=world.getChunkAt(x,z);chunk.addPluginChunkTicket(plugin);tickets.add(chunk);
        }
    }
    private void removeActor(UUID id) {
        Entity e=Bukkit.getEntity(id);
        if(e==null)return;
        try {var modeled=ModelEngineAPI.getModeledEntity(id);if(modeled!=null)modeled.destroy();}catch(Exception error){getLogger().warning("Model cleanup: "+error);}
        try { MythicBukkit.inst().getMobManager().getActiveMob(id).ifPresent(ActiveMob::remove); }
        catch(Exception error){getLogger().warning("Mythic cleanup: "+error);}
        if(e.isValid())e.remove();
    }
    private void resetRun(String reason,boolean returnPlayers) {
        if(resetting||finished)return;resetting=true;
        try {
            if(stage!=Stage.IDLE&&!party.isEmpty())say(reason);
            // Persisted actors can be in unloaded chunks; only their recorded chunks are loaded.
            if(world!=null)for(Actor a:actors.values())world.getChunkAt(a.x()>>4,a.z()>>4);
            for(UUID id:List.copyOf(actors.keySet()))removeActor(id);actors.clear();
            for(World w:Bukkit.getWorlds())for(Entity e:List.copyOf(w.getEntities()))if(owned(e))removeActor(e.getUniqueId());
            if(returnPlayers)for(var entry:returns.entrySet()) {
                Player p=Bukkit.getPlayer(entry.getKey());
                if(p==null||p.isDead()||!safeTeleport(p,entry.getValue()))pendingReturns.put(entry.getKey(),entry.getValue());else plugin.forgetReturn(entry.getKey());
            }
            party.clear();returns.clear();claimed.clear();respawning.clear();stage=Stage.IDLE;runId=null;
            restoreGates();for(Chunk c:tickets)c.removePluginChunkTicket(plugin);tickets.clear();
            started=0;completedAt=0;emptySince=0;saveState();
            for(var e:pendingReturns.entrySet())plugin.rememberReturn(e.getKey(),e.getValue());
            finished=true;HandlerList.unregisterAll(this);plugin.runFinished(this);
        }finally{resetting=false;}
    }
    private void saveState() {
        if(stateFile==null)return;
        YamlConfiguration data=new YamlConfiguration();data.set("version",2);data.set("dungeon",definition.id());data.set("stage",stage.name());
        data.set("run",runId==null?null:runId.toString());data.set("started",started);data.set("completed",completedAt);
        if(world!=null)data.set("run-world",world.getUID().toString());
        data.set("party",party.stream().map(UUID::toString).toList());data.set("claimed",claimed.stream().map(UUID::toString).toList());
        for(var e:actors.entrySet()){String p="actors."+e.getKey()+".";data.set(p+"role",e.getValue().role().name());data.set(p+"x",e.getValue().x());data.set(p+"z",e.getValue().z());}
        for(var e:returns.entrySet())data.set("returns."+e.getKey(),e.getValue());
        for(var e:pendingReturns.entrySet())data.set("pending-returns."+e.getKey(),e.getValue());
        List<Map<String,Object>> gates=new ArrayList<>();for(GateBlock b:gateSnapshot)gates.add(Map.of("world",b.world().toString(),"x",b.x(),"y",b.y(),"z",b.z(),"data",b.data()));data.set("gates",gates);
        try {
            Files.createDirectories(stateFile.toPath().getParent());File temporary=new File(stateFile.getParentFile(),stateFile.getName()+".tmp");data.save(temporary);
            try{Files.move(temporary.toPath(),stateFile.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(java.nio.file.AtomicMoveNotSupportedException error){Files.move(temporary.toPath(),stateFile.toPath(),StandardCopyOption.REPLACE_EXISTING);}
        }catch(IOException error){getLogger().log(Level.SEVERE,"Cannot persist dungeon state",error);}
    }
    @EventHandler(priority=EventPriority.MONITOR) public void mythicDeath(MythicMobDeathEvent event) {
        UUID id=event.getEntity().getUniqueId();if(actors.containsKey(id)) {event.getDrops().clear();actorDied(id);}
    }
    @EventHandler(priority=EventPriority.MONITOR) public void death(EntityDeathEvent event) {
        UUID id=event.getEntity().getUniqueId();if(actors.containsKey(id)){event.getDrops().clear();event.setDroppedExp(0);actorDied(id);}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void mythicSpawn(MythicMobSpawnEvent event) {
        if(stage==Stage.IDLE||resetting)return;
        var parent=event.getMob().getParentUUID();if(parent.isPresent()&&actors.containsKey(parent.get()))tag(event.getEntity(),Role.AUX);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void projectile(ProjectileLaunchEvent event) {
        if(event.getEntity().getShooter() instanceof Entity e&&actors.containsKey(e.getUniqueId()))tag(event.getEntity(),Role.AUX);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void target(EntityTargetLivingEntityEvent event) {
        if(!actors.containsKey(event.getEntity().getUniqueId())||event.getTarget()==null)return;
        if(!(event.getTarget() instanceof Player p)||!member(p)||bypass(p)||!inRegion(p.getLocation())||(stage==Stage.YETI&&!arena(p.getLocation())))event.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void hit(EntityDamageByEntityEvent event) {
        Entity attacker=event.getDamager();if(attacker instanceof Projectile projectile&&projectile.getShooter() instanceof Entity shooter)attacker=shooter;
        if(actors.containsKey(event.getEntity().getUniqueId())&&attacker instanceof Player p&&!member(p)&&!bypass(p))event.setCancelled(true);
        if(actors.containsKey(attacker.getUniqueId())&&event.getEntity() instanceof Player p&&(!member(p)||bypass(p)))event.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void move(PlayerMoveEvent event) {
        if(!member(event.getPlayer())||event.getTo()==null||event.getFrom().getBlockX()==event.getTo().getBlockX()&&event.getFrom().getBlockY()==event.getTo().getBlockY()&&event.getFrom().getBlockZ()==event.getTo().getBlockZ())return;
        try{enter(event.getPlayer());}catch(Exception ex){getLogger().log(Level.SEVERE,"Area transition failed",ex);resetRun("区域机关异常，已清理。",true);}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void teleport(PlayerTeleportEvent event) {
        Player p=event.getPlayer();if(bypass(p)||teleports.contains(p.getUniqueId()))return;
        if(stage!=Stage.IDLE&&!member(p)&&inRegion(event.getTo())) {event.setCancelled(true);p.sendMessage("§b[霜脊矿城] §f地图已有队伍运行，请等待下一轮。");return;}
        if(!member(p)||!getConfig().getBoolean("combat.block-escape-teleports",true))return;
        Location to=event.getTo();boolean blocked=to==null||to.getWorld()!=world;
        if(stage==Stage.WAVE||stage==Stage.FORGE_READY||stage==Stage.CLOUD)blocked|=to!=null&&to.getWorld()==world&&to.getZ()<oz+104;
        if(stage==Stage.YETI&&arena(event.getFrom()))blocked|=!arena(to);
        if(blocked){event.setCancelled(true);p.sendMessage("§b[霜脊矿城] §f该传送跨越副本边界或战斗门；退出请使用 /frdungeon leave。");}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void outsiderEntry(PlayerMoveEvent event) {
        if(stage!=Stage.IDLE&&!member(event.getPlayer())&&!bypass(event.getPlayer())&&!inRegion(event.getFrom())&&inRegion(event.getTo()))event.setTo(event.getFrom());
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void playerDeath(PlayerDeathEvent event) {
        if(!member(event.getEntity()))return;respawning.add(event.getEntity().getUniqueId());
        if(getConfig().getBoolean("combat.keep-inventory-on-death",true)){event.setKeepInventory(true);event.getDrops().clear();event.setKeepLevel(true);event.setDroppedExp(0);}
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void respawn(PlayerRespawnEvent event) {
        Player p=event.getPlayer();Location pending=pendingReturns.remove(p.getUniqueId());
        if(pending!=null){event.setRespawnLocation(pending);saveState();}
        else if(member(p))event.setRespawnLocation(refuge());
        Bukkit.getScheduler().runTaskLater(plugin,()->respawning.remove(p.getUniqueId()),40);
    }
    @EventHandler public void join(PlayerJoinEvent event) {
        Player p=event.getPlayer();Bukkit.getScheduler().runTaskLater(plugin,()->{
            Location pending=pendingReturns.get(p.getUniqueId());if(pending!=null&&!p.isDead()&&safeTeleport(p,pending)){pendingReturns.remove(p.getUniqueId());saveState();}
            else if(member(p)&&!p.isDead())safeTeleport(p,stage==Stage.YETI?refuge():camp());
        },20);
    }
    @EventHandler public void loaded(EntitiesLoadEvent event) {
        for(Entity e:event.getEntities())if(owned(e)&&!actors.containsKey(e.getUniqueId()))Bukkit.getScheduler().runTask(plugin,()->removeActor(e.getUniqueId()));
    }

    private boolean protectedBlock(Block b,Player p) { return !mutating&&getConfig().getBoolean("combat.protect-map",true)&&inRegion(b.getLocation())&&(p==null||!bypass(p)); }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breakBlock(BlockBreakEvent e){if(protectedBlock(e.getBlock(),e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void placeBlock(BlockPlaceEvent e){if(protectedBlock(e.getBlock(),e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void emptyBucket(PlayerBucketEmptyEvent e){if(protectedBlock(e.getBlock(),e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void fillBucket(PlayerBucketFillEvent e){if(protectedBlock(e.getBlock(),e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explode(EntityExplodeEvent e){e.blockList().removeIf(b->protectedBlock(b,null));}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explode(BlockExplodeEvent e){e.blockList().removeIf(b->protectedBlock(b,null));}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void burn(BlockBurnEvent e){if(protectedBlock(e.getBlock(),null))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void melt(BlockFadeEvent e){if(protectedBlock(e.getBlock(),null))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void form(BlockFormEvent e){if(protectedBlock(e.getBlock(),null))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void flow(BlockFromToEvent e){if(protectedBlock(e.getBlock(),null)||protectedBlock(e.getToBlock(),null))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){if(e.getBlocks().stream().anyMatch(b->protectedBlock(b,null)||protectedBlock(b.getRelative(e.getDirection()),null)))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void piston(BlockPistonRetractEvent e){if(e.getBlocks().stream().anyMatch(b->protectedBlock(b,null)))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void alter(EntityChangeBlockEvent e){if(protectedBlock(e.getBlock(),e.getEntity() instanceof Player p?p:null))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void interact(PlayerInteractEvent e){if(e.getClickedBlock()!=null&&protectedBlock(e.getClickedBlock(),e.getPlayer())&&stage!=Stage.IDLE&&!member(e.getPlayer()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void openInventory(InventoryOpenEvent e){if(e.getPlayer() instanceof Player p&&!bypass(p)&&e.getInventory().getLocation()!=null&&inRegion(e.getInventory().getLocation())&&stage!=Stage.COMPLETE)e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void voidDamage(EntityDamageEvent event) {
        if(getConfig().getBoolean("safety.void-return",true)&&event.getEntity() instanceof Player player&&member(player)&&player.getWorld()==world&&event.getCause()==EntityDamageEvent.DamageCause.VOID){event.setCancelled(true);player.setFallDistance(0);safeTeleport(player,refuge());}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void boundary(PlayerMoveEvent event){
        Player p=event.getPlayer();if(!member(p)||bypass(p)||p.getWorld()!=world||event.getTo()==null)return;
        if(getConfig().getBoolean("safety.void-return",true)&&event.getTo().getY()<world.getMinHeight()+8){p.setFallDistance(0);event.setTo(refuge());return;}
        if(!getConfig().getBoolean("safety.block-boundary",true))return;
        if(!inRegion(event.getTo())){Location from=event.getFrom();event.setTo(inRegion(from)&&from.getY()>=oy?from:refuge());}
    }
}
