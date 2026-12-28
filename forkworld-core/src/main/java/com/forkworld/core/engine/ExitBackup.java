package com.forkworld.core.engine;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Server thread only. An exit event may arrive before PlayerList removes the player. */
public final class ExitBackup {
    private final Set<UUID> departures = new HashSet<>();
    private volatile boolean check;

    public void left(UUID id) {
        // Retain a bounded set even if the administrator disables every automatic backup.
        if (departures.size() >= 256) departures.remove(departures.iterator().next());
        departures.add(id);
        check = true;
    }

    public boolean pending() { return check; }

    public boolean ready(boolean empty, boolean busy) {
        if (!check) return false;
        if (!empty) check = false;
        return empty && !busy;
    }

    public void consumed() { check = false; }
    public Set<UUID> takeDepartures() {
        var copy = Set.copyOf(departures);
        departures.clear();
        return copy;
    }
}
