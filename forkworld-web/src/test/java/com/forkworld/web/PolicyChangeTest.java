package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupPolicy;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class PolicyChangeTest {
    private final BackupPolicy initial = new BackupPolicy(true,30,true,true,true,8,true,24,12,7,4);
    private final BackupPolicy updated = new BackupPolicy(true,45,true,false,true,5,true,30,12,7,4);
    private final String change = new Gson().toJson(Map.of("expected",initial,"next",updated));

    @Test void rejectMalformedPolicies() {
        assertEquals(updated,PolicyChange.parse(change).next());
        for (String changed : new String[]{"{}",change.replace("45","0"),change.replace("45","4.5"),
                change.replace("true","1"),change.replace("weekly","other"),change.replace("45","1800")})
            assertThrows(IllegalArgumentException.class,()->PolicyChange.parse(changed));
    }

    @Test void authenticatedPolicyChange(@TempDir Path tmp) throws Exception {
        var current = new AtomicReference<>(initial);
        var bridge = (WebServerBridge)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{WebServerBridge.class},(proxy,method,args)->switch(method.getName()) {
                    case "backupPolicy" -> current.get();
                    case "maintenanceState" -> "idle";
                    case "branchCap" -> 0;
                    case "updateBackupPolicy" -> {
                        if (!current.get().equals(args[0])) throw new IllegalArgumentException("stale");
                        current.set((BackupPolicy)args[1]);
                        yield current.get();
                    }
                    default -> throw new AssertionError(method);
                });
        try (var repo = ForkWorldRepository.open(tmp.resolve("repo.db"));
             var web = new ForkWorldWebServer(repo,bridge,tmp,"127.0.0.1",0,"test");
             var client = HttpClient.newHttpClient()) {
            web.start();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+web.actualPort()+"/api/backup-policy"));
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(req.build(),handler).statusCode());
            req.header("Authorization","Bearer test");
            assertEquals(200, client.send(req.build(),handler).statusCode());
            req.POST(HttpRequest.BodyPublishers.ofString(change));
            assertEquals(400, client.send(req.build(),handler).statusCode());
            assertEquals(initial,current.get());
            req.header("X-ForkWorld-Policy","1");
            assertEquals(200, client.send(req.build(),handler).statusCode());
            assertEquals(updated,current.get());
            assertEquals(400, client.send(req.build(),handler).statusCode());
            assertTrue(repo.listSnapshots("main",10).isEmpty());
        }
    }
}
