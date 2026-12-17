package com.caseware.updates.fanout;

import com.caseware.updates.fanout.WorkModel.CompletionResult;
import com.caseware.updates.fanout.WorkModel.EnqueueResult;
import com.caseware.updates.fanout.WorkModel.Lease;
import com.caseware.updates.fanout.WorkModel.Priority;
import com.caseware.updates.fanout.WorkModel.Status;
import com.caseware.updates.fanout.WorkModel.WorkItem;
import com.caseware.updates.fanout.WorkModel.WorkKey;
import com.caseware.updates.fanout.WorkModel.WorkRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Executable reference adapter of the {@link WorkStore} contract on plain SQL. It uses only
 * optimistic compare-and-set ({@code UPDATE ... WHERE row_version = ?}) and short transactions, which
 * map one-to-one onto DynamoDB {@code ConditionExpression} and {@code TransactWriteItems}:
 *
 * <pre>
 *   claim     = Transact[ Update permit  IF holder absent OR expires_at <= :now,
 *                         Update item    IF row_version = :seen ]
 *   complete  = Transact[ Update item    IF lease_owner = :me AND fencing_token = :token,
 *                         Update permit  IF holder = :key AND fencing_token = :token ]
 * </pre>
 *
 * Every public method opens its own connection, so separate instances behave like separate worker
 * processes and a new instance over the same database behaves like a restarted worker.
 */
public final class JdbcWorkStore implements WorkStore {

    /** Supplies a new connection per operation (a pool in production). */
    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    private static final int CONTENTION_RETRIES = 20;
    private static final String COLUMNS = "firm_id, engagement_id, status, requested_gen, completed_gen, "
            + "priority, fairness_rank, attempts, next_attempt_at, lease_owner, lease_expires_at, "
            + "fencing_token, last_error, row_version";

    private final ConnectionFactory connections;
    private final long permitQuarantineMillis;

    public JdbcWorkStore(ConnectionFactory connections, int downstreamPermits) {
        this(connections, downstreamPermits, Duration.ZERO);
    }

    /** @param permitQuarantine see {@link InMemoryWorkStore#InMemoryWorkStore(int, Duration)} */
    public JdbcWorkStore(ConnectionFactory connections, int downstreamPermits, Duration permitQuarantine) {
        this.connections = connections;
        this.permitQuarantineMillis = permitQuarantine.toMillis();
        initSchema(downstreamPermits);
    }

