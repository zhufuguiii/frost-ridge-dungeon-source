package town.fourseasons.frostridge;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import java.io.File;
import java.util.*;

/** Editable map metadata belongs to a template, independent of instance UUIDs. */
public final class DungeonDefinition {
    public record NamedArea(String name,int priority,int x0,int x1,int z0,int z1,int y0,int y1) {}
    private final String id,name,template;
    private final YamlConfiguration settings;
    private final List<NamedArea> areas;
    public DungeonDefinition(String id,File file,YamlConfiguration global) throws Exception {
        if(!id.matches("[a-z0-9][a-z0-9_-]{0,47}"))throw new IllegalArgumentException("Invalid dungeon ID");
        this.id=id;settings=YamlConfiguration.loadConfiguration(file);name=settings.getString("display-name",id);
        template=settings.getString("template-world","frdt_"+id);
        if(!InstanceWorldStore.isTemplateName(template))throw new IllegalArgumentException("Template world must use frdt_ followed by lowercase letters, digits or underscores");
        if(!settings.getString("profile","frost-ridge").equals("frost-ridge"))throw new IllegalArgumentException("Unknown encounter profile; configure a supported encounter before enabling this map");
        for(String section:List.of("party","combat","rewards","completion")){ConfigurationSection defaults=global.getConfigurationSection(section);if(defaults!=null)for(String key:defaults.getKeys(true))if(!defaults.isConfigurationSection(key)&&!settings.contains(section+"."+key))settings.set(section+"."+key,defaults.get(key));}
        ArrayList<NamedArea> built=new ArrayList<>();
        for(Map<?,?> m:settings.getMapList("areas"))built.add(new NamedArea(str(m,"name"),num(m,"priority",0),num(m,"x-min",0),num(m,"x-max",159),num(m,"z-min",0),num(m,"z-max",223),num(m,"y-min",-16),num(m,"y-max",79)));
        built.sort(Comparator.comparingInt(NamedArea::priority).reversed());areas=List.copyOf(built);
    }
    private static String str(Map<?,?> m,String k){Object v=m.get(k);if(v==null)throw new IllegalArgumentException("Area requires "+k);return v.toString();}
    private static int num(Map<?,?> m,String k,int fallback){Object v=m.get(k);return v==null?fallback:((Number)v).intValue();}
    public String id(){return id;}public String name(){return name;}public String template(){return template;}
    public YamlConfiguration runSettings(){YamlConfiguration copy=new YamlConfiguration();try{copy.loadFromString(settings.saveToString());}catch(Exception e){throw new IllegalStateException(e);}return copy;}
    public int x(){return settings.getInt("origin.x",0);}public int y(){return settings.getInt("origin.y",48);}public int z(){return settings.getInt("origin.z",0);}
    public String schematic(){return settings.getString("schematic","frost_ridge_mine.schem");}
    public int pasteY(){return settings.getInt("paste-origin.y",48);}
    public String locationName(Location l,int ox,int oy,int oz){
        double x=l.getX()-ox,z=l.getZ()-oz,y=l.getY()-oy-16;
        for(NamedArea area:areas)if(x>=area.x0&&x<area.x1+1&&z>=area.z0&&z<area.z1+1&&y>=area.y0&&y<area.y1+1)return name+"·"+area.name;
        return name+"·矿城外围";
    }
}
