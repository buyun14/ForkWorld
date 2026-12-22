package com.forkworld.neoforge.backup;

import com.forkworld.core.model.EnvironmentManifest;
import net.minecraft.SharedConstants;
import net.neoforged.fml.ModList;
import net.neoforged.neoforgespi.language.IModInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collects the active Minecraft version, NeoForge version, and loaded mod versions
 * to store an EnvironmentManifest fingerprint alongside every snapshot.
 */
public final class ModEnvironmentCollector {
    private ModEnvironmentCollector() {
    }

    public static EnvironmentManifest collect() {
        String mcVersion;
        try {
            mcVersion = SharedConstants.getCurrentVersion().name();
        } catch (Throwable t) {
            mcVersion = "26.3";
        }

        String loaderVersion = "unknown";
        Map<String, String> mods = new LinkedHashMap<>();
        try {
            List<IModInfo> modInfos = ModList.get().getMods();
            for (IModInfo info : modInfos) {
                String id = info.getModId();
                String ver = info.getVersion().toString();
                if ("neoforge".equals(id)) {
                    loaderVersion = ver;
                }
                mods.put(id, ver);
            }
        } catch (Throwable t) {
            // Fallback gracefully if called outside FML init
        }

        return new EnvironmentManifest(mcVersion, "neoforge", loaderVersion, mods);
    }
}
