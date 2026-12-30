package com.forkworld.neoforge.locate;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.*;
import java.util.*;
import java.util.regex.Pattern;

/** Only loaded by the separate locator JVM. Never reads, generates or saves live chunks. */
final class StructureSearch {
    private record Point(int x,int z) {}
    private record Candidate(StructureSet set,ChunkPos pos) {}
    private static final Pattern POINT = Pattern.compile("\"point\"\\s*:\\s*\\[\\s*(-?\\d+)\\s*,\\s*-?\\d+\\s*,\\s*(-?\\d+)\\s*\\]");
    private final Map<String,Set<Point>> hints = new HashMap<>();
    private final Map<Locator.Query,Locator.Result> cache = new LinkedHashMap<>();
    private final MinecraftServer server;
    StructureSearch(MinecraftServer server) { this.server = server; }

    // A distance field may describe a unique island. Use it only to prioritize checks,
    // never as proof of a structure. Thus new landmarks need no per-structure rules.
    private Set<Point> points(Identifier dim) {
        var points = new LinkedHashSet<Point>();
        points.add(new Point(0,0));
        var resources = server.getResourceManager().listResources("worldgen/density_function/"+dim.getPath(),
                id -> id.getNamespace().equals(dim.getNamespace()) && id.getPath().endsWith(".json"));
        int bytes = 0;
        for (var resource : resources.values()) {
            if (bytes >= 4194304 || points.size() >= 512) break;
            try (var in = resource.open()) {
                byte[] raw = in.readNBytes(262144);
                bytes += raw.length;
                var matcher = POINT.matcher(new String(raw,java.nio.charset.StandardCharsets.UTF_8));
                while (matcher.find() && points.size()<512)
                    points.add(new Point(Integer.parseInt(matcher.group(1)),Integer.parseInt(matcher.group(2))));
            } catch (Exception ignored) { /* optional ordering hint */ }
        }
        return points;
    }

    private static boolean matches(Holder<Structure> holder,String id) {
        return id.startsWith("#") ? holder.is(TagKey.create(Registries.STRUCTURE,Identifier.parse(id.substring(1))))
                : holder.is(Identifier.parse(id));
    }

    private static void grid(Set<Candidate> out,StructureSet set,RandomSpreadStructurePlacement placement,
                             long seed,int x,int z,int radius) {
        int stride = placement.spacing();
        for (int r=0; r<=radius && out.size()<16384; r++) {
            for (int i=-r; i<=r; i++) for (int j=-r; j<=r; j++) {
                if (Math.max(Math.abs(i),Math.abs(j)) != r) continue;
                var pos = placement.getPotentialStructureChunk(seed,(x>>4)+i*stride,(z>>4)+j*stride);
                if (Math.abs((long)pos.x()) < 1875000 && Math.abs((long)pos.z()) < 1875000)
                    out.add(new Candidate(set,pos));
            }
        }
    }

    private static double distance(ChunkPos pos,int x,int z) {
        return Math.hypot(pos.x()*16.0+8-x,pos.z()*16.0+8-z);
    }

