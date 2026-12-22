package com.forkworld.core.render;

import java.util.HashMap;
import java.util.Map;

/**
 * Curated RGB palette for vanilla Minecraft blocks plus deterministic harmonious
 * color generation for modded blocks (mekanism:*, theabyss:*, unbound:*, etc.).
 */
public final class BlockColorPalette {
    private static final Map<String, Integer> COLORS = new HashMap<>(256);

    static {
        // Terrain & nature
        put("minecraft:grass_block", 0x6AA84F);
        put("minecraft:short_grass", 0x73B252);
        put("minecraft:tall_grass", 0x6CA84E);
        put("minecraft:fern", 0x5B9443);
        put("minecraft:dirt", 0x8B6342);
        put("minecraft:coarse_dirt", 0x7C5638);
        put("minecraft:rooted_dirt", 0x845D41);
        put("minecraft:podzol", 0x6B4B2E);
        put("minecraft:mycelium", 0x786274);
        put("minecraft:farmland", 0x6E492B);
        put("minecraft:dirt_path", 0xA68A56);
        put("minecraft:mud", 0x3D3A3E);
        put("minecraft:moss_block", 0x59732F);
        put("minecraft:moss_carpet", 0x59732F);

        // Sand & desert
        put("minecraft:sand", 0xE2D59B);
        put("minecraft:sandstone", 0xD7CA8E);
        put("minecraft:red_sand", 0xBF6726);
        put("minecraft:red_sandstone", 0xB85F22);
        put("minecraft:gravel", 0x85817E);
        put("minecraft:clay", 0x9FA5B1);

        // Water & ice & snow
        put("minecraft:water", 0x2F6FD1);
        put("minecraft:lava", 0xE85C1A);
        put("minecraft:snow", 0xF0F4F8);
        put("minecraft:snow_block", 0xEFF3F7);
        put("minecraft:powder_snow", 0xF4F7FA);
        put("minecraft:ice", 0x91B8F6);
        put("minecraft:packed_ice", 0x85ADF0);
        put("minecraft:blue_ice", 0x73A4F5);

        // Stone & caves
        put("minecraft:stone", 0x7F7F7F);
        put("minecraft:cobblestone", 0x767676);
        put("minecraft:mossy_cobblestone", 0x6B7963);
        put("minecraft:stone_bricks", 0x7A7A7A);
        put("minecraft:smooth_stone", 0x9E9E9E);
        put("minecraft:andesite", 0x888888);
        put("minecraft:diorite", 0xC4C4C4);
        put("minecraft:granite", 0x9A6B57);
        put("minecraft:tuff", 0x6D6E68);
        put("minecraft:deepslate", 0x4E4E54);
        put("minecraft:cobbled_deepslate", 0x49494F);
        put("minecraft:bedrock", 0x3A3A3A);
        put("minecraft:obsidian", 0x21182F);
        put("minecraft:calcite", 0xDFE0DC);
        put("minecraft:dripstone_block", 0x897361);

        // Foliage & wood
        put("minecraft:oak_leaves", 0x3E7D28);
        put("minecraft:birch_leaves", 0x66963E);
        put("minecraft:spruce_leaves", 0x355E3B);
        put("minecraft:jungle_leaves", 0x388424);
        put("minecraft:acacia_leaves", 0x5B8A2A);
        put("minecraft:dark_oak_leaves", 0x2F5E1F);
        put("minecraft:mangrove_leaves", 0x4E7D2E);
        put("minecraft:cherry_leaves", 0xE6A4C4);
        put("minecraft:azalea_leaves", 0x4E7A2A);
        put("minecraft:oak_log", 0x735634);
        put("minecraft:oak_planks", 0xA88652);
        put("minecraft:spruce_log", 0x3D2816);
        put("minecraft:spruce_planks", 0x755733);
        put("minecraft:birch_log", 0xDCDAD1);
        put("minecraft:birch_planks", 0xC6B57C);
        put("minecraft:dark_oak_log", 0x3D2B1B);
        put("minecraft:dark_oak_planks", 0x4B321A);
        put("minecraft:cherry_planks", 0xE3B4AF);
        put("minecraft:cactus", 0x4D7A2D);
        put("minecraft:sugar_cane", 0x89B85B);
        put("minecraft:bamboo", 0x6B9A3A);
        put("minecraft:lily_pad", 0x2E6E2E);

        // Nether
        put("minecraft:netherrack", 0x703434);
        put("minecraft:nether_bricks", 0x351B20);
        put("minecraft:soul_sand", 0x543F33);
        put("minecraft:soul_soil", 0x4C392E);
        put("minecraft:basalt", 0x4C4D52);
        put("minecraft:smooth_basalt", 0x46474C);
        put("minecraft:blackstone", 0x2B252C);
        put("minecraft:magma_block", 0xB84E24);
        put("minecraft:glowstone", 0xE5C470);
        put("minecraft:crimson_nylium", 0x852527);
        put("minecraft:warped_nylium", 0x2E746C);
        put("minecraft:crimson_wart_block", 0x78181A);
        put("minecraft:warped_wart_block", 0x16786D);
        put("minecraft:shroomlight", 0xF09B4B);
        put("minecraft:quartz_block", 0xEDE8E0);

        // End
        put("minecraft:end_stone", 0xDBDF9C);
        put("minecraft:end_stone_bricks", 0xD6DA98);
        put("minecraft:purpur_block", 0xAA7EAA);
        put("minecraft:chorus_plant", 0x5E385E);
        put("minecraft:chorus_flower", 0x8E5C8E);

        // Common building / terracotta / utility
        put("minecraft:terracotta", 0x985D43);
        put("minecraft:white_terracotta", 0xD1B2A1);
        put("minecraft:orange_terracotta", 0xA15325);
        put("minecraft:yellow_terracotta", 0xBA8523);
        put("minecraft:red_terracotta", 0x8E3C2E);
        put("minecraft:brown_terracotta", 0x4D3224);
        put("minecraft:glass", 0xC6E6F2);
        put("minecraft:iron_block", 0xDCDCDC);
        put("minecraft:gold_block", 0xF5D23D);
        put("minecraft:diamond_block", 0x5DE2DC);
        put("minecraft:emerald_block", 0x35C968);
        put("minecraft:copper_block", 0xC06B4F);
        put("minecraft:coal_block", 0x1D1D21);
        put("minecraft:bricks", 0x9A5948);
        put("minecraft:chest", 0xB8873D);
        put("minecraft:torch", 0xFFD966);
    }

