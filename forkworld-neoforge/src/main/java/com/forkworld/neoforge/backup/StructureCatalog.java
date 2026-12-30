package com.forkworld.neoforge.backup;

import com.forkworld.web.WebServerBridge.Landmark;
import com.google.gson.JsonParser;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import java.util.*;

/** Capture at Web startup. Requests never access levels, biome resolvers or generators. */
final class StructureCatalog {
    private record Grid(long seed, RandomSpreadStructurePlacement spread) {}
    private final Map<String,Map<String,Grid>> grids = new HashMap<>();
    private final Map<String,Set<String>> registered = new TreeMap<>();
    Map<String,Set<String>> registered() { return registered; }
    private final List<Landmark> io = new ArrayList<>();

    StructureCatalog(MinecraftServer server) {
        for (var level : server.getAllLevels()) {
            String dim = level.dimension().identifier().toString();
            var state = level.getChunkSource().getGeneratorState();
            var grid = new TreeMap<String,Grid>();
            grids.put(dim,grid);
            var ids = new TreeSet<String>();
            registered.put(dim,ids);
            for (var holder : state.possibleStructureSets()) {
                var set = holder.value();
                for (var entry : set.structures()) entry.structure().unwrapKey().ifPresent(k ->
                        ids.add(k.identifier().toString()));
                // Reject subclasses including Unbound SoleSpread, which can override selection.
                if (set.placement().getClass() == RandomSpreadStructurePlacement.class) {
                    var spread = (RandomSpreadStructurePlacement) set.placement();
                    if (spread.spacing() <= 0 || spread.spacing() > 4096) continue;
                    for (var entry : set.structures()) entry.structure().unwrapKey().ifPresent(key ->
                            grid.putIfAbsent(key.identifier().toString(), new Grid(state.getLevelSeed(), spread)));
                }
            }
        }
        if (grids.containsKey("unbound:io")) {
            var resource = server.getResourceManager().getResource(
                    Identifier.parse("unbound:worldgen/density_function/io/loki.json"));
            resource.ifPresent(file -> {
                try (var in = file.open()) {
                    byte[] data = in.readNBytes(16385);
                    if (data.length > 16384) return;
                    var point = JsonParser.parseString(new String(data, java.nio.charset.StandardCharsets.UTF_8))
                            .getAsJsonObject().getAsJsonObject("input").getAsJsonObject("input")
                            .getAsJsonObject("spline").getAsJsonObject("coordinate").getAsJsonObject("input");
                    if (!"minecraft:distance_to_point".equals(point.get("type").getAsString())) return;
                    var xyz = point.getAsJsonArray("point");
                    int x = xyz.get(0).getAsInt(), z = xyz.get(2).getAsInt();
                    if (Math.abs((long)x) < 30000000 && Math.abs((long)z) < 30000000)
                        io.add(new Landmark("unbound:io_loki_bell","洛基之钟",x,z));
                } catch (Exception ignored) {
                    // A different pack layout has no trusted fixed point.
                }
            });
        }
    }

    List<Landmark> landmarks(String dim) {
        return dim.equals("unbound:io") ? List.copyOf(io) : List.of();
    }

    Set<String> types(String dim) {
        return grids.getOrDefault(dim,Map.of()).keySet();
    }

    List<Landmark> candidates(String dim, String id, int x, int z) {
        Grid grid = grids.getOrDefault(dim,Map.of()).get(id);
        if (grid == null) throw new IllegalArgumentException("该结构不支持普通网格预测");
        var result = new ArrayList<Landmark>();
        int step = grid.spread.spacing();
        for (int dx=-2; dx<=2; dx++) for (int dz=-2; dz<=2; dz++) {
            var pos = grid.spread.getPotentialStructureChunk(grid.seed, (x>>4)+dx*step, (z>>4)+dz*step);
            if (pos.x() < -1875000 || pos.z() < -1875000 || pos.x() >= 1875000 || pos.z() >= 1875000) continue;
            result.add(new Landmark(id,"",pos.x()*16+8,pos.z()*16+8));
        }
        return result;
    }
}