    private void initSchema(int permits) {
        try (Connection c = connections.open(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS work_item ("
                    + "firm_id VARCHAR(64) NOT NULL, engagement_id VARCHAR(64) NOT NULL, "
                    + "status VARCHAR(16) NOT NULL, requested_gen BIGINT NOT NULL, completed_gen BIGINT NOT NULL, "
                    + "priority INT NOT NULL, fairness_rank BIGINT NOT NULL, attempts INT NOT NULL, "
                    + "next_attempt_at BIGINT NOT NULL, lease_owner VARCHAR(128), lease_expires_at BIGINT, "
                    + "fencing_token BIGINT NOT NULL, last_error VARCHAR(2000), row_version BIGINT NOT NULL, "
                    + "PRIMARY KEY (firm_id, engagement_id))");
            s.execute("CREATE INDEX IF NOT EXISTS work_item_due ON work_item(status, priority, fairness_rank)");
            s.execute("CREATE TABLE IF NOT EXISTS downstream_permit (slot INT PRIMARY KEY, "
                    + "holder VARCHAR(200), fencing_token BIGINT NOT NULL, expires_at BIGINT NOT NULL, "
                    + "row_version BIGINT NOT NULL)");
            // Insert-if-absent: a restarting worker must never reset permits held by live leases.
            for (int i = 0; i < permits; i++) {
                s.execute("INSERT INTO downstream_permit (slot, holder, fencing_token, expires_at, row_version) "
                        + "SELECT " + i + ", NULL, 0, 0, 0 WHERE NOT EXISTS "
                        + "(SELECT 1 FROM downstream_permit WHERE slot = " + i + ")");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("schema init failed", e);
        }
    }

    @Override
    public EnqueueResult enqueue(WorkRequest r, Instant now) {
        for (int i = 0; i < CONTENTION_RETRIES; i++) {
            try (Connection c = connections.open()) {
                Optional<Row> existing = select(c, r.key());
                if (existing.isEmpty()) {
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_item (" + COLUMNS
                            + ") VALUES (?,?,'PENDING',?,-1,?,?,0,?,NULL,NULL,0,NULL,0)")) {
                        ps.setString(1, r.key().firmId());
                        ps.setString(2, r.key().engagementId());
                        ps.setLong(3, r.generation());
                        ps.setInt(4, r.priority().rank);
                        ps.setLong(5, r.fairnessRank());
                        ps.setLong(6, now.toEpochMilli());
                        ps.executeUpdate();
                        return EnqueueResult.CREATED;
                    } catch (SQLException dup) {
                        if (isDuplicateKey(dup)) {
                            continue; // lost the insert race; re-read and fall into the update path
                        }
                        throw dup;
                    }
                }
                WorkItem cur = existing.get().item();
                boolean promote = r.priority().rank < cur.priority().rank;
                if (r.generation() < cur.requestedGeneration()) {
                    return EnqueueResult.IGNORED_DUPLICATE_OR_STALE;
                }
                if (r.generation() == cur.requestedGeneration()) {
                    boolean open = cur.status() == Status.PENDING || cur.status() == Status.LEASED;
                    if (!(promote && open)) {
                        return EnqueueResult.IGNORED_DUPLICATE_OR_STALE;
                    }
                    try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET priority=?, "
                            + "fairness_rank=?, row_version=row_version+1 "
                            + "WHERE firm_id=? AND engagement_id=? AND row_version=?")) {
                        ps.setInt(1, r.priority().rank);
                        ps.setLong(2, r.fairnessRank());
                        bindKey(ps, 3, r.key());
                        ps.setLong(5, existing.get().version());
                        if (ps.executeUpdate() == 1) {
                            return EnqueueResult.PRIORITY_PROMOTED;
                        }
                    }
                    continue; // lost a race; re-read
                }
                boolean reopen = cur.status() == Status.COMPLETED;
                try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET requested_gen=?, "
                        + "status=?, attempts=?, next_attempt_at=?, priority=?, fairness_rank=?, "
                        + "row_version=row_version+1 WHERE firm_id=? AND engagement_id=? AND row_version=?")) {
                    ps.setLong(1, r.generation());
                    ps.setString(2, (reopen ? Status.PENDING : cur.status()).name());
                    ps.setInt(3, reopen ? 0 : cur.attempts());
                    ps.setLong(4, (reopen ? now : cur.nextAttemptAt()).toEpochMilli());
                    ps.setInt(5, (promote ? r.priority() : cur.priority()).rank);
                    ps.setLong(6, promote ? r.fairnessRank() : cur.fairnessRank());
                    bindKey(ps, 7, r.key());
                    ps.setLong(9, existing.get().version());
                    if (ps.executeUpdate() == 1) {
                        return EnqueueResult.GENERATION_ADVANCED;
                    }
                }
            } catch (SQLException e) {
                if (!isContention(e)) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalStateException("enqueue: too much contention on " + r.key());
    }

    @Override
    public Optional<Lease> tryClaim(String workerId, Instant now, Duration leaseDuration, int maxAttempts) {
        long nowMs = now.toEpochMilli();
        for (int round = 0; round < CONTENTION_RETRIES; round++) {
            try (Connection c = connections.open()) {
                c.setAutoCommit(false);
                try {
                    List<Row> candidates = dueCandidates(c, nowMs);
                    if (candidates.isEmpty()) {
                        c.rollback();
                        return Optional.empty();
                    }
                    boolean contention = false;
                    for (Row row : candidates) {
                        WorkItem item = row.item();
                        if (item.status() == Status.LEASED && item.attempts() >= maxAttempts) {
                            if (updateStatusIfVersion(c, row, Status.DEAD,
                                    "LEASE_EXPIRED on final attempt " + item.attempts() + " (worker crash/hang)")) {
                                // Permit keeps its quarantined expiry: the last operation's end is unknown.
                                c.commit();
                            } else {
                                c.rollback();
                            }
                            continue;
                        }
                        Optional<long[]> slot = freePermit(c, nowMs); // [slot, row_version]
                        if (slot.isEmpty()) {
                            c.rollback();
                            return Optional.empty(); // global downstream limit reached
                        }
                        long token = item.fencingToken() + 1;
                        long expires = nowMs + leaseDuration.toMillis();
                        if (!takePermit(c, slot.get(), item.key(), token, expires + permitQuarantineMillis, nowMs)) {
                            c.rollback();
                            contention = true;
                            break;
                        }
                        if (!leaseItem(c, row, workerId, token, expires)) {
                            c.rollback(); // another worker claimed it first; permit change undone
                            continue;
                        }
                        c.commit();
                        return Optional.of(new Lease(item.key(), workerId, token, item.requestedGeneration(),
                                item.attempts() + 1, Instant.ofEpochMilli(expires)));
                    }
                    if (!contention) {
                        c.rollback();
                        return Optional.empty();
                    }
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                }
            } catch (SQLException e) {
                if (!isContention(e)) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public CompletionResult complete(Lease lease, Instant now) {
        return inTransaction(c -> {
            Optional<Row> row = select(c, lease.key());
            if (row.isEmpty() || !ownedBy(row.get().item(), lease)) {
                return CompletionResult.LEASE_LOST;
            }
            WorkItem cur = row.get().item();
            boolean newer = cur.requestedGeneration() > lease.generation();
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET status=?, completed_gen=?, "
                    + "attempts=?, next_attempt_at=?, lease_owner=NULL, lease_expires_at=NULL, last_error=NULL, "
                    + "row_version=row_version+1 WHERE firm_id=? AND engagement_id=? AND status='LEASED' "
                    + "AND lease_owner=? AND fencing_token=?")) {
                ps.setString(1, (newer ? Status.PENDING : Status.COMPLETED).name());
                ps.setLong(2, Math.max(cur.completedGeneration(), lease.generation()));
                ps.setInt(3, newer ? 0 : cur.attempts());
                ps.setLong(4, now.toEpochMilli());
                bindKey(ps, 5, lease.key());
                ps.setString(7, lease.owner());
                ps.setLong(8, lease.fencingToken());
                if (ps.executeUpdate() != 1) {
                    return CompletionResult.LEASE_LOST;
                }
            }
            releasePermit(c, lease.key(), lease.fencingToken());
            return newer ? CompletionResult.REQUEUED_FOR_NEWER_GENERATION : CompletionResult.COMPLETED;
        });
    }

    @Override
    public boolean retryLater(Lease lease, Instant nextAttemptAt, String error, Instant holdPermitUntil) {
        return releaseOwned(lease, Status.PENDING, nextAttemptAt, error, holdPermitUntil);
    }

    @Override
    public boolean deadLetter(Lease lease, String reason, Instant holdPermitUntil) {
        return releaseOwned(lease, Status.DEAD, null, reason, holdPermitUntil);
    }

    @Override
    public boolean replay(WorkKey key, Instant now) {
        return inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET status='PENDING', attempts=0, "
                    + "next_attempt_at=?, last_error=CONCAT('REPLAYED after: ', COALESCE(last_error, '')), "
                    + "row_version=row_version+1 WHERE firm_id=? AND engagement_id=? AND status='DEAD'")) {
                ps.setLong(1, now.toEpochMilli());
                bindKey(ps, 2, key);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public Optional<WorkItem> get(WorkKey key) {
        try (Connection c = connections.open()) {
            return select(c, key).map(Row::item);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public List<WorkItem> listByStatus(Status status, int limit) {
        try (Connection c = connections.open();
                PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM work_item WHERE status=? "
                        + "ORDER BY priority, fairness_rank, firm_id, engagement_id LIMIT ?")) {
            ps.setString(1, status.name());
            ps.setInt(2, limit);
            List<WorkItem> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs).item());
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- internals

    private record Row(WorkItem item, long version) {}

    @FunctionalInterface
    private interface TxBody<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T inTransaction(TxBody<T> body) {
        for (int i = 0; i < CONTENTION_RETRIES; i++) {
            try (Connection c = connections.open()) {
                c.setAutoCommit(false);
                try {
                    T result = body.run(c);
                    c.commit();
                    return result;
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                }
            } catch (SQLException e) {
                if (!isContention(e)) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalStateException("too much contention");
    }

    private boolean releaseOwned(Lease lease, Status to, Instant nextAttemptAt, String error, Instant hold) {
        return inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET status=?, "
                    + "next_attempt_at=COALESCE(?, next_attempt_at), last_error=?, lease_owner=NULL, "
                    + "lease_expires_at=NULL, row_version=row_version+1 WHERE firm_id=? AND engagement_id=? "
                    + "AND status='LEASED' AND lease_owner=? AND fencing_token=?")) {
                ps.setString(1, to.name());
                if (nextAttemptAt == null) {
                    ps.setNull(2, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(2, nextAttemptAt.toEpochMilli());
                }
                ps.setString(3, truncate(error));
                bindKey(ps, 4, lease.key());
                ps.setString(6, lease.owner());
                ps.setLong(7, lease.fencingToken());
                if (ps.executeUpdate() != 1) {
                    return false;
                }
            }
            if (hold == null) {
                releasePermit(c, lease.key(), lease.fencingToken());
            } else {
                holdPermit(c, lease.key(), lease.fencingToken(), hold.toEpochMilli() + permitQuarantineMillis);
            }
            return true;
        });
    }

    private void holdPermit(Connection c, WorkKey key, long token, long untilMs) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE downstream_permit SET expires_at=?, "
                + "row_version=row_version+1 WHERE holder=? AND fencing_token=?")) {
            ps.setLong(1, untilMs);
            ps.setString(2, holderId(key));
            ps.setLong(3, token);
            ps.executeUpdate();
        }
    }

    private List<Row> dueCandidates(Connection c, long nowMs) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM work_item WHERE "
                + "(status='PENDING' AND next_attempt_at<=?) OR (status='LEASED' AND lease_expires_at<=?) "
                + "ORDER BY priority, fairness_rank, "
                + "CASE WHEN status='LEASED' THEN lease_expires_at ELSE next_attempt_at END, "
                + "firm_id, engagement_id LIMIT 16")) {
            ps.setLong(1, nowMs);
            ps.setLong(2, nowMs);
            List<Row> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
            return out;
        }
    }

    private Optional<long[]> freePermit(Connection c, long nowMs) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT slot, row_version FROM downstream_permit "
                + "WHERE holder IS NULL OR expires_at <= ? ORDER BY slot LIMIT 1")) {
            ps.setLong(1, nowMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new long[] {rs.getLong(1), rs.getLong(2)}) : Optional.empty();
            }
        }
    }

    private boolean takePermit(Connection c, long[] slot, WorkKey key, long token, long expires, long nowMs)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE downstream_permit SET holder=?, fencing_token=?, "
                + "expires_at=?, row_version=row_version+1 WHERE slot=? AND row_version=? "
                + "AND (holder IS NULL OR expires_at <= ?)")) {
            ps.setString(1, holderId(key));
            ps.setLong(2, token);
            ps.setLong(3, expires);
            ps.setLong(4, slot[0]);
            ps.setLong(5, slot[1]);
            ps.setLong(6, nowMs);
            return ps.executeUpdate() == 1;
        }
    }

    private boolean leaseItem(Connection c, Row row, String workerId, long token, long expires) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET status='LEASED', lease_owner=?, "
                + "lease_expires_at=?, fencing_token=?, attempts=attempts+1, row_version=row_version+1 "
                + "WHERE firm_id=? AND engagement_id=? AND row_version=?")) {
            ps.setString(1, workerId);
            ps.setLong(2, expires);
            ps.setLong(3, token);
            bindKey(ps, 4, row.item().key());
            ps.setLong(6, row.version());
            return ps.executeUpdate() == 1;
        }
    }

    private boolean updateStatusIfVersion(Connection c, Row row, Status to, String error) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_item SET status=?, last_error=?, "
                + "lease_owner=NULL, lease_expires_at=NULL, row_version=row_version+1 "
                + "WHERE firm_id=? AND engagement_id=? AND row_version=?")) {
            ps.setString(1, to.name());
            ps.setString(2, truncate(error));
            bindKey(ps, 3, row.item().key());
            ps.setLong(5, row.version());
            return ps.executeUpdate() == 1;
        }
    }

    private void releasePermit(Connection c, WorkKey key, long token) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE downstream_permit SET holder=NULL, fencing_token=0, "
                + "expires_at=0, row_version=row_version+1 WHERE holder=? AND fencing_token=?")) {
            ps.setString(1, holderId(key));
            ps.setLong(2, token);
            ps.executeUpdate();
        }
    }

    private Optional<Row> select(Connection c, WorkKey key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT " + COLUMNS + " FROM work_item WHERE firm_id=? AND engagement_id=?")) {
            bindKey(ps, 1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    private static Row read(ResultSet rs) throws SQLException {
        long expires = rs.getLong("lease_expires_at");
        boolean hasLease = !rs.wasNull();
        WorkItem item = new WorkItem(
                new WorkKey(rs.getString("firm_id"), rs.getString("engagement_id")),
                Status.valueOf(rs.getString("status")),
                rs.getLong("requested_gen"),
                rs.getLong("completed_gen"),
                priorityOf(rs.getInt("priority")),
                rs.getLong("fairness_rank"),
                rs.getInt("attempts"),
                Instant.ofEpochMilli(rs.getLong("next_attempt_at")),
                rs.getString("lease_owner"),
                hasLease ? Instant.ofEpochMilli(expires) : null,
                rs.getLong("fencing_token"),
                rs.getString("last_error"));
        return new Row(item, rs.getLong("row_version"));
    }

    private static boolean ownedBy(WorkItem cur, Lease lease) {
        return cur.status() == Status.LEASED && lease.owner().equals(cur.leaseOwner())
                && cur.fencingToken() == lease.fencingToken();
    }

    private static Priority priorityOf(int rank) {
        for (Priority p : Priority.values()) {
            if (p.rank == rank) {
                return p;
            }
        }
        throw new IllegalStateException("unknown priority " + rank);
    }

    private static void bindKey(PreparedStatement ps, int index, WorkKey key) throws SQLException {
        ps.setString(index, key.firmId());
        ps.setString(index + 1, key.engagementId());
    }

    private static String holderId(WorkKey key) {
        return key.firmId() + "\u0001" + key.engagementId();
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 2000 ? s : s.substring(0, 2000);
    }

    private static boolean isDuplicateKey(SQLException e) {
        return "23505".equals(e.getSQLState());
    }

    /** Lock timeouts / serialization conflicts: safe to retry because every write is conditional. */
    private static boolean isContention(SQLException e) {
        String state = e.getSQLState();
        return isDuplicateKey(e) || "40001".equals(state) || "HYT00".equals(state)
                || (state != null && state.startsWith("40")) || e.getErrorCode() == 90131;
    }
}
