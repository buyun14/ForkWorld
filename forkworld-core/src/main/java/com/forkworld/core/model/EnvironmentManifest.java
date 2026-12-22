package com.forkworld.core.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runtime environment fingerprint captured with each snapshot (Minecraft version,
 * loader version, loaded mod list & versions) to detect registry mismatch risks on restore.
 */
public record EnvironmentManifest(
        String minecraftVersion,
        String loaderName,
        String loaderVersion,
        Map<String, String> mods
) {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public EnvironmentManifest {
        minecraftVersion = minecraftVersion == null ? "unknown" : minecraftVersion;
        loaderName = loaderName == null ? "unknown" : loaderName;
        loaderVersion = loaderVersion == null ? "unknown" : loaderVersion;
        mods = mods == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(mods));
    }

    public static EnvironmentManifest unknown() {
        return new EnvironmentManifest("unknown", "cli", "unknown", Collections.emptyMap());
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    public static EnvironmentManifest fromJson(String json) {
        if (json == null || json.isBlank() || json.equals("{}")) {
            return unknown();
        }
        EnvironmentManifest parsed = GSON.fromJson(json, EnvironmentManifest.class);
        return parsed == null ? unknown() : parsed;
    }

    public EnvironmentDiff diffAgainst(EnvironmentManifest current) {
        if (current == null || current.mods().isEmpty() && this.mods.isEmpty()
                && "unknown".equals(this.minecraftVersion) && "unknown".equals(current.minecraftVersion)) {
            return EnvironmentDiff.empty();
        }
        List<String> missingMods = new ArrayList<>();
        List<String> addedMods = new ArrayList<>();
        List<String> changedVersions = new ArrayList<>();

        for (Map.Entry<String, String> e : this.mods.entrySet()) {
            String id = e.getKey();
            String snapVer = e.getValue();
            if (!current.mods.containsKey(id)) {
                missingMods.add(id + "@" + snapVer);
            } else if (!Objects.equals(snapVer, current.mods.get(id))) {
                changedVersions.add(id + ": " + snapVer + " -> " + current.mods.get(id));
            }
        }
        for (Map.Entry<String, String> e : current.mods.entrySet()) {
            if (!this.mods.containsKey(e.getKey())) {
                addedMods.add(e.getKey() + "@" + e.getValue());
            }
        }
        boolean mcChanged = !Objects.equals(this.minecraftVersion, current.minecraftVersion);
        boolean loaderChanged = !Objects.equals(this.loaderName, current.loaderName)
                || !Objects.equals(this.loaderVersion, current.loaderVersion);
        return new EnvironmentDiff(
                mcChanged ? this.minecraftVersion + " -> " + current.minecraftVersion : null,
                loaderChanged ? this.loaderName + " " + this.loaderVersion + " -> " + current.loaderName + " " + current.loaderVersion : null,
                missingMods,
                addedMods,
                changedVersions
        );
    }

    public record EnvironmentDiff(
            String minecraftChange,
            String loaderChange,
            List<String> missingMods,
            List<String> addedMods,
            List<String> changedVersions
    ) {
        public static EnvironmentDiff empty() {
            return new EnvironmentDiff(null, null, List.of(), List.of(), List.of());
        }

        public boolean hasDifferences() {
            return minecraftChange != null
                    || loaderChange != null
                    || !missingMods.isEmpty()
                    || !addedMods.isEmpty()
                    || !changedVersions.isEmpty();
        }
    }
}
