package com.forkworld.neoforge.locate;

import com.google.gson.Gson;
import java.net.*;
import java.nio.channels.*;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

/** Local transport. Only one request may be outstanding, with no submission queue. */
public final class Locator {
    public record Query(String dim,String id,int x,int z) {}
    public record Result(String id,int x,int y1,int y2,int z,String error) {}
    private static final Gson JSON = new Gson();
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static final Path SOCKET = Path.of("/run/forkworld-locator/query.sock");
    public static final boolean ENABLED = Files.isRegularFile(Path.of("forkworld/locator.enabled"));
    static Result error(String message) { return new Result("",0,0,0,0,message); }

    public static CompletableFuture<Result> submit(Query q) {
        var future = new CompletableFuture<Result>();
        if (!ENABLED || Math.abs((long)q.x)>=30000000 || Math.abs((long)q.z)>=30000000
                || !q.id.matches("#?[a-z0-9_.-]+:[a-z0-9_./-]+") || q.id.length()>256
                || !q.dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || q.dim.length()>256)
            return CompletableFuture.completedFuture(error("未启用独立定位或参数无效"));
        if (!BUSY.compareAndSet(false,true)) return CompletableFuture.completedFuture(error("另一个定位正在执行，请稍后再试"));
        Thread.startVirtualThread(() -> {
            try (var socket = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                var timer = Thread.startVirtualThread(() -> {
                    try { Thread.sleep(26000); socket.close(); } catch (Exception ignored) {}
                });
                try {
                    socket.connect(UnixDomainSocketAddress.of(SOCKET));
                    new DataOutputStream(Channels.newOutputStream(socket)).writeUTF(JSON.toJson(q));
                    future.complete(JSON.fromJson(new DataInputStream(Channels.newInputStream(socket)).readUTF(),Result.class));
                } finally { timer.interrupt(); }
            } catch (Exception e) {
                future.complete(error("隔离定位进程尚未就绪或超时，未在本服执行搜索"));
            } finally { BUSY.set(false); }
        });
        return future;
    }

    public static void startWorker(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        var search = new StructureSearch(server);
        Thread.ofPlatform().daemon().name("forkworld-locator").start(() -> {
            try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                Files.deleteIfExists(SOCKET);
                listener.bind(UnixDomainSocketAddress.of(SOCKET),1);
                while (server.isRunning()) {
                    try (var client = listener.accept()) {
                        var input = new DataInputStream(Channels.newInputStream(client));
                        var q = JSON.fromJson(input.readUTF(),Query.class);
                        var answer = server.submit(() -> search.find(q));
                        Result result;
                        try { result = answer.get(23,TimeUnit.SECONDS); }
                        catch (TimeoutException e) { throw new IOException("Worker timed out",e); }
                        catch (ExecutionException e) {
                            e.printStackTrace();
                            result = error("该结构无法在当前隔离环境生成");
                        }
                        new DataOutputStream(Channels.newOutputStream(client)).writeUTF(JSON.toJson(result));
                    } catch (EOFException | java.nio.channels.ClosedChannelException ignored) {}
                }
            } catch (Exception e) {
                e.printStackTrace();
                server.halt(false);
            }
        });
    }
}
