package com.forkworld.core.engine;

import com.forkworld.core.engine.ForkWorldRepository.Zone;
import com.forkworld.core.model.RestoreResult;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Repository-scoped policies. Only event ingestion runs on the tick thread. */
public final class AtlasPolicies {
    public record Rule(long id, String dimension, String name, Zone zone, long baseline,
                       int days, long nextRun, String lastResult) {}
    public record Position(String dimension, int x, int z) {}
    public record Activity(long placed, long broken, long last) {
        Activity plus(Activity other) {
            return new Activity(placed + other.placed, broken + other.broken, Math.max(last, other.last));
        }
    }

    private final ForkWorldRepository repo;
    private final Connection sql;
    private final Map<Position,Activity> pending = new ConcurrentHashMap<>();
    private final Map<Position,Activity> recorded = new ConcurrentHashMap<>();

    AtlasPolicies(ForkWorldRepository repo, Connection sql) throws IOException {
        this.repo = repo;
        this.sql = sql;
        try (Statement s = sql.createStatement()) {
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS atlas_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, dimension TEXT NOT NULL, name TEXT NOT NULL,
                    mode TEXT NOT NULL, x1 INTEGER, z1 INTEGER, x2 INTEGER, z2 INTEGER,
                    baseline INTEGER, days INTEGER, next_run INTEGER, result TEXT NOT NULL DEFAULT '')
                """);
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS atlas_activity (
                    dimension TEXT, x INTEGER, z INTEGER, placed INTEGER, broken INTEGER, last INTEGER,
                    PRIMARY KEY(dimension,x,z)) WITHOUT ROWID
                """);
            try (var rs = s.executeQuery("SELECT * FROM atlas_activity")) {
                while (rs.next()) recorded.put(new Position(rs.getString(1),rs.getInt(2),rs.getInt(3)),
                        new Activity(rs.getLong(4),rs.getLong(5),rs.getLong(6)));
            }
        } catch (SQLException e) { throw new IOException(e); }
    }

    public void mark(String dimension, int x, int z, boolean place) {
        Position key = new Position(dimension,x,z);
        Activity value = recorded.merge(key, new Activity(place?1:0,place?0:1,System.currentTimeMillis()), Activity::plus);
        pending.merge(key,value,(a,b) -> a.placed+a.broken > b.placed+b.broken ? a : b);
    }

    public boolean dirty() { return !pending.isEmpty(); }

    public void flush() throws IOException {
        synchronized (repo) {
            if (!dirty()) return;
            var batch = new HashMap<>(pending);
            try (var ps = sql.prepareStatement("INSERT OR REPLACE INTO atlas_activity VALUES(?,?,?,?,?,?)")) {
                for (var entry : batch.entrySet()) {
                    Position p = entry.getKey();
                    Activity a = entry.getValue();
                    ps.setString(1,p.dimension); ps.setInt(2,p.x); ps.setInt(3,p.z);
                    ps.setLong(4,a.placed); ps.setLong(5,a.broken); ps.setLong(6,a.last);
                    ps.addBatch();
                }
                ps.executeBatch();
                batch.forEach(pending::remove);
            } catch (SQLException e) { throw new IOException(e); }
        }
    }

    public boolean built(String dim,int x,int z) {
        return recorded.containsKey(new Position(dim,x,z));
    }

    public List<long[]> activity(String dim) {
        List<long[]> out = new ArrayList<>();
        recorded.forEach((p,a) -> {
            if (p.dimension.equals(dim)) out.add(new long[]{p.x,p.z,a.placed,a.broken,a.last});
        });
        return out;
    }

    public List<Rule> rules(String dim) throws IOException {
        synchronized (repo) {
            List<Rule> out = new ArrayList<>();
            try (var s = sql.createStatement(); var rs = s.executeQuery("SELECT * FROM atlas_rules ORDER BY id")) {
                while (rs.next()) {
                    String d = rs.getString("dimension");
                    if (dim != null && !dim.equals(d)) continue;
                    Zone zone = new Zone(rs.getInt("x1"),rs.getInt("z1"),rs.getInt("x2"),rs.getInt("z2"),rs.getString("mode"));
                    out.add(new Rule(rs.getLong("id"),d,rs.getString("name"),zone,rs.getLong("baseline"),
                            rs.getInt("days"),rs.getLong("next_run"),rs.getString("result")));
                }
                return out;
            } catch (SQLException e) { throw new IOException(e); }
        }
    }

    public void add(String dim,String name,Zone z,long baseline,int days) throws IOException {
        synchronized (repo) {
            if (dim==null || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || dim.contains("..")
                    || name==null || name.isBlank() || name.length()>64 || z==null
                    || !Set.of("protect","trim").contains(z.mode()) || z.x1()>z.x2() || z.z1()>z.z2()
                    || z.x1() < -2000000 || z.z1() < -2000000 || z.x2()>2000000 || z.z2()>2000000
                    || days<0 || days>3650 || (days>0 && !z.mode().equals("trim")) || rules(dim).size()>=512)
                throw new IllegalArgumentException("Invalid Atlas rule or limit reached");
            if (days>0) repo.resolveSnapshotInfo(Long.toString(baseline));
            try (var ps=sql.prepareStatement("""
                    INSERT INTO atlas_rules(dimension,name,mode,x1,z1,x2,z2,baseline,days,next_run)
                    VALUES(?,?,?,?,?,?,?,?,?,?)
                    """)) {
                ps.setString(1,dim); ps.setString(2,name.strip()); ps.setString(3,z.mode());
                ps.setInt(4,z.x1()); ps.setInt(5,z.z1()); ps.setInt(6,z.x2()); ps.setInt(7,z.z2());
                ps.setLong(8,days>0?baseline:0); ps.setInt(9,days);
                ps.setLong(10,days>0?System.currentTimeMillis()+days*86400000L:0);
                ps.executeUpdate();
            } catch (SQLException e) { throw new IOException(e); }
        }
    }

    public void delete(long id) throws IOException {
        synchronized (repo) {
            try (var ps=sql.prepareStatement("DELETE FROM atlas_rules WHERE id=?")) {
                ps.setLong(1,id);
                if (ps.executeUpdate()!=1) throw new IOException("Unknown rule");
            } catch (SQLException e) { throw new IOException(e); }
        }
    }

    public List<Zone> protections(String dim) throws IOException {
        return rules(dim).stream().map(Rule::zone).filter(z -> z.mode().equals("protect")).toList();
    }

    public void checkHot(String dim,int x1,int z1,int x2,int z2) throws IOException {
        for (Zone z:protections(dim)) {
            if (x1<=z.x2() && x2>=z.x1() && z1<=z.z2() && z2>=z.z1())
                throw new IOException("Atlas 保护区内禁止热操作");
        }
    }

    public RestoreResult export(String dim,long from,long to,Path target) throws IOException {
        synchronized (repo) {
            var zones=rules(dim).stream().map(Rule::zone).toList();
            return copy(dim,from,to,zones,target);
        }
    }

    private RestoreResult copy(String dim,long from,long to,List<Zone> zones,Path target) throws IOException {
        String a=Long.toString(from), b=Long.toString(to);
        var base=repo.resolveSnapshotInfo(a);
        var head=repo.resolveSnapshotInfo(b);
        if (!base.branch().equals(head.branch())) throw new IOException("Choose snapshots on one branch");
        return repo.exportPlan(a,b,new ForkWorldRepository.Plan(base.uuid(),head.uuid(),dim,zones),target);
    }

    /** Run at most one due job after each scheduled backup. Never write into the live world. */
    public void runDue(long now,long head,Path exports) throws IOException {
        synchronized (repo) {
            for (Rule rule:rules(null)) {
                if (rule.days==0 || rule.nextRun>now) continue;
                String result;
                try {
                    Path target=exports.resolve("atlas-"+rule.id+"-"+head+"-"+now);
                    java.nio.file.Files.createDirectories(exports);
                    copy(rule.dimension,rule.baseline,head,List.of(rule.zone),target);
                    result=target.getFileName().toString();
                } catch (IOException | RuntimeException e) {
                    result="Skipped: "+e.getMessage();
                }
                try (var ps=sql.prepareStatement("UPDATE atlas_rules SET result=?, next_run=? WHERE id=?")) {
                    ps.setString(1,result); ps.setLong(2,now+rule.days*86400000L); ps.setLong(3,rule.id);
                    ps.executeUpdate();
                } catch (SQLException e) { throw new IOException(e); }
                return;
            }
        }
    }
}
