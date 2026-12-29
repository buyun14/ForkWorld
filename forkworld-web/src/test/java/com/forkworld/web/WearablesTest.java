package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.engine.SnapshotInspector;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class WearablesTest {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(bytes);
    private final String id = new UUID(0, 7).toString();

    private void tag(int type, String key) throws IOException {
        out.writeByte(type);
        out.writeUTF(key);
    }
    private void end(int count) throws IOException {
        out.write(new byte[count]);
    }
    private void list(String key, int count) throws IOException {
        tag(9, key);
        out.writeByte(10);
        out.writeInt(count);
    }
    private void item(String name) throws IOException {
        tag(8, "id");
        out.writeUTF(name);
    }

    private byte[] player() throws IOException {
        bytes.reset();
        tag(10, "");
        tag(10, "equipment");
        tag(10, "offhand");
        item("minecraft:shield");
        end(2);
        tag(10, "neoforge:attachments");
        tag(10, "mod:private");
        item("secret");
        end(1);
        tag(10, "curios:inventory");
        list("Curios", 1);
        tag(10, "back");
        tag(10, "Stacks");
        list("stacks", 2);
        end(1);
        item("sophisticatedbackpacks:gold_backpack");
        tag(10, "components");
        tag(11, "sophisticatedcore:storage_uuid");
        out.writeInt(4);
        out.writeLong(0);
        out.writeLong(7);
        end(3);
        tag(10, "Cosmetics");
        list("stacks", 1);
        item("mod:wings");
        end(7);
        return bytes.toByteArray();
    }

    private byte[] storage(String content) throws IOException {
        bytes.reset();
        tag(10, "");
        tag(10, "data");
        tag(10, "backpackContents");
        tag(10, "unrelated");
        tag(10, "inventory");
        list("stacks", 1);
        item("secret");
        end(3);
        tag(10, id);
        tag(10, "inventory");
        list("stacks", 2);
        end(1);
        item(content);
        end(2);
        tag(10, "upgrades");
        list("stacks", 1);
        item("mod:upgrade");
        end(6);
        return bytes.toByteArray();
    }

    @Test void samePlayerDifferentContentsAndDeletion(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectories(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        Path path = Files.createDirectories(world.resolve("dimensions/minecraft/overworld/data/sophisticatedbackpacks"))
                .resolve("backpack_storage.dat");
        var data = player();
        var parsed = PlayerPreview.parse(data);
        assertTrue(parsed.get("equipment").toString().contains("minecraft:shield"));
        assertTrue(parsed.get("curios").toString().contains("back:cosmetic"));
        assertTrue(parsed.get("curios").toString().contains(id));
        assertFalse(parsed.toString().contains("secret"));
        try (var repo = ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            var reader = new SnapshotInspector(repo.dbPath());
            var opts = BackupOptions.defaults("main", "test");
            Files.write(path, storage("mod:ore"));
            repo.backup(world, opts, DirtyHint.empty(), EnvironmentManifest.unknown());
            repo.backup(world, opts, DirtyHint.empty(), EnvironmentManifest.unknown());
            Files.write(path, storage("mod:diamond"));
            repo.backup(world, opts, DirtyHint.empty(), EnvironmentManifest.unknown());
            Files.delete(path);
            repo.backup(world, opts, DirtyHint.empty(), EnvironmentManifest.unknown());
            String previous = PlayerPreview.profile(data, reader, 2).toString();
            assertTrue(previous.contains("mod:ore"));
            assertTrue(previous.contains("mod:upgrade"));
            assertFalse(previous.contains("secret"));
            assertTrue(PlayerPreview.profile(data, reader, 3).toString().contains("mod:diamond"));
            assertNull(reader.backpackStorage(4));
        }
    }
}
