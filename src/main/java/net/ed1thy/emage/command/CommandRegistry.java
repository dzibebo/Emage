package net.ed1thy.emage.command;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.ed1thy.emage.Emage;
import net.ed1thy.emage.config.ConfigManager;
import net.ed1thy.emage.config.MessageManager;
import net.ed1thy.emage.listener.ChunkTrackerListener;
import net.ed1thy.emage.listener.FrameInteractListener;
import net.ed1thy.emage.model.FrameNode;
import net.ed1thy.emage.model.MapFrameUpdate;
import net.ed1thy.emage.model.MapMetadata;
import net.ed1thy.emage.network.ImageDownloader;
import net.ed1thy.emage.processing.ImageFrameProvider;
import net.ed1thy.emage.processing.ImagePipeline;
import net.ed1thy.emage.render.PacketSender;
import net.ed1thy.emage.render.RenderManager;
import net.ed1thy.emage.render.SyncGroup;
import net.ed1thy.emage.storage.FlatFileStorage;
import net.ed1thy.emage.storage.MapMetadataRepository;
import net.ed1thy.emage.util.GridUtil;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.persistence.PersistentDataType;
import org.incendo.cloud.execution.CommandExecutionHandler;
import org.incendo.cloud.execution.ExecutionCoordinator;
import org.incendo.cloud.paper.PaperCommandManager;
import org.incendo.cloud.parser.standard.IntegerParser;
import org.incendo.cloud.parser.standard.StringParser;
import org.jetbrains.annotations.NotNull;

import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

public class CommandRegistry {

    private final Emage plugin;
    private final ConfigManager configManager;
    private final MessageManager messageManager;
    private final ImageDownloader imageDownloader;
    private final MapMetadataRepository repository;
    private final ImagePipeline pipeline;
    private final FlatFileStorage flatFileStorage;
    private final RenderManager renderManager;
    private final PacketSender packetSender;
    private final ChunkTrackerListener chunkTrackerListener;
    private final FrameInteractListener interactListener;
    private final ExecutorService vtExecutor;

    private final Cache<UUID, Long> playerCooldowns;
    private final Cache<UUID, Long> refreshCooldowns = Caffeine.newBuilder().expireAfterWrite(30, java.util.concurrent.TimeUnit.SECONDS).build();
    private final AtomicInteger activeProcessingTasks = new AtomicInteger(0);

