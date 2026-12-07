package town.fourseasons.frostridge;

import org.bukkit.configuration.file.YamlConfiguration;
import java.io.File;
import java.nio.file.*;
import java.util.*;

/** Event-driven rolling completion history; no ticking task or database. */
public final class CompletionLimiter {
    private record Clear(UUID run,long time){}
    private final Map<UUID,List<Clear>> history=new LinkedHashMap<>();
    private final File file;
    private final int limit;
    private final long window;
    public CompletionLimiter(File file,int limit,long window){
        this.file=file;this.limit=Math.max(1,limit);this.window=Math.max(1000,window);
        if(!file.exists())return;
        YamlConfiguration data=new YamlConfiguration();
        try{data.load(file);}catch(Exception e){throw new IllegalStateException("无法读取副本通关记录，记录文件已保留。",e);}
        var players=data.getConfigurationSection("players");if(players==null)return;
        for(String id:players.getKeys(false)){
            List<Clear> clears=new ArrayList<>();Set<UUID> seen=new HashSet<>();
            for(Map<?,?> row:players.getMapList(id)){UUID run=UUID.fromString(row.get("run").toString());long time=((Number)row.get("time")).longValue();if(seen.add(run))clears.add(new Clear(run,time));}
            clears.sort(Comparator.comparingLong(Clear::time));history.put(UUID.fromString(id),clears);
        }
    }
    private List<Clear> recent(UUID player,long now){
        List<Clear> rows=history.get(player);if(rows==null)return List.of();
        rows.removeIf(c->now-c.time>=window);if(rows.isEmpty()){history.remove(player);return List.of();}return rows;
    }
    public long retryAfter(UUID player,long now){List<Clear> rows=recent(player,now);return rows.size()<limit?0:Math.max(1,rows.get(rows.size()-limit).time+window-now);}
    public int count(UUID player,long now){return recent(player,now).size();}
    public void record(UUID run,Collection<UUID> players,long now){
        // Prune on a completion only; sleeping/offline players need no background polling.
        for(UUID player:List.copyOf(history.keySet()))recent(player,now);
        Map<UUID,List<Clear>> old=new LinkedHashMap<>();history.forEach((id,rows)->old.put(id,new ArrayList<>(rows)));
        boolean changed=false;
        for(UUID player:new LinkedHashSet<>(players)){List<Clear> rows=history.computeIfAbsent(player,id->new ArrayList<>());if(rows.stream().noneMatch(c->c.run.equals(run))){rows.add(new Clear(run,now));rows.sort(Comparator.comparingLong(Clear::time));changed=true;}}
        if(!changed)return;
        try{save();}catch(Exception e){history.clear();history.putAll(old);throw new IllegalStateException("无法保存副本通关记录，请检查磁盘与日志。",e);}
    }
    private void save()throws Exception{
        YamlConfiguration data=new YamlConfiguration();data.set("version",1);
        for(var entry:history.entrySet())data.set("players."+entry.getKey(),entry.getValue().stream().map(c->Map.of("run",c.run.toString(),"time",c.time)).toList());
        Files.createDirectories(file.toPath().getParent());Path temp=file.toPath().resolveSibling(file.getName()+".tmp");data.save(temp.toFile());
        try{Files.move(temp,file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException e){Files.move(temp,file.toPath(),StandardCopyOption.REPLACE_EXISTING);}
    }
}
