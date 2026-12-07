package town.fourseasons.frostridge;

import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Biome;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Copies an administrator-built void template into a disposable, per-run world.
 * Bukkit world APIs run on the main thread; directory IO runs on one owned worker.
 * A persistent installation ID and per-directory marker are mandatory for deletion.
 * Templates and ordinary server worlds are never deleted by this class.
 */
public final class InstanceWorldStore implements AutoCloseable {
    private static final Pattern TEMPLATE = Pattern.compile("frdt_[a-z0-9_]{1,48}");
    private static final Pattern INSTANCE = Pattern.compile("frdi_[a-f0-9]{32}");
    private static final String MARKER = ".frd-instance-owner.properties";
    private static final String FORMAT = "1";
    private static final LinkOption[] NOFOLLOW = { LinkOption.NOFOLLOW_LINKS };
    private static final Set<String> SKIP_ROOT = Set.of(
        "uid.dat", "session.lock", "level.dat_old", "playerdata", "stats", "advancements",
        "entities", "DIM-1", "DIM1", MARKER
    );

    private final JavaPlugin plugin;
    private final Path worldRoot;
    private final String owner;
    private final ExecutorService io;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<String,Integer> busyTemplates = new HashMap<>();
    private final Set<String> busyInstances = new HashSet<>();
    private final Set<String> registeredTemplates = new HashSet<>();
    private final Listener importListener = new Listener() {};

