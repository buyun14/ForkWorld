package com.forkworld.web;

import java.util.*;
import org.slf4j.LoggerFactory;

/** One writer per panel. Polling never takes the repository lock. */
public final class WebTasks {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(WebTasks.class);
    record Task(String id, String action, String status, String phase, long started,
                long ended, Object result, String error) {}
    public interface Work { Object run() throws Exception; }

    private final Map<String, Task> history = new LinkedHashMap<>();
    private String active;

    synchronized boolean running() { return active != null; }
    private String analysisId;
    private Object analysis;

    synchronized List<Task> list() {
        return new ArrayList<>(history.values()).reversed();
    }

    synchronized Task task(String id) {
        Task task = history.get(id);
        if (task == null) throw new IllegalArgumentException("Task not found");
        return task;
    }

    synchronized Object analysis(String id) {
        if (!id.equals(analysisId)) throw new IllegalArgumentException("Analysis no longer cached");
        return analysis;
    }

    /** Commands must not occupy the backup worker while waiting for the safety snapshot. */
    public void submitHotCommand(Work work) {
        start("hot", null, "", false, work);
    }

    /** Submit a named background task (e.g. "assets") visible in the Web Task Center. */
    public void submitAction(String action, Work work) {
        start(action, null, "", false, work);
    }

    synchronized Task start(String action, WebServerBridge bridge, String message, boolean full, Work work) {
        if (active != null) throw new IllegalStateException("Another task is running");
        String id = UUID.randomUUID().toString();
        Task accepted = new Task(id, action, "running", action, System.currentTimeMillis(), 0, null, null);
        active = id;
        history.put(id, accepted);
        try {
            if ("backup".equals(action)) {
                var future = bridge.triggerBackup(message, full, phase -> phase(id, phase));
                future.whenComplete((snapshot, error) -> finish(id,
                        error == null ? Map.of("snapshotId", snapshot) : null, error));
            } else {
                Thread.startVirtualThread(() -> {
                    try {
                        finish(id, work.run(), null);
                    } catch (Throwable failure) {
                        finish(id, null, failure);
                    }
                });
            }
        } catch (RuntimeException e) {
            history.remove(id);
            active = null;
            throw e;
        }
        LOG.info("Web task {} {} accepted", id, action);
        return history.get(id);
    }

    private synchronized void phase(String id, String phase) {
        Task t = history.get(id);
        if (id.equals(active)) history.put(id, new Task(id, t.action, "running", phase, t.started, 0, null, null));
    }

    private synchronized void finish(String id, Object result, Throwable error) {
        Task t = history.get(id);
        if (result instanceof com.forkworld.core.engine.ForkWorldRepository.Atlas report) {
            analysisId = id;
            analysis = report;
            result = Map.of("from",report.from(),"to",report.to(),"dimension",report.dimension(),"changes",report.rows().size());
        }
        String reason = error == null ? null : Objects.toString(error.getMessage(), error.getClass().getSimpleName());
        Task done = new Task(id,t.action,error == null ? "success" : "failed",t.phase,t.started,
                System.currentTimeMillis(),result,reason);
        history.put(id,done);
        active = null;
        LOG.info("Web task {}", done);
    }
}