    private BlockColorPalette() {
    }

    private static void put(String id, int rgb) {
        COLORS.put(id, rgb);
    }

    public static boolean isAir(String blockId) {
        return blockId == null
                || blockId.equals("minecraft:air")
                || blockId.equals("minecraft:cave_air")
                || blockId.equals("minecraft:void_air");
    }

    public static int colorOf(String blockId) {
        if (isAir(blockId)) {
            return 0x181C24;
        }
        Integer exact = COLORS.get(blockId);
        if (exact != null) {
            return exact;
        }
        // Heuristic fallback by keyword so variants and modded blocks look intuitive
        String lower = blockId.toLowerCase();
        if (lower.contains("water") || lower.contains("river") || lower.contains("ocean")) return 0x3474D4;
        if (lower.contains("lava") || lower.contains("magma")) return 0xE65C1A;
        if (lower.contains("leaf") || lower.contains("leaves") || lower.contains("foliage")) return 0x437A30;
        if (lower.contains("grass") || lower.contains("moss") || lower.contains("turf")) return 0x67A14D;
        if (lower.contains("snow") || lower.contains("frost")) return 0xECF1F6;
        if (lower.contains("ice")) return 0x8CB5F5;
        if (lower.contains("sand")) return 0xDDD094;
        if (lower.contains("plank") || lower.contains("wood") || lower.contains("log")) return 0x8E6B45;
        if (lower.contains("brick") || lower.contains("terracotta")) return 0x9A5C48;
        if (lower.contains("moon") || lower.contains("regolith")) return 0xA8AAB2;
        if (lower.contains("stone") || lower.contains("slate") || lower.contains("rock") || lower.contains("ore")) {
            return 0x767980;
        }
        if (lower.contains("glass")) return 0xB8DCEB;

        // Deterministic pleasant HSL-ish hash for unknown modded blocks
        int h = blockId.hashCode();
        int r = 80 + ((h >>> 16) & 0x7F);
        int g = 80 + ((h >>> 8) & 0x7F);
        int b = 80 + (h & 0x7F);
        return (r << 16) | (g << 8) | b;
    }

    public static int shade(int rgb, float factor) {
        int r = clamp((int) (((rgb >>> 16) & 0xFF) * factor));
        int g = clamp((int) (((rgb >>> 8) & 0xFF) * factor));
        int b = clamp((int) ((rgb & 0xFF) * factor));
        return (r << 16) | (g << 8) | b;
    }

    public static int blend(int rgbA, int rgbB, float alphaB) {
        float a = Math.max(0f, Math.min(1f, alphaB));
        float inv = 1f - a;
        int r = clamp((int) (((rgbA >>> 16) & 0xFF) * inv + ((rgbB >>> 16) & 0xFF) * a));
        int g = clamp((int) (((rgbA >>> 8) & 0xFF) * inv + ((rgbB >>> 8) & 0xFF) * a));
        int b = clamp((int) ((rgbA & 0xFF) * inv + (rgbB & 0xFF) * a));
        return (r << 16) | (g << 8) | b;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (Math.min(v, 255));
    }
}