    public InstanceWorldStore(JavaPlugin plugin) {
        requireMainThread();
        this.plugin = Objects.requireNonNull(plugin);
        try {
            worldRoot = Bukkit.getWorldContainer().toPath().toRealPath();
            Path data = plugin.getDataFolder().toPath();
            Files.createDirectories(data);
            Path identity = data.resolve("instance-store-owner.properties");
            if (Files.isSymbolicLink(identity)) throw new IOException("Installation identity is a symbolic link");
            Properties properties = new Properties();
            if (Files.exists(identity, NOFOLLOW)) {
                try (InputStream input = Files.newInputStream(identity)) { properties.load(input); }
                owner = UUID.fromString(properties.getProperty("owner", "")).toString();
            } else {
                owner = UUID.randomUUID().toString();
                properties.setProperty("owner", owner);
                try (OutputStream output = Files.newOutputStream(identity, StandardOpenOption.CREATE_NEW)) {
                    properties.store(output, "Frost Dungeon world ownership. Preserve this file across upgrades.");
                }
            }
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot initialise safe instance world storage", failure);
        }
        io = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, plugin.getName() + "-instance-files");
            thread.setDaemon(true);
            return thread;
        });
        installMultiverseImportGuard();
    }

    public static String instanceName(UUID runId) {
        return "frdi_" + Objects.requireNonNull(runId).toString().replace("-", "");
    }

    public static boolean isTemplateName(String name) {
        return name != null && TEMPLATE.matcher(name).matches();
    }

    public static boolean isInstanceName(String name) {
        return name != null && INSTANCE.matcher(name).matches();
    }

    public static ChunkGenerator voidGenerator() { return new VoidGenerator(); }

    /** Only creates a NEW template. Existing worlds/folders are never overwritten. */
    public World createTemplate(String name) {
        requireMainThread();
        ensureOpen();
        validateTemplateName(name);
        try {
            Path path = childPath(name);
            if (Bukkit.getWorld(name) != null || Files.exists(path, NOFOLLOW)) {
                throw new IllegalArgumentException("Template already exists; load it for editing: " + name);
            }
            World world = createVoidWorld(name);
            protectTemplateRegistration(name);
            applyRules(world);
            for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) {
                world.getBlockAt(x, 64, z).setType(Material.SMOOTH_STONE, false);
            }
            world.setSpawnLocation(0, 65, 0);
            world.save();
            return world;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot create template " + name, failure);
        }
    }

    /** Loads an existing template without changing its blocks, spawn, border or time. */
    public World loadTemplate(String name) {
        requireMainThread();
        ensureOpen();
        validateTemplateName(name);
        if (busyTemplates.containsKey(name)) throw new IllegalStateException("Template snapshot in progress: " + name);
        try {
            Path path = existingChild(name);
            requireLevelData(path);
            protectTemplateRegistration(name);
            World loaded = Bukkit.getWorld(name);
            if (loaded != null) {
                assertWorldFolder(loaded, path);
                return loaded;
            }
            return createVoidWorld(name);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load template " + name, failure);
        }
    }

    /**
     * Must start on the main thread. The template must contain no players.
     * Saving and unloading it creates a stable disk snapshot before async copying.
     * Completion (including failures) is normally delivered on the main thread.
     */
    public CompletableFuture<World> createInstance(String templateName, UUID runId) {
        requireMainThread();
        CompletableFuture<World> result = new CompletableFuture<>();
        String name = instanceName(runId);
        try {
            ensureOpen();
            validateTemplateName(templateName);
            Path source = existingChild(templateName);
            requireLevelData(source);
            protectTemplateRegistration(templateName);
            Path target = childPath(name);
            if (Bukkit.getWorld(name) != null || Files.exists(target, NOFOLLOW)) {
                throw new IllegalStateException("Instance already exists; refusing reuse: " + name);
            }
            if (busyInstances.contains(name)) throw new IllegalStateException("Instance operation already in progress");
            World loadedTemplate = Bukkit.getWorld(templateName);
            if (loadedTemplate != null) {
                if (busyTemplates.containsKey(templateName)) throw new IllegalStateException("Template was externally loaded during its snapshot");
                assertWorldFolder(loadedTemplate, source);
                if (!loadedTemplate.getPlayers().isEmpty()) {
                    throw new IllegalStateException("Ask players to leave the template before opening a run");
                }
                loadedTemplate.save();
                if (!Bukkit.unloadWorld(loadedTemplate, true)) {
                    throw new IllegalStateException("Template cannot be unloaded safely; snapshot cancelled");
                }
            }
            busyTemplates.merge(templateName, 1, Integer::sum);
            busyInstances.add(name);
            io.execute(() -> {
                Throwable error = null;
                try {
                    copyTemplate(source, target, name, templateName, runId);
                } catch (Throwable failure) {
                    error = failure;
                    try { if (isOwnedPath(target, name)) deleteOwnedTree(target, name); }
                    catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
                }
                final Throwable copyError = error;
                dispatchMain(() -> {
                    busyTemplates.computeIfPresent(templateName, (key, value) -> value <= 1 ? null : value - 1);
                    if (copyError != null) {
                        busyInstances.remove(name);
                        result.completeExceptionally(copyError);
                        return;
                    }
                    try {
                        ensureOpen();
                        if (!isOwnedPath(target, name)) throw new IOException("Instance ownership changed during copy");
                        World world = createVoidWorld(name);
                        assertWorldFolder(world, target);
                        forgetMultiverseRegistration(name);
                        applyRules(world);
                        world.setAutoSave(false);
                        busyInstances.remove(name);
                        result.complete(world);
                    } catch (Throwable failure) {
                        busyInstances.remove(name);
                        World partial = Bukkit.getWorld(name);
                        if (partial != null && partial.getPlayers().isEmpty()) Bukkit.unloadWorld(partial, false);
                        result.completeExceptionally(failure);
                        plugin.getLogger().warning("Instance remains journalled for safe recovery: " + name);
                    }
                }, result);
            });
        } catch (Throwable failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    public CompletableFuture<Boolean> retire(World world) {
        requireMainThread();
        Objects.requireNonNull(world);
        return retireOwned(world.getName());
    }

    /**
     * Caller supplies a world name from its run journal. No general world directory
     * scan or prefix-only deletion is performed. Already-unloaded owned runs work.
     */
    public CompletableFuture<Boolean> retireOwned(String name) {
        requireMainThread();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        boolean locked = false;
        try {
            ensureOpen();
            if (!isInstanceName(name)) throw new IllegalArgumentException("Not an instance name: " + name);
            Path target = childPath(name);
            if (!Files.exists(target, NOFOLLOW)) {
                forgetMultiverseRegistration(name);
                result.complete(true);
                return result;
            }
            if (!isOwnedPath(target, name)) throw new IOException("Refusing to delete an unowned directory: " + name);
            if (!busyInstances.add(name)) throw new IllegalStateException("Instance operation already in progress: " + name);
            locked = true;
            World loaded = Bukkit.getWorld(name);
            if (loaded != null) {
                assertWorldFolder(loaded, target);
                if (!loaded.getPlayers().isEmpty()) {
                    busyInstances.remove(name);
                    throw new IllegalStateException("Players must leave before retiring " + name);
                }
                loaded.removePluginChunkTickets(plugin);
                if (!Bukkit.unloadWorld(loaded, false)) {
                    busyInstances.remove(name);
                    throw new IllegalStateException("World unload refused; its files were preserved: " + name);
                }
            }
            forgetMultiverseRegistration(name);
            io.execute(() -> {
                try {
                    deleteOwnedTree(target, name);
                    dispatchMain(() -> { busyInstances.remove(name); result.complete(true); }, result);
                } catch (Throwable failure) {
                    dispatchMain(() -> { busyInstances.remove(name); result.completeExceptionally(failure); }, result);
                }
            });
        } catch (Throwable failure) {
            if (locked) busyInstances.remove(name);
            result.completeExceptionally(failure);
        }
        return result;
    }

    public boolean isOwned(String name) {
        requireMainThread();
        if (!isInstanceName(name)) return false;
        try { return isOwnedPath(childPath(name), name); }
        catch (IOException failure) { return false; }
    }

    /** Register configured templates at startup; Bukkit, rather than MV, owns their generator. */
    public void protectTemplateRegistration(String name) {
        requireMainThread();
        validateTemplateName(name);
        registeredTemplates.add(name);
        forgetMultiverseRegistration(name);
    }

    /** World-wide settings do not prevent MythicMobs CUSTOM spawns or skill summons. */
    public static void applyRules(World world) {
        world.setDifficulty(Difficulty.NORMAL);
        world.setSpawnFlags(false, false);
        world.setPVP(false);
        world.setTime(6000);
        world.setStorm(false);
        world.setThundering(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.SPAWN_MONSTERS, false);
        world.setGameRule(GameRules.SPAWN_PATROLS, false);
        world.setGameRule(GameRules.SPAWN_WANDERING_TRADERS, false);
        world.setGameRule(GameRules.SPAWN_WARDENS, false);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(GameRules.RAIDS, false);
        world.setGameRule(GameRules.SPAWNER_BLOCKS_WORK, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.BLOCK_DROPS, false);
        world.setGameRule(GameRules.KEEP_INVENTORY, true);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.RESPAWN_RADIUS, 0);
        world.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRules.PVP, false);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
    }

    private World createVoidWorld(String name) {
        World world = new WorldCreator(name).environment(World.Environment.NORMAL)
            .generator(voidGenerator()).generateStructures(false).bonusChest(false).createWorld();
        if (world == null) throw new IllegalStateException("Bukkit did not create/load " + name);
        return world;
    }

    private void copyTemplate(Path source, Path target, String name, String template, UUID runId) throws IOException {
        existingChild(template); // revalidate the source immediately before walking it
        childPath(name);
        Files.createDirectory(target);
        Properties marker = new Properties();
        marker.setProperty("format", FORMAT);
        marker.setProperty("owner", owner);
        marker.setProperty("world", name);
        marker.setProperty("run-id", runId.toString());
        marker.setProperty("template", template);
        try (OutputStream output = Files.newOutputStream(target.resolve(MARKER), StandardOpenOption.CREATE_NEW)) {
            marker.store(output, "Disposable Frost Dungeon instance. Template must never receive this marker.");
        }
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                rejectLinkOrForeignPath(dir, source);
                Path relative = source.relativize(dir);
                if (!relative.toString().isEmpty() && SKIP_ROOT.contains(relative.getName(0).toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!relative.toString().isEmpty()) Files.createDirectory(target.resolve(relative));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                rejectLinkOrForeignPath(file, source);
                if (!attrs.isRegularFile()) throw new IOException("Unknown file type in template: " + file);
                Path relative = source.relativize(file);
                if (SKIP_ROOT.contains(relative.getName(0).toString())) return FileVisitResult.CONTINUE;
                String unix = relative.toString().replace('\\', '/');
                if (unix.equals("data/paper/metadata.dat") || unix.startsWith("data/raids")) return FileVisitResult.CONTINUE;
                Files.copy(file, target.resolve(relative), StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
        requireLevelData(target);
    }

    private void deleteOwnedTree(Path target, String name) throws IOException {
        if (!Files.exists(target, NOFOLLOW)) return;
        if (!isOwnedPath(target, name)) throw new IOException("Ownership marker mismatch: " + name);
        // Preflight the complete tree, so symlinks/unknown file types fail before any deletion.
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                rejectLinkOrForeignPath(dir, target);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                rejectLinkOrForeignPath(file, target);
                if (!attrs.isRegularFile()) throw new IOException("Unknown file type in owned instance: " + file);
                return FileVisitResult.CONTINUE;
            }
        });
        if (!isOwnedPath(target, name)) throw new IOException("Ownership marker changed before deletion");
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                rejectLinkOrForeignPath(file, target);
                if (!file.getFileName().toString().equals(MARKER)) Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                rejectLinkOrForeignPath(dir, target);
                if (dir.equals(target)) Files.delete(target.resolve(MARKER));
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private boolean isOwnedPath(Path path, String name) throws IOException {
        if (!isInstanceName(name) || !Files.isDirectory(path, NOFOLLOW)) return false;
        if (!existingChild(name).equals(path.toAbsolutePath().normalize())) return false;
        Path marker = path.resolve(MARKER);
        if (!Files.isRegularFile(marker, NOFOLLOW) || Files.isSymbolicLink(marker)) return false;
        if (Files.size(marker) > 8192) return false;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(marker)) { properties.load(input); }
        String run = properties.getProperty("run-id", "");
        try { if (!instanceName(UUID.fromString(run)).equals(name)) return false; }
        catch (IllegalArgumentException failure) { return false; }
        return FORMAT.equals(properties.getProperty("format"))
            && owner.equals(properties.getProperty("owner"))
            && name.equals(properties.getProperty("world"))
            && isTemplateName(properties.getProperty("template"));
    }

    private Path childPath(String name) throws IOException {
        if (!(isTemplateName(name) || isInstanceName(name))) throw new IOException("Invalid managed world name");
        Path candidate = worldRoot.resolve(name).normalize();
        if (!candidate.getParent().equals(worldRoot) || candidate.equals(worldRoot)) throw new IOException("Path escapes world container");
        if (Files.exists(candidate, NOFOLLOW)) {
            if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, NOFOLLOW)) throw new IOException("World path is not a real directory");
            if (!candidate.toRealPath().equals(candidate)) throw new IOException("World path resolves through an unsafe link");
        }
        return candidate;
    }

    private Path existingChild(String name) throws IOException {
        Path child = childPath(name);
        if (!Files.isDirectory(child, NOFOLLOW)) throw new IOException("World directory does not exist: " + name);
        return child;
    }

    private static void requireLevelData(Path path) throws IOException {
        Path level = path.resolve("level.dat");
        if (!Files.isRegularFile(level, NOFOLLOW) || Files.isSymbolicLink(level)) throw new IOException("Template level.dat missing or unsafe");
    }

    private static void rejectLinkOrForeignPath(Path path, Path root) throws IOException {
        if (Files.isSymbolicLink(path) || !path.toAbsolutePath().normalize().startsWith(root)) throw new IOException("Refusing linked/foreign path: " + path);
        Path real = path.toRealPath();
        if (!real.startsWith(root) || !real.equals(path.toAbsolutePath().normalize())) throw new IOException("Path resolves outside managed directory: " + path);
    }

    private static void assertWorldFolder(World world, Path expected) throws IOException {
        if (!world.getWorldFolder().toPath().toRealPath().equals(expected)) throw new IOException("Bukkit world folder does not match checked directory");
    }

    private static void validateTemplateName(String name) {
        if (!isTemplateName(name)) throw new IllegalArgumentException("Template name must be frdt_<lowercase_ascii_id>");
    }

    private static void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("World lifecycle must start on the server main thread");
    }

    private void ensureOpen() {
        if (closed.get() || !plugin.isEnabled()) throw new IllegalStateException("Instance store is shutting down");
    }

    private void dispatchMain(Runnable action, CompletableFuture<?> result) {
        if (closed.get() || !plugin.isEnabled()) {
            result.completeExceptionally(new IllegalStateException("Server stopped during world IO; the owned directory is preserved for recovery"));
            return;
        }
        try { Bukkit.getScheduler().runTask(plugin, action); }
        catch (Throwable failure) { result.completeExceptionally(failure); }
    }

    /** Actual Multiverse 5.8 API is optional; never dispatches console mv delete. */
    private void forgetMultiverseRegistration(String name) {
        requireMainThread();
        Plugin multiverse = Bukkit.getPluginManager().getPlugin("Multiverse-Core");
        if (multiverse == null || !multiverse.isEnabled()) return;
        try {
            Object api = multiverse.getClass().getMethod("getApi").invoke(multiverse);
            Object manager = api.getClass().getMethod("getWorldManager").invoke(api);
            boolean registered = (boolean) manager.getClass().getMethod("isWorld", String.class).invoke(manager, name);
            if (!registered) return;
            Object option = manager.getClass().getMethod("getWorld", String.class).invoke(manager, name);
            Method getOption = manager.getClass().getMethod("getWorld", String.class);
            Object mvWorld = getOption.getReturnType().getMethod("get").invoke(option);
            ClassLoader loader = multiverse.getClass().getClassLoader();
            Class<?> worldClass = Class.forName("org.mvplugins.multiverse.core.world.MultiverseWorld", true, loader);
            Class<?> options = Class.forName("org.mvplugins.multiverse.core.world.options.RemoveWorldOptions", true, loader);
            Object remove = options.getMethod("world", worldClass).invoke(null, mvWorld);
            remove = options.getMethod("unloadBukkitWorld", boolean.class).invoke(remove, false);
            remove = options.getMethod("saveBukkitWorld", boolean.class).invoke(remove, false);
            manager.getClass().getMethod("removeWorld", options).invoke(manager, remove);
            if ((boolean) manager.getClass().getMethod("isWorld", String.class).invoke(manager, name)) {
                throw new IllegalStateException("Multiverse kept temporary instance registered");
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot detach temporary world from Multiverse registry safely", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private void installMultiverseImportGuard() {
        Plugin multiverse = Bukkit.getPluginManager().getPlugin("Multiverse-Core");
        if (multiverse == null || !multiverse.isEnabled()) return;
        try {
            Class<? extends Event> event = (Class<? extends Event>) Class.forName(
                "org.mvplugins.multiverse.core.event.world.MVWorldImportedEvent", true, multiverse.getClass().getClassLoader());
            Method getWorld = event.getMethod("getWorld");
            Bukkit.getPluginManager().registerEvent(event, importListener, EventPriority.MONITOR, (listener, emitted) -> {
                try {
                    Object mvWorld = getWorld.invoke(emitted);
                    String name = String.valueOf(mvWorld.getClass().getMethod("getName").invoke(mvWorld));
                    if (isOwned(name) || registeredTemplates.contains(name)) forgetMultiverseRegistration(name);
                } catch (Throwable failure) {
                    plugin.getLogger().severe("Temporary world registry guard failed: " + failure.getMessage());
                }
            }, plugin);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Multiverse 5 import guard could not be installed", failure);
        }
    }

    /** In-flight IO may finish; it must not create a world after plugin shutdown. */
    @Override public void close() {
        closed.set(true);
        io.shutdown();
    }

    /** No terrain, features, mobs or structures, including newly visited chunks. */
    private static final class VoidGenerator extends ChunkGenerator {
        @Override public boolean shouldGenerateNoise() { return false; }
        @Override public boolean shouldGenerateSurface() { return false; }
        @Override public boolean shouldGenerateBedrock() { return false; }
        @Override public boolean shouldGenerateCaves() { return false; }
        @Override public boolean shouldGenerateDecorations() { return false; }
        @Override public boolean shouldGenerateMobs() { return false; }
        @Override public boolean shouldGenerateStructures() { return false; }
        @Override public int getBaseHeight(WorldInfo info, Random random, int x, int z, org.bukkit.HeightMap map) { return info.getMinHeight(); }
        @Override public Location getFixedSpawnLocation(World world, Random random) { return new Location(world, .5, 65, .5); }
        @Override public BiomeProvider getDefaultBiomeProvider(WorldInfo info) {
            return new BiomeProvider() {
                @Override public Biome getBiome(WorldInfo world, int x, int y, int z) { return Biome.PLAINS; }
                @Override public List<Biome> getBiomes(WorldInfo world) { return List.of(Biome.PLAINS); }
            };
        }
    }
}