    Locator.Result find(Locator.Query q) {
        var cached = cache.get(q);
        if (cached != null) return cached;
        var dim = Identifier.parse(q.dim());
        var level = server.getLevel(net.minecraft.resources.ResourceKey.create(Registries.DIMENSION,dim));
        if (level == null) return Locator.error("隔离服没有该维度");
        var state = level.getChunkSource().getGeneratorState();
        var biome = level.getChunkSource().getGenerator().getBiomeSource().createCachingResolver(state.randomState());
        long seed = state.getLevelSeed();
        long until = System.nanoTime()+18_000_000_000L;
        var priority = new LinkedHashSet<Candidate>();
        var nearby = new LinkedHashSet<Candidate>();
        for (var holder : state.possibleStructureSets()) {
            var set = holder.value();
            var targets = set.structures().stream().filter(e -> matches(e.structure(),q.id())).toList();
            if (targets.isEmpty()) continue;
            if (set.placement() instanceof RandomSpreadStructurePlacement p) {
                if (p.getClass()!=RandomSpreadStructurePlacement.class) {
                    for (var point : hints.computeIfAbsent(q.dim(),ignored -> points(dim))) {
                        var b = biome.getNoiseBiome(point.x>>2,16,point.z>>2);
                        if (targets.stream().anyMatch(e -> e.structure().value().biomes().contains(b)))
                            grid(priority,set,p,seed,point.x,point.z,1);
                    }
                }
                grid(nearby,set,p,seed,q.x(),q.z(),32);
            } else if (set.placement() instanceof ConcentricRingsStructurePlacement rings) {
                var positions = state.getRingPositionsFor(rings);
                if (positions!=null) for (var pos : positions) nearby.add(new Candidate(set,pos));
            } else {
                for (int i=-24;i<=24;i++) for (int j=-24;j<=24;j++)
                    nearby.add(new Candidate(set,new ChunkPos((q.x()>>4)+i,(q.z()>>4)+j)));
            }
        }
        if (priority.isEmpty() && nearby.isEmpty()) return Locator.error("该维度无此结构配置或隔离服缺少对应模组");
        nearby.stream().sorted(Comparator.comparingDouble(c -> distance(c.pos,q.x(),q.z()))).forEach(priority::add);
        int checked = 0;
        for (var c : priority) {
            if (checked>=4096 || System.nanoTime()>until) break;
            checked++;
            if (!c.set.placement().isStructureChunk(state,c.pos.x(),c.pos.z())) continue;
            var hit = generate(level,c,seed,q.id());
            if (hit!=null) {
                if (cache.size()>=256) cache.remove(cache.keySet().iterator().next());
                cache.put(q,hit);
                return hit;
            }
        }
        return Locator.error("已核验 "+checked+" 个候选，范围或时间内未命中。换个搜索中心再试");
    }

    // Match ChunkGenerator's weighted draw without replacement; other entries can win the same cell.
    private static Locator.Result generate(ServerLevel level,Candidate candidate,long seed,String id) {
        var pos = candidate.pos;
        var choices = new ArrayList<>(candidate.set.structures());
        var random = new WorldgenRandom(new LegacyRandomSource(0));
        random.setLargeFeatureSeed(seed,pos.x(),pos.z());
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var state = source.getGeneratorState().randomState();
        var sampler = state.createClimateSampler(SamplerContext.builder().enableCaches().build());
        int weight = choices.stream().mapToInt(StructureSet.StructureSelectionEntry::weight).sum();
        while (!choices.isEmpty()) {
            int pick = random.nextInt(weight), i = 0;
            while ((pick-=choices.get(i).weight())>=0) i++;
            var entry = choices.remove(i);
            weight -= entry.weight();
            var holder = entry.structure();
            var structure = holder.value();
            var start = structure.generate(holder,level.dimension(),level.registryAccess(),generator,
                    generator.getBiomeSource(),sampler,state,level.getStructureTemplateManager(),seed,pos,0,
                    level,structure.biomes()::contains);
            if (!start.isValid()) continue;
            if (!matches(holder,id)) return null;
            // The start box includes terrain blending margins. Use actual piece bounds as the map does.
            var b = start.getPieces().getFirst().getBoundingBox();
            int low = b.minY(), high = b.maxY();
            for (var piece : start.getPieces()) {
                low = Math.min(low,piece.getBoundingBox().minY());
                high = Math.max(high,piece.getBoundingBox().maxY());
            }
            b = start.getBoundingBox();
            return new Locator.Result(holder.unwrapKey().orElseThrow().identifier().toString(),
                    (b.minX()+b.maxX())>>1,low,high,(b.minZ()+b.maxZ())>>1,null);
        }
        return null;
    }
}