    public CommandRegistry(@NotNull Emage plugin, @NotNull ConfigManager configManager, @NotNull MessageManager messageManager,
                           @NotNull ImageDownloader imageDownloader, @NotNull MapMetadataRepository repository,
                           @NotNull ImagePipeline pipeline, @NotNull FlatFileStorage flatFileStorage,
                           @NotNull RenderManager renderManager, @NotNull PacketSender packetSender,
                           @NotNull ChunkTrackerListener chunkTrackerListener, @NotNull FrameInteractListener interactListener,
                           @NotNull ExecutorService vtExecutor) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.messageManager = messageManager;
        this.imageDownloader = imageDownloader;
        this.repository = repository;
        this.pipeline = pipeline;
        this.flatFileStorage = flatFileStorage;
        this.renderManager = renderManager;
        this.packetSender = packetSender;
        this.chunkTrackerListener = chunkTrackerListener;
        this.interactListener = interactListener;
        this.vtExecutor = vtExecutor;
        this.playerCooldowns = Caffeine.newBuilder()
                .expireAfterWrite(configManager.cooldownSeconds + 60, TimeUnit.SECONDS)
                .build();
    }

    public void registerCommands() {
        PaperCommandManager<CommandSourceStack> commandManager = PaperCommandManager.builder()
                .executionCoordinator(ExecutionCoordinator.asyncCoordinator())
                .buildOnEnable(plugin);

        var builder = commandManager.commandBuilder("emage", "em");

        commandManager.command(builder.handler(ctx -> {
            messageManager.sendUsage(ctx.sender().getSender());
        }));

        CommandExecutionHandler<CommandSourceStack> renderHandler = ctx -> {
            if (!(ctx.sender().getSender() instanceof Player player)) {
                messageManager.sendOnlyPlayers(ctx.sender().getSender());
                return;
            }
            String raw = ctx.get("input");
            ParsedRenderArgs args = parseRenderArgs(raw);
            if (args.url().isEmpty()) {
                messageManager.sendUsage(player);
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> handleRenderSync(player, args.url(), args.columns(), args.rows()));
        };

        commandManager.command(builder.literal("apply")
                .required("input", StringParser.stringParser(StringParser.StringMode.GREEDY))
                .handler(renderHandler)
        );

        commandManager.command(builder.literal("render")
                .required("input", StringParser.stringParser(StringParser.StringMode.GREEDY))
                .handler(renderHandler)
        );

        commandManager.command(builder.literal("apply-grid")
                .required("input", StringParser.stringParser(StringParser.StringMode.GREEDY))
                .handler(renderHandler)
        );

        commandManager.command(builder.literal("remove")
                .optional("syncGroupId", IntegerParser.integerParser())
                .handler(ctx -> {
                    if (!(ctx.sender().getSender() instanceof Player player)) {
                        messageManager.sendOnlyPlayers(ctx.sender().getSender());
                        return;
                    }
                    int syncGroupId = ctx.getOrDefault("syncGroupId", -1);
                    Bukkit.getScheduler().runTask(plugin, () -> handleRemoveSync(player, syncGroupId));
                })
        );

        commandManager.command(builder.literal("info")
                .handler(ctx -> {
                    if (!(ctx.sender().getSender() instanceof Player player)) {
                        messageManager.sendOnlyPlayers(ctx.sender().getSender());
                        return;
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> handleInfoSync(player));
                })
        );

        commandManager.command(builder.literal("debug")
                .permission("emage.admin")
                .handler(ctx -> {
                    java.util.List<String> compact = renderManager.debugLines(false);
                    java.util.List<String> full = renderManager.debugLines(true);
                    for (String line : compact) {
                        ctx.sender().getSender().sendMessage(net.kyori.adventure.text.Component.text(line));
                    }
                    String saved = writeDebugDump(full);
                    ctx.sender().getSender().sendMessage(net.kyori.adventure.text.Component.text(saved == null
                            ? "Emage: could not save the full report"
                            : "Emage: full report with every detail saved to " + saved));
                })
        );

        commandManager.command(builder.literal("bundles")
                .permission("emage.admin")
                .optional("state", StringParser.stringParser())
                .handler(ctx -> {
                    String state = ctx.getOrDefault("state", "");
                    if (state.equalsIgnoreCase("on")) renderManager.setBundlingEnabled(true);
                    else if (state.equalsIgnoreCase("off")) renderManager.setBundlingEnabled(false);
                    ctx.sender().getSender().sendMessage(net.kyori.adventure.text.Component.text(
                            "Emage: кадры GIF одним пакетом (bundle): " + (renderManager.isBundlingEnabled() ? "ВКЛЮЧЕНЫ" : "выключены")
                                    + ". /emage bundles on или /emage bundles off переключает сразу (до перезапуска; навсегда: performance.bundle-gif-frames в config.yml)"));
                })
        );

        commandManager.command(builder.literal("fliptest")
                .permission("emage.admin")
                .optional("method", StringParser.stringParser())
                .optional("index", IntegerParser.integerParser())
                .handler(ctx -> {
                    if (!(ctx.sender().getSender() instanceof Player player)) {
                        messageManager.sendOnlyPlayers(ctx.sender().getSender());
                        return;
                    }
                    runFlipTest(player, ctx.getOrDefault("method", "metadata"), ctx.getOrDefault("index", 8));
                })
        );

        commandManager.command(builder.literal("refresh")
                .handler(ctx -> {
                    if (!(ctx.sender().getSender() instanceof Player player)) {
                        messageManager.sendOnlyPlayers(ctx.sender().getSender());
                        return;
                    }
                    long now = System.currentTimeMillis();
                    Long last = refreshCooldowns.getIfPresent(player.getUniqueId());
                    if (last != null && now - last < 15_000L) {
                        messageManager.sendRefreshWait(player, (int) Math.ceil((15_000L - (now - last)) / 1000.0));
                        return;
                    }
                    refreshCooldowns.put(player.getUniqueId(), now);
                    renderManager.refreshPlayer(player.getUniqueId());
                    messageManager.sendRefreshStarted(player);
                })
        );

        commandManager.command(builder.literal("reload")
                .permission("emage.admin")
                .handler(ctx -> {
                    configManager.load();
                    messageManager.load();
                    messageManager.sendConfigReloaded(ctx.sender().getSender());

                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        try {
                            record FrameInspection(ItemFrame frame, Integer mapId, boolean hasLoading) {}
                            final List<FrameInspection> inspectedFrames = new ArrayList<>();
                            final Map<UUID, Set<Long>> loadedChunkKeysByWorld = new HashMap<>();

                            try {
                                CountDownLatch latch = new CountDownLatch(1);
                                Bukkit.getScheduler().runTask(plugin, () -> {
                                    try {
                                        for (org.bukkit.World world : Bukkit.getWorlds()) {
                                            Set<Long> cKeys = new HashSet<>();
                                            for (org.bukkit.Chunk chunk : world.getLoadedChunks()) {
                                                cKeys.add(chunk.getChunkKey());
                                                for (Entity entity : chunk.getEntities()) {
                                                    if (entity instanceof ItemFrame frame) {
                                                        boolean hasEmage = frame.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER);
                                                        boolean hasLoading = frame.getPersistentDataContainer().has(interactListener.getLoadingKey(), PersistentDataType.BYTE);
                                                        if (hasEmage || hasLoading) {
                                                            Integer mapId = hasEmage ? frame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER) : null;
                                                            inspectedFrames.add(new FrameInspection(frame, mapId, hasLoading));
                                                        }
                                                    }
                                                }
                                            }
                                            loadedChunkKeysByWorld.put(world.getUID(), cKeys);
                                        }
                                    } finally {
                                        latch.countDown();
                                    }
                                });
                                latch.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }

                            final List<ItemFrame> brokenFramesToFix = new ArrayList<>();
                            final Map<Integer, List<ItemFrame>> validFramesByGroup = new HashMap<>();
                            final Map<Integer, MapMetadata> metaByGroup = new HashMap<>();

                            for (FrameInspection fi : inspectedFrames) {
                                ItemFrame frame = fi.frame();
                                if (fi.hasLoading() && activeProcessingTasks.get() == 0) {
                                    brokenFramesToFix.add(frame);
                                    continue;
                                }

                                if (fi.mapId() != null) {
                                    Optional<MapMetadata> metaOpt = repository.getMetadataByMapId(fi.mapId());
                                    if (metaOpt.isPresent() && flatFileStorage.groupExists(metaOpt.get().syncGroupID())) {
                                        MapMetadata meta = metaOpt.get();
                                        validFramesByGroup.computeIfAbsent(meta.syncGroupID(), k -> new ArrayList<>()).add(frame);
                                        metaByGroup.putIfAbsent(meta.syncGroupID(), meta);
                                    } else {
                                        brokenFramesToFix.add(frame);
                                    }
                                }
                            }

                            int cleanedDbFrames = 0;
                            Set<UUID> presentUuids = inspectedFrames.stream()
                                    .map(f -> f.frame().getUniqueId())
                                    .collect(Collectors.toSet());
                            for (Map.Entry<UUID, Set<Long>> entry : loadedChunkKeysByWorld.entrySet()) {
                                UUID worldUid = entry.getKey();
                                for (long chunkKey : entry.getValue()) {
                                    int cx = (int) chunkKey;
                                    int cz = (int) (chunkKey >> 32);
                                    List<UUID> dbUuids = repository.getPlacedFramesInChunk(worldUid, cx, cz);
                                    if (!dbUuids.isEmpty()) {
                                        for (UUID dbUuid : dbUuids) {
                                            if (!presentUuids.contains(dbUuid)) {
                                                repository.removePlacedFrameByUUID(dbUuid);
                                                cleanedDbFrames++;
                                            }
                                        }
                                    }
                                }
                            }

                            final int fixedCount = brokenFramesToFix.size();
                            final int finalCleanedDb = cleanedDbFrames;
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                for (ItemFrame frame : brokenFramesToFix) {
                                    frame.getPersistentDataContainer().remove(interactListener.getEmageKey());
                                    frame.getPersistentDataContainer().remove(interactListener.getLoadingKey());
                                    if (frame.getItem().getType() == Material.CLOCK || frame.getItem().getType() == Material.FILLED_MAP) {
                                        frame.setItem(new ItemStack(Material.AIR));
                                    }
                                    frame.setVisible(true);
                                    frame.setGlowing(false);
                                    chunkTrackerListener.removeNodeFromCache(frame.getUniqueId(), frame.getLocation().getChunk().getChunkKey());
                                }

                                renderManager.reset();
                                chunkTrackerListener.clearCache();

                                int restoredGroups = 0;
                                for (Map.Entry<Integer, List<ItemFrame>> groupEntry : validFramesByGroup.entrySet()) {
                                    int groupId = groupEntry.getKey();
                                    MapMetadata meta = metaByGroup.get(groupId);
                                    List<ItemFrame> frames = groupEntry.getValue();
                                    if (meta == null || frames.isEmpty()) continue;

                                    List<FrameNode> nodes = new ArrayList<>();
                                    for (ItemFrame frame : frames) {
                                        Integer mapId = frame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);
                                        if (mapId == null) continue;

                                        ItemStack bukkitMap = new ItemStack(Material.FILLED_MAP);
                                        if (bukkitMap.getItemMeta() instanceof MapMeta mapMeta) {
                                            mapMeta.setMapId(mapId);
                                            bukkitMap.setItemMeta(mapMeta);
                                        }
                                        com.github.retrooper.packetevents.protocol.item.ItemStack peItem = SpigotConversionUtil.fromBukkitItemStack(bukkitMap);

                                        FrameNode node = new FrameNode(frame.getEntityId(), frame.getUniqueId(), frame.getWorld().getUID(),
                                                frame.getLocation().getChunk().getX(), frame.getLocation().getChunk().getZ(),
                                                frame.getLocation().getBlockX(), frame.getLocation().getBlockY(), frame.getLocation().getBlockZ(),
                                                mapId, peItem);
                                        chunkTrackerListener.addNodeToCache(node);
                                        nodes.add(node);
                                    }

                                    if (!nodes.isEmpty()) {
                                        SyncGroup group = new SyncGroup(meta, new CopyOnWriteArrayList<>(nodes), flatFileStorage, renderManager.getGlobalFrameCache(), vtExecutor, null, renderManager.getViewDistance(), configManager.maxGifGridSize);
                                        renderManager.registerSyncGroup(groupId, group);
                                        restoredGroups++;
                                    }
                                }

                                plugin.getLogger().info("[Emage] Reload / Chunk-ban repair complete: cleaned " + fixedCount
                                        + " broken frames, removed " + finalCleanedDb + " orphaned DB records, restored "
                                        + restoredGroups + " active sync groups.");
                            });

                        } catch (Exception e) {
                            plugin.getLogger().warning("[Emage] Reload chunk-ban scan error: " + e.getMessage());
                        }
                    });
                })
        );
    }

    private long getBlockKey(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }

    private List<ItemFrame> findContiguousEmageFrames(ItemFrame start, List<Integer> validMapIds) {
        List<ItemFrame> result = new ArrayList<>();

        int estimatedRadius = (int) Math.ceil(Math.sqrt(validMapIds.size())) + 2;

        Map<Long, ItemFrame> cache = new HashMap<>();
        for (Entity entity : start.getWorld().getNearbyEntities(start.getLocation(), estimatedRadius, estimatedRadius, estimatedRadius)) {
            if (entity instanceof ItemFrame f && f.getFacing() == start.getFacing()) {
                if (f.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)) {
                    int mapId = f.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);
                    if (validMapIds.contains(mapId)) {
                        cache.put(getBlockKey(f.getLocation().getBlockX(), f.getLocation().getBlockY(), f.getLocation().getBlockZ()), f);
                    }
                }
            }
        }

        Set<UUID> visited = new HashSet<>();
        Queue<ItemFrame> queue = new LinkedList<>();

        queue.add(start);

        int maxIterations = validMapIds.size() * 2 + 10;
        int iterations = 0;

        while (!queue.isEmpty()) {
            if (iterations++ > maxIterations) break;

            ItemFrame current = queue.poll();
            if (current == null) continue;

            UUID uniqueId = current.getUniqueId();
            if (uniqueId == null || !visited.add(uniqueId)) continue;

            result.add(current);

            int x = current.getLocation().getBlockX();
            int y = current.getLocation().getBlockY();
            int z = current.getLocation().getBlockZ();

            checkNeighbor(cache, visited, queue, x + 1, y, z);
            checkNeighbor(cache, visited, queue, x - 1, y, z);
            checkNeighbor(cache, visited, queue, x, y + 1, z);
            checkNeighbor(cache, visited, queue, x, y - 1, z);
            checkNeighbor(cache, visited, queue, x, y, z + 1);
            checkNeighbor(cache, visited, queue, x, y, z - 1);
        }
        return result;
    }

    private void checkNeighbor(Map<Long, ItemFrame> cache, Set<UUID> visited, Queue<ItemFrame> queue, int x, int y, int z) {
        ItemFrame neighbor = cache.get(getBlockKey(x, y, z));
        if (neighbor != null && !visited.contains(neighbor.getUniqueId())) {
            queue.add(neighbor);
        }
    }

    private record ParsedRenderArgs(String url, int columns, int rows) {}

    private ParsedRenderArgs parseRenderArgs(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return new ParsedRenderArgs("", -1, -1);
        }
        String trimmed = rawInput.trim();
        String[] parts = trimmed.split("\\s+");
        if (parts.length >= 3) {
            try {
                int c = Integer.parseInt(parts[parts.length - 2]);
                int r = Integer.parseInt(parts[parts.length - 1]);
                if (c > 0 && r > 0) {
                    int endIdx = trimmed.lastIndexOf(parts[parts.length - 2]);
                    String u = trimmed.substring(0, endIdx).trim();
                    return new ParsedRenderArgs(cleanUrl(u), c, r);
                }
            } catch (NumberFormatException ignored) {}
            try {
                int c = Integer.parseInt(parts[0]);
                int r = Integer.parseInt(parts[1]);
                if (c > 0 && r > 0) {
                    String u = trimmed.substring(parts[0].length() + parts[1].length() + 1).trim();
                    return new ParsedRenderArgs(cleanUrl(u), c, r);
                }
            } catch (NumberFormatException ignored) {}
        }
        return new ParsedRenderArgs(cleanUrl(trimmed), -1, -1);
    }

    private String cleanUrl(String raw) {
        if (raw == null) return "";
        String url = raw.trim();
        if ((url.startsWith("\"") && url.endsWith("\""))
                || (url.startsWith("'") && url.endsWith("'"))
                || (url.startsWith("<") && url.endsWith(">"))) {
            url = url.substring(1, url.length() - 1).trim();
        }
        url = url.replace("&amp;", "&");
        if (url.contains("google.") && (url.contains("/imgres?") || url.contains("/imgres&"))) {
            int idx = url.indexOf("imgurl=");
            if (idx != -1) {
                int end = url.indexOf('&', idx);
                String encoded = (end != -1) ? url.substring(idx + 7, end) : url.substring(idx + 7);
                try {
                    url = java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
            }
        }
        if (url.startsWith("//")) {
            url = "https:" + url;
        } else if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        return url;
    }

    private boolean isLikelyNonImageUrl(String url) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".php") || lower.endsWith(".asp")
                || (!lower.contains("image") && !lower.contains("img") && !lower.contains("photo") && !lower.contains("pic") && !lower.matches("(?i).*\\.(png|jpg|jpeg|gif|webp)(\\?.*)?$"));
    }

    private void handleRenderSync(Player player, String url, int inputColumns, int inputRows) {
        if (activeProcessingTasks.get() >= configManager.maxConcurrentTasks) {
            messageManager.sendMaxTasksReached(player);
            return;
        }

        if (inputColumns > configManager.maxImageGridSize || inputRows > configManager.maxImageGridSize) {
            messageManager.sendImageSizeLimit(player, configManager.maxImageGridSize, configManager.maxImageGridSize);
            return;
        }

        Long lastRenderTimeObj = playerCooldowns.getIfPresent(player.getUniqueId());
        long lastRenderTime = lastRenderTimeObj == null ? 0L : lastRenderTimeObj;
        if (System.currentTimeMillis() - lastRenderTime < (configManager.cooldownSeconds * 1000L)) {
            messageManager.sendCooldownActive(player);
            return;
        }

        Entity target = player.getTargetEntity(10);
        if (!(target instanceof ItemFrame clickedFrame)) {
            messageManager.sendNoFrame(player);
            return;
        }

        if (clickedFrame.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)) {
            plugin.getLogger().info("Clicked frame yaw: " + clickedFrame.getLocation().getYaw() + ", rotation: " + clickedFrame.getRotation());
            int oldMapId = clickedFrame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);

            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    Optional<MapMetadata> metaOpt = repository.getMetadataByMapId(oldMapId);
                    if (metaOpt.isPresent()) {
                        MapMetadata meta = metaOpt.get();

                        if (!player.hasPermission("emage.admin") && !player.getUniqueId().equals(meta.creatorUUID())) {
                            Bukkit.getScheduler().runTask(plugin, () -> messageManager.sendNoPermission(player));
                            return;
                        }

                        List<Integer> groupMapIds = repository.getMapIdsForGroup(meta.syncGroupID());

                        Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!hasMap(clickedFrame, oldMapId) || isReserved(clickedFrame)) return;
                            List<ItemFrame> wallFrames = findContiguousEmageFrames(clickedFrame, groupMapIds);
                            Set<UUID> wallFrameUuids = wallFrames.stream().map(Entity::getUniqueId).collect(Collectors.toSet());

                            GridUtil.GridData gridData;
                            try {
                                gridData = GridUtil.detectGrid(clickedFrame, inputColumns, inputRows, configManager.maxImageGridSize,
                                        f -> wallFrameUuids.contains(f.getUniqueId())
                                                || (f.getItem().getType() == Material.AIR && !f.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)));
                                if (gridData == null) {
                                    if (inputColumns == -1) messageManager.sendAutoDetectFailed(player);
                                    else messageManager.sendNotEnoughFrames(player, inputColumns, inputRows);
                                    return;
                                }
                            } catch (GridUtil.MissingFrameException e) {
                                spawnMissingParticle(player, clickedFrame, e);
                                if (inputColumns == -1) messageManager.sendAutoDetectFailed(player);
                                else messageManager.sendNotEnoughFrames(player, inputColumns, inputRows);
                                return;
                            }

                            startImagePipeline(player, url, gridData, wallFrames, () -> {
                                SyncGroup group = renderManager.getSyncGroup(meta.syncGroupID());
                                for (ItemFrame frame : wallFrames) {
                                    frame.getPersistentDataContainer().remove(interactListener.getEmageKey());
                                    frame.getPersistentDataContainer().remove(interactListener.getLoadingKey());
                                    frame.setItem(new ItemStack(Material.AIR));
                                    frame.setVisible(true);
                                    if (group != null) {
                                        group.getNodes().removeIf(node -> node.getFrameUUID().equals(frame.getUniqueId()));
                                    }
                                    chunkTrackerListener.removeNodeFromCache(frame.getUniqueId(), frame.getLocation().getChunk().getChunkKey());
                                    if (!gridData.frames().contains(frame)) {
                                        repository.removePlacedFrameByUUIDAsync(frame.getUniqueId());
                                    }
                                }
                                if (group != null && group.getNodes().isEmpty()) {
                                    renderManager.unregisterSyncGroup(meta.syncGroupID());
                                }
                                renderManager.clearQueue(player.getUniqueId());
                            });
                        });
                    } else {
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!hasMap(clickedFrame, oldMapId) || isReserved(clickedFrame)) return;
                            detectAndStartPipeline(player, url, inputColumns, inputRows, clickedFrame, List.of(clickedFrame), () -> {
                                clickedFrame.getPersistentDataContainer().remove(interactListener.getEmageKey());
                                chunkTrackerListener.removeNodeFromCache(clickedFrame.getUniqueId(), clickedFrame.getLocation().getChunk().getChunkKey());
                            });
                        });
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning("Failed to inspect old grid during overwrite: " + e.getMessage());
                    Bukkit.getScheduler().runTask(plugin, () -> messageManager.sendReadError(player, messageManager.getErrorUnknown()));
                }
            });
        } else {
            detectAndStartPipeline(player, url, inputColumns, inputRows, clickedFrame, List.of(), () -> {});
        }
    }

    private void detectAndStartPipeline(Player player, String url, int inputColumns, int inputRows, ItemFrame clickedFrame,
                                        List<ItemFrame> replaced, Runnable beforeApply) {
        GridUtil.GridData gridData;
        try {
            gridData = GridUtil.detectGrid(clickedFrame, inputColumns, inputRows, configManager.maxImageGridSize, f ->
                    replaced.contains(f) || (f.getItem().getType() == Material.AIR
                            && !f.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)));
            if (gridData == null) {
                if (inputColumns == -1) messageManager.sendAutoDetectFailed(player);
                else messageManager.sendNotEnoughFrames(player, inputColumns, inputRows);
                return;
            }
        } catch (GridUtil.MissingFrameException e) {
            spawnMissingParticle(player, clickedFrame, e);
            if (inputColumns == -1) messageManager.sendAutoDetectFailed(player);
            else messageManager.sendNotEnoughFrames(player, inputColumns, inputRows);
            return;
        }
        startImagePipeline(player, url, gridData, replaced, beforeApply);
    }

    private boolean fitsChunkFrameLimit(Player player, List<ItemFrame> frames, List<ItemFrame> replaced) {
        Map<Long, Chunk> chunks = new HashMap<>();
        Map<Long, Integer> incoming = new HashMap<>();
        for (ItemFrame frame : frames) {
            Chunk chunk = frame.getLocation().getChunk();
            chunks.putIfAbsent(chunk.getChunkKey(), chunk);
            incoming.merge(chunk.getChunkKey(), 1, Integer::sum);
        }
        Set<UUID> replacedIds = replaced.stream().map(Entity::getUniqueId).collect(Collectors.toSet());
        for (Chunk chunk : chunks.values()) {
            int occupied = 0;
            int removed = 0;
            for (Entity entity : chunk.getEntities()) {
                if (!(entity instanceof ItemFrame frame)) continue;
                var data = frame.getPersistentDataContainer();
                if (data.has(interactListener.getEmageKey(), PersistentDataType.INTEGER)
                        || data.has(interactListener.getLoadingKey(), PersistentDataType.BYTE)) {
                    occupied++;
                    if (replacedIds.contains(frame.getUniqueId())) removed++;
                }
            }
            int projected = occupied - removed + incoming.get(chunk.getChunkKey());
            if (projected > configManager.maxMapFramesPerChunk && projected > occupied) {
                messageManager.sendChunkFrameLimit(player, chunk.getX(), chunk.getZ(), configManager.maxMapFramesPerChunk);
                return false;
            }
        }
        return true;
    }

    private void spawnMissingParticle(Player player, ItemFrame frame, GridUtil.MissingFrameException e) {
        org.bukkit.Location loc = new org.bukkit.Location(frame.getWorld(), e.x + 0.5, e.y + 0.5, e.z + 0.5);
        player.spawnParticle(org.bukkit.Particle.DUST, loc, 40, 0.2, 0.2, 0.2, new org.bukkit.Particle.DustOptions(org.bukkit.Color.RED, 1.5f));
    }

    private boolean hasMap(ItemFrame frame, int mapId) {
        return frame.isValid() && Objects.equals(mapId,
                frame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER));
    }

    private boolean isReserved(ItemFrame frame) {
        return frame.getPersistentDataContainer().has(interactListener.getLoadingKey(), PersistentDataType.BYTE);
    }

    private void revertLoadingSpinner(List<ItemFrame> frames) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (ItemFrame frame : frames) {
                frame.getPersistentDataContainer().remove(interactListener.getLoadingKey());
                if (frame.getItem().getType() == Material.CLOCK) {
                    frame.setGlowing(false);
                    frame.setItem(new ItemStack(Material.AIR));
                }
            }
        });
    }

    private void finalizeFrameApplication(Player player, List<ItemFrame> gridFrames, MapMetadata meta,
                                          List<Integer> mapIds, Map<Integer, MapFrameUpdate> baseFrame,
                                          List<ItemFrame> reservedFrames, Runnable beforeApply, Runnable decrementTask) {
        try {
            if (reservedFrames.stream().anyMatch(frame -> !frame.isValid() || !isReserved(frame))) {
                if (baseFrame != null) baseFrame.values().forEach(MapFrameUpdate::freeMemory);
                revertLoadingSpinner(reservedFrames);
                messageManager.clearActionBar(player);
                messageManager.sendNoFrame(player);
                return;
            }
            beforeApply.run();
            List<FrameNode> nodes = new ArrayList<>();
            com.github.retrooper.packetevents.protocol.player.User user = com.github.retrooper.packetevents.PacketEvents.getAPI().getPlayerManager().getUser(player);

            int clickedYawIndex = Math.round(gridFrames.get(0).getLocation().getYaw() / 90f) & 3;

            for (int i = 0; i < gridFrames.size(); i++) {
                ItemFrame currentFrame = gridFrames.get(i);
                int mapId = mapIds.get(i);

                int frameYawIndex = Math.round(currentFrame.getLocation().getYaw() / 90f) & 3;
                int rotationSteps = 0;

                if (currentFrame.getFacing() == org.bukkit.block.BlockFace.DOWN) {
                    rotationSteps = (frameYawIndex - clickedYawIndex);
                } else if (currentFrame.getFacing() == org.bukkit.block.BlockFace.UP) {
                    rotationSteps = (clickedYawIndex - frameYawIndex);
                }
                rotationSteps = (rotationSteps % 4 + 4) % 4;

                org.bukkit.Rotation bukkitRotation = switch(rotationSteps) {
                    case 0 -> org.bukkit.Rotation.NONE;
                    case 1 -> org.bukkit.Rotation.CLOCKWISE;
                    case 2 -> org.bukkit.Rotation.FLIPPED;
                    case 3 -> org.bukkit.Rotation.COUNTER_CLOCKWISE;
                    default -> org.bukkit.Rotation.NONE;
                };

                currentFrame.setRotation(bukkitRotation);
                currentFrame.setVisible(false);
                currentFrame.setGlowing(false);
                currentFrame.getPersistentDataContainer().remove(interactListener.getLoadingKey());
                currentFrame.getPersistentDataContainer().set(interactListener.getEmageKey(), PersistentDataType.INTEGER, mapId);

                ItemStack bukkitMap = new ItemStack(Material.FILLED_MAP);
                if (bukkitMap.getItemMeta() instanceof MapMeta mapMeta) {
                    mapMeta.setMapId(mapId);
                    bukkitMap.setItemMeta(mapMeta);
                }
                currentFrame.setItem(bukkitMap);

                com.github.retrooper.packetevents.protocol.item.ItemStack peItem = SpigotConversionUtil.fromBukkitItemStack(bukkitMap);

                FrameNode node = new FrameNode(currentFrame.getEntityId(), currentFrame.getUniqueId(), currentFrame.getWorld().getUID(),
                        currentFrame.getLocation().getChunk().getX(), currentFrame.getLocation().getChunk().getZ(),
                        currentFrame.getLocation().getBlockX(), currentFrame.getLocation().getBlockY(), currentFrame.getLocation().getBlockZ(), mapId, peItem);

                chunkTrackerListener.addNodeToCache(node);
                nodes.add(node);

                if (user != null) {
                    packetSender.spoofItemFrameMap(user, node);
                }
            }

            repository.addPlacedFramesAsync(meta.syncGroupID(), gridFrames);

            SyncGroup group = renderManager.getSyncGroup(meta.syncGroupID());
            if (group == null) {
                group = new SyncGroup(meta, new CopyOnWriteArrayList<>(nodes), flatFileStorage, renderManager.getGlobalFrameCache(), vtExecutor, baseFrame, renderManager.getViewDistance(), configManager.maxGifGridSize);
                final SyncGroup finalGroup = group;
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    renderManager.registerSyncGroup(meta.syncGroupID(), finalGroup);
                }, 1L);
            } else {
                group.addNewWall(nodes);
            }

            org.bukkit.Location loc = gridFrames.get(0).getLocation();
            plugin.getLogger().info("Player " + player.getName() + " placed image: " + meta.sourceUrl() +
                                    " at X:" + loc.getBlockX() + " Y:" + loc.getBlockY() + " Z:" + loc.getBlockZ() +
                                    " in world " + loc.getWorld().getName());

            messageManager.clearActionBar(player);
            messageManager.sendSuccess(player, gridFrames.size(), meta.syncGroupID());
        } finally {
            decrementTask.run();
        }
    }

    /**
     * Experiment for a future "show a whole GIF frame at once" mode: sends a red/white pattern into a spare map id and then
     * switches the item frame the admin looks at to that map for three seconds, with the given method.
     */
    private void runFlipTest(Player player, String method, int metadataIndex) {
        net.kyori.adventure.text.Component prefix = net.kyori.adventure.text.Component.text("Emage fliptest: ");
        Entity target = player.getTargetEntity(8);
        if (!(target instanceof ItemFrame frame)) {
            player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("посмотрите на рамку с картинкой (ближе 8 блоков) и повторите команду")));
            return;
        }
        ItemStack realItem = frame.getItem();
        if (!(realItem.getItemMeta() instanceof MapMeta realMeta) || !realMeta.hasMapId()) {
            player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("в этой рамке нет карты")));
            return;
        }
        com.github.retrooper.packetevents.protocol.player.User user = com.github.retrooper.packetevents.PacketEvents.getAPI().getPlayerManager().getUser(player);
        if (user == null) {
            player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("игрок не найден в PacketEvents")));
            return;
        }
        boolean equipmentMethod = method.equalsIgnoreCase("equipment");
        int spareId = realMeta.getMapId() | 0x20000000;
        int entityId = frame.getEntityId();

        io.netty.buffer.ByteBuf pattern = io.netty.buffer.Unpooled.buffer();
        int id = spareId;
        while ((id & -128) != 0) {
            pattern.writeByte(id & 127 | 128);
            id >>>= 7;
        }
        pattern.writeByte(id);
        pattern.writeByte(0);
        pattern.writeBoolean(true);
        pattern.writeBoolean(false);
        pattern.writeByte(128);
        pattern.writeByte(128);
        pattern.writeByte(0);
        pattern.writeByte(0);
        pattern.writeByte(0x80);
        pattern.writeByte(0x80);
        pattern.writeByte(0x01);
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                pattern.writeByte(((x / 16) + (y / 16)) % 2 == 0 ? 18 : 34);
            }
        }
        net.ed1thy.emage.model.DeltaFrame delta = new net.ed1thy.emage.model.DeltaFrame(0, spareId, pattern);
        com.github.retrooper.packetevents.wrapper.PacketWrapper<?> patternPacket = packetSender.createMapPacket(delta);
        pattern.release();
        if (patternPacket == null) {
            player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("не удалось подготовить тестовую картинку")));
            return;
        }
        user.sendPacket(patternPacket);

        ItemStack spareBukkit = new ItemStack(Material.FILLED_MAP);
        if (spareBukkit.getItemMeta() instanceof MapMeta spareMeta) {
            spareMeta.setMapId(spareId);
            spareBukkit.setItemMeta(spareMeta);
        }
        com.github.retrooper.packetevents.protocol.item.ItemStack spareItem = SpigotConversionUtil.fromBukkitItemStack(spareBukkit);
        com.github.retrooper.packetevents.protocol.item.ItemStack realPeItem = SpigotConversionUtil.fromBukkitItemStack(realItem);

        player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("через секунду картинка в этой рамке на 3 секунды заменится красно-белой шахматкой, потом вернётся. Метод: "
                + (equipmentMethod ? "equipment" : "metadata (индекс " + metadataIndex + ")") + ". Если шахматка не появилась, так и напишите.")));

        Runnable flipToSpare = () -> user.sendPacket(flipPacket(entityId, spareItem, equipmentMethod, metadataIndex));
        Runnable flipBack = () -> {
            user.sendPacket(flipPacket(entityId, realPeItem, equipmentMethod, metadataIndex));
            player.sendMessage(prefix.append(net.kyori.adventure.text.Component.text("готово, картинка возвращена")));
        };
        Bukkit.getScheduler().runTaskLater(plugin, flipToSpare, 20L);
        Bukkit.getScheduler().runTaskLater(plugin, flipBack, 80L);
    }

    private static com.github.retrooper.packetevents.wrapper.PacketWrapper<?> flipPacket(int entityId, com.github.retrooper.packetevents.protocol.item.ItemStack item,
                                                                                           boolean equipment, int metadataIndex) {
        if (equipment) {
            return new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment(entityId,
                    java.util.Collections.singletonList(new com.github.retrooper.packetevents.protocol.player.Equipment(
                            com.github.retrooper.packetevents.protocol.player.EquipmentSlot.MAIN_HAND, item)));
        }
        java.util.List<com.github.retrooper.packetevents.protocol.entity.data.EntityData<?>> data = new java.util.ArrayList<>();
        data.add(new com.github.retrooper.packetevents.protocol.entity.data.EntityData<>(metadataIndex,
                com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes.ITEMSTACK, item));
        return new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata(entityId, data);
    }

    private String writeDebugDump(java.util.List<String> lines) {
        try {
            java.io.File folder = new java.io.File(plugin.getDataFolder(), "debug");
            if (!folder.isDirectory() && !folder.mkdirs()) return null;
            String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            java.io.File file = new java.io.File(folder, "report-" + stamp + ".txt");
            java.nio.file.Files.write(file.toPath(), lines, java.nio.charset.StandardCharsets.UTF_8);
            java.io.File[] old = folder.listFiles((dir, name) -> name.startsWith("report-") && name.endsWith(".txt"));
            if (old != null && old.length > 20) {
                java.util.Arrays.sort(old, java.util.Comparator.comparingLong(java.io.File::lastModified));
                for (int i = 0; i < old.length - 20; i++) {
                    java.nio.file.Files.deleteIfExists(old[i].toPath());
                }
            }
            return "plugins/Emage/debug/" + file.getName();
        } catch (Exception e) {
            plugin.getLogger().warning("Could not write the debug report: " + e);
            return null;
        }
    }

    private String getFriendlyErrorMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }

        String msg = cause.getMessage() == null ? "" : cause.getMessage();

        if (cause instanceof UnknownHostException) {
            return messageManager.getErrorUnknownHost();
        } else if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
            return messageManager.getErrorTimeout();
        } else if (cause instanceof ConnectException) {
            return messageManager.getErrorConnect();
        } else if (cause instanceof javax.net.ssl.SSLException) {
            return messageManager.getErrorSsl();
        }

        if (msg.contains("blocked") || msg.contains("Cloud Metadata")) {
            return messageManager.getErrorBlocked();
        }
        if (msg.contains("URL scheme")) {
            return messageManager.getErrorBadScheme();
        }
        if (msg.contains("exceed the safe limit")) {
            return messageManager.getErrorDimensionsLimit();
        }
        if (msg.contains("Download size limit exceeded") || msg.contains("file size exceeds")) {
            return msg.contains("file size exceeds") ? messageManager.getErrorFileTooLarge() : messageManager.getErrorSizeLimit();
        }
        if (msg.contains("valid image MIME type")) {
            int colon = msg.lastIndexOf(':');
            return messageManager.getErrorNotImage(colon >= 0 ? msg.substring(colon + 1).trim() : null);
        }
        if (msg.contains("Unsupported image format") || msg.contains("invalid image header") || msg.contains("Failed to read image stream")) {
            return messageManager.getUnsupportedFormat();
        }
        if (msg.contains("Exceeded maximum allowed redirects")) {
            return messageManager.getErrorTooManyRedirects();
        }
        if (msg.contains("redirect status code")) {
            return messageManager.getErrorBadRedirect();
        }
        if (msg.startsWith("HTTP Error:")) {
            return messageManager.getErrorHttp(msg.substring("HTTP Error:".length()).trim());
        }

        plugin.getLogger().warning("Image error: " + throwable);
        return messageManager.getErrorUnknown();
    }

    private void rejectOversizedGif(Player player, List<ItemFrame> frames, Runnable decrementTask) {
        messageManager.sendGifSizeLimit(player, configManager.maxGifGridSize, configManager.maxGifGridSize);
        messageManager.clearActionBar(player);
        revertLoadingSpinner(frames);
        decrementTask.run();
    }

    private void startImagePipeline(Player player, String url, GridUtil.GridData gridData,
                                    List<ItemFrame> replaced, Runnable beforeApply) {
        int finalColumns = gridData.columns();
        int finalRows = gridData.rows();
        List<ItemFrame> gridFrames = gridData.frames();

        Set<ItemFrame> reserved = new LinkedHashSet<>(gridFrames);
        reserved.addAll(replaced);
        if (reserved.stream().anyMatch(frame -> !frame.isValid() || isReserved(frame))) {
            messageManager.sendProtectedFrame(player);
            return;
        }
        if (activeProcessingTasks.get() >= configManager.maxConcurrentTasks) {
            messageManager.sendMaxTasksReached(player);
            return;
        }
        if (!fitsChunkFrameLimit(player, gridFrames, replaced)) return;
        List<ItemFrame> reservedFrames = List.copyOf(reserved);

        playerCooldowns.put(player.getUniqueId(), System.currentTimeMillis());
        activeProcessingTasks.incrementAndGet();

        AtomicBoolean counterDecremented = new AtomicBoolean(false);
        Runnable decrementTask = () -> {
            if (counterDecremented.compareAndSet(false, true)) {
                activeProcessingTasks.decrementAndGet();
            }
        };

        try {
            for (ItemFrame frame : reservedFrames) {
                if (frame.getItem().getType() == Material.AIR) {
                    frame.setItem(new ItemStack(Material.CLOCK));
                    frame.setGlowing(true);
                }
                frame.getPersistentDataContainer().set(interactListener.getLoadingKey(), PersistentDataType.BYTE, (byte) 1);
            }

            messageManager.sendProcessing(player, finalColumns, finalRows);
            messageManager.sendDownloading(player);
        } catch (Exception e) {
            revertLoadingSpinner(reservedFrames);
            decrementTask.run();
            throw e;
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Optional<MapMetadata> urlMeta = repository.getMetadataByUrl(url, finalColumns, finalRows);
                if (urlMeta.isPresent() && flatFileStorage.groupExists(urlMeta.get().syncGroupID())) {
                    MapMetadata meta = urlMeta.get();
                    if (meta.isAnimated() && meta.exceedsGridSize(configManager.maxGifGridSize)) {
                        rejectOversizedGif(player, reservedFrames, decrementTask);
                        return;
                    }
                    List<Integer> mapIds = repository.getMapIdsForGroup(meta.syncGroupID());
                    if (mapIds.size() == finalColumns * finalRows) {
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            finalizeFrameApplication(player, gridFrames, meta, mapIds, null,
                                    reservedFrames, beforeApply, decrementTask);
                        });
                        return;
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to check URL cache: " + e.getMessage());
            }

            imageDownloader.downloadImageStream(url).whenComplete((inputStream, throwable) -> {
                if (throwable != null) {
                    String friendlyError = getFriendlyErrorMessage(throwable);
                    messageManager.sendError(player, friendlyError);
                    messageManager.clearActionBar(player);
                    revertLoadingSpinner(reservedFrames);
                    decrementTask.run();

                    if (isLikelyNonImageUrl(url)) {
                        messageManager.sendSmartUrlHint(player);
                    }
                    return;
                }

                CompletableFuture.runAsync(() -> {
                    try {
                        byte[] imageBytes = inputStream.readAllBytes();
                        closeStreamQuietly(inputStream);

                        MessageDigest md = MessageDigest.getInstance("MD5");
                        byte[] hashBytes = md.digest(imageBytes);
                        StringBuilder sb = new StringBuilder();
                        for (byte b : hashBytes) sb.append(String.format("%02x", b));
                        String fileHash = sb.toString();

                        Optional<MapMetadata> existingMeta = repository.getMetadataByHash(fileHash, finalColumns, finalRows);

                        if (existingMeta.isPresent() && flatFileStorage.groupExists(existingMeta.get().syncGroupID())) {
                            MapMetadata meta = existingMeta.get();
                            if (meta.isAnimated() && meta.exceedsGridSize(configManager.maxGifGridSize)) {
                                rejectOversizedGif(player, reservedFrames, decrementTask);
                                return;
                            }
                            List<Integer> mapIds = repository.getMapIdsForGroup(meta.syncGroupID());
                            if (mapIds.size() == finalColumns * finalRows) {
                                Bukkit.getScheduler().runTask(plugin, () -> {
                                    finalizeFrameApplication(player, gridFrames, meta, mapIds, null,
                                            reservedFrames, beforeApply, decrementTask);
                                });
                                return;
                            }
                        }

                        javax.imageio.ImageIO.setUseCache(false);
                        boolean isGif = imageBytes.length > 3 && imageBytes[0] == 'G' && imageBytes[1] == 'I' && imageBytes[2] == 'F';
                        ImageFrameProvider provider;

                        if (isGif) {
                            net.ed1thy.emage.processing.GifDecoder gifDecoder = new net.ed1thy.emage.processing.GifDecoder(configManager.maxGifFrames);
                            gifDecoder.read(imageBytes);
                            provider = gifDecoder;
                        } else {
                            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new ByteArrayInputStream(imageBytes));
                            if (img == null) {
                                messageManager.sendReadError(player, messageManager.getUnsupportedFormat());
                                messageManager.clearActionBar(player);
                                revertLoadingSpinner(reservedFrames);
                                decrementTask.run();

                                if (isLikelyNonImageUrl(url)) {
                                    messageManager.sendSmartUrlHint(player);
                                }
                                return;
                            }
                            provider = new net.ed1thy.emage.processing.StaticImageProvider(img);
                        }

                        int totalFrames = provider.getFrameCount();
                        int delayMs = provider.getDelayMs();
                        if (delayMs <= 0) delayMs = 100;

                        boolean isAnimated = totalFrames > 1;

                        if (isAnimated && (finalColumns > configManager.maxGifGridSize || finalRows > configManager.maxGifGridSize)) {
                            rejectOversizedGif(player, reservedFrames, decrementTask);
                            return;
                        }
                        if (!isAnimated && (finalColumns > configManager.maxImageGridSize || finalRows > configManager.maxImageGridSize)) {
                            messageManager.sendImageSizeLimit(player, configManager.maxImageGridSize, configManager.maxImageGridSize);
                            messageManager.clearActionBar(player);
                            revertLoadingSpinner(reservedFrames);
                            decrementTask.run();
                            return;
                        }
                        if (isAnimated && totalFrames > configManager.maxGifFrames) {
                            messageManager.sendGifFrameLimit(player, configManager.maxGifFrames, totalFrames);
                            messageManager.clearActionBar(player);
                            revertLoadingSpinner(reservedFrames);
                            decrementTask.run();
                            return;
                        }

                        final long heapPerMap = 16384L * (isAnimated ? 5L : 3L);
                        final long nativePerMap = 33_000L;
                        final long heapBase = 16L * 1024 * 1024;
                        long maps = (long) finalColumns * finalRows;
                        if (!net.ed1thy.emage.util.MemoryGuard.fits(maps * heapPerMap + heapBase, maps * nativePerMap)) {
                            int fits = Math.max(finalColumns, finalRows);
                            while (fits > 1) {
                                fits--;
                                long m = (long) fits * fits;
                                if (net.ed1thy.emage.util.MemoryGuard.fits(m * heapPerMap + heapBase, m * nativePerMap)) break;
                            }
                            if (isAnimated) {
                                messageManager.sendGifSizeLimit(player, fits, fits);
                            } else {
                                messageManager.sendImageSizeLimit(player, fits, fits);
                            }
                            messageManager.clearActionBar(player);
                            revertLoadingSpinner(reservedFrames);
                            decrementTask.run();
                            return;
                        }

                        MapMetadata meta = repository.createSyncGroup(player.getUniqueId(), url, fileHash, finalColumns, finalRows, totalFrames, delayMs);
                        List<Integer> mapIds = repository.allocateVirtualMapIds(meta.syncGroupID(), finalColumns * finalRows);

                        pipeline.processStreamAsync(provider, meta.syncGroupID(), mapIds, finalColumns, finalRows, progress -> {
                            int percent = (int) Math.round(progress * 100);
                            messageManager.sendProcessingFrames(player, percent);
                        }).whenComplete((baseFrame, err) -> {
                            if (err != null) {
                                err.printStackTrace();
                                messageManager.sendProcessError(player, getFriendlyErrorMessage(err));
                                messageManager.clearActionBar(player);
                                revertLoadingSpinner(reservedFrames);
                                decrementTask.run();
                                return;
                            }

                            Bukkit.getScheduler().runTask(plugin, () -> {
                                finalizeFrameApplication(player, gridFrames, meta, mapIds, baseFrame,
                                        reservedFrames, beforeApply, decrementTask);
                            });
                        });

                    } catch (Exception e) {
                        messageManager.sendReadError(player, getFriendlyErrorMessage(e));
                        messageManager.clearActionBar(player);
                        revertLoadingSpinner(reservedFrames);
                        closeStreamQuietly(inputStream);
                        decrementTask.run();
                    }
                }, vtExecutor);
            });
        });
    }

    private void handleRemoveSync(Player player, int expectedSyncGroupId) {
        Entity target = player.getTargetEntity(10);
        if (!(target instanceof ItemFrame clickedFrame)) {
            messageManager.sendNoFrame(player);
            return;
        }

        if (isReserved(clickedFrame)) {
            messageManager.sendProtectedFrame(player);
            return;
        }

        if (!clickedFrame.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)) {
            messageManager.sendNotEmageFrame(player);
            return;
        }

        int mapId = clickedFrame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Optional<MapMetadata> metaOpt = repository.getMetadataByMapId(mapId);
                if (metaOpt.isEmpty()) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!hasMap(clickedFrame, mapId) || isReserved(clickedFrame)) return;
                        clickedFrame.getPersistentDataContainer().remove(interactListener.getEmageKey());
                        clickedFrame.setItem(new ItemStack(Material.AIR));
                        clickedFrame.setVisible(true);
                        messageManager.sendGridRemoved(player);
                    });
                    return;
                }

                MapMetadata meta = metaOpt.get();

                if (expectedSyncGroupId != -1 && meta.syncGroupID() != expectedSyncGroupId) {
                    messageManager.sendUndoMismatch(player);
                    return;
                }

                if (!player.hasPermission("emage.admin") && !player.getUniqueId().equals(meta.creatorUUID())) {
                    messageManager.sendNoPermission(player);
                    return;
                }

                List<Integer> groupMapIds = repository.getMapIdsForGroup(meta.syncGroupID());

                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!hasMap(clickedFrame, mapId)) return;
                    SyncGroup group = renderManager.getSyncGroup(meta.syncGroupID());
                    List<ItemFrame> wallFrames = findContiguousEmageFrames(clickedFrame, groupMapIds);
                    if (wallFrames.stream().anyMatch(this::isReserved)) {
                        messageManager.sendProtectedFrame(player);
                        return;
                    }
                    Set<Integer> removedMapIds = new HashSet<>();

                    for (ItemFrame f : wallFrames) {
                        Integer frameMapId = f.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);
                        if (frameMapId != null) removedMapIds.add(frameMapId);
                        f.getPersistentDataContainer().remove(interactListener.getEmageKey());
                        f.getPersistentDataContainer().remove(interactListener.getLoadingKey());
                        f.setItem(new ItemStack(Material.AIR));
                        f.setVisible(true);

                        if (group != null) {
                            group.getNodes().removeIf(node -> node.getFrameUUID().equals(f.getUniqueId()));
                        }
                        chunkTrackerListener.removeNodeFromCache(f.getUniqueId(), f.getLocation().getChunk().getChunkKey());
                    }

                    if (group != null && group.getNodes().isEmpty()) {
                        renderManager.unregisterSyncGroup(meta.syncGroupID());
                    }
                    renderManager.purgeMapsForAll(removedMapIds);

                    messageManager.sendGridRemoved(player);

                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        try {
                            repository.removePlacedFrames(wallFrames);

                            if (repository.countPlacedFrames(meta.syncGroupID()) == 0) {
                                flatFileStorage.deleteSyncGroup(meta.syncGroupID());
                                repository.deleteSyncGroup(meta.syncGroupID());
                            }
                        } catch (Exception e) {
                            plugin.getLogger().warning("Failed to run GC check after remove: " + e.getMessage());
                        }
                    });
                });

            } catch (Exception e) {
                messageManager.sendCleanupFailed(player);
            }
        });
    }

    private void handleInfoSync(Player player) {
        Entity target = player.getTargetEntity(10);
        if (!(target instanceof ItemFrame frame)) {
            messageManager.sendNoFrame(player);
            return;
        }
        if (!frame.getPersistentDataContainer().has(interactListener.getEmageKey(), PersistentDataType.INTEGER)) {
            messageManager.sendNotEmageFrame(player);
            return;
        }
        int mapId = frame.getPersistentDataContainer().get(interactListener.getEmageKey(), PersistentDataType.INTEGER);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Optional<MapMetadata> metaOpt = repository.getMetadataByMapId(mapId);
                if (metaOpt.isEmpty()) {
                    messageManager.sendMetadataNotFound(player);
                    return;
                }
                MapMetadata meta = metaOpt.get();
                org.bukkit.OfflinePlayer creator = Bukkit.getOfflinePlayer(meta.creatorUUID());
                String authorName = creator.getName() != null ? creator.getName() : meta.creatorUUID().toString();
                String dateStr = messageManager.getInfoUnknownDate();
                if (meta.createdAt() > 0) {
                    java.time.Instant instant = java.time.Instant.ofEpochMilli(meta.createdAt());
                    java.time.format.DateTimeFormatter formatter = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
                            .withZone(java.time.ZoneId.systemDefault());
                    dateStr = formatter.format(instant);
                }
                final String finalAuthor = authorName;
                final String finalDate = dateStr;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    boolean isAdmin = player.hasPermission("emage.admin");
                    messageManager.sendInfo(player, finalAuthor, finalDate, meta.columns(), meta.rows(),
                            meta.columns() * meta.rows(), meta.isAnimated(), meta.totalFrames(), meta.delayMs(),
                            meta.sourceUrl(), isAdmin);
                });
            } catch (Exception e) {
                messageManager.sendError(player, getFriendlyErrorMessage(e));
            }
        });
    }

    private void closeStreamQuietly(InputStream stream) {
        if (stream != null) {
            try { stream.close(); } catch (Exception ignored) {}
        }
    }

    public void shutdown() {}
}
