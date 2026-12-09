package com.dulleobang.capture.repository;

import com.dulleobang.capture.domain.ChunkCapture.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ChunkCaptureRepository {
  public record Deletion(UUID session, UUID listing, Instant repeatUntil) {}

  private final JdbcTemplate jdbc;

  public ChunkCaptureRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public long beginRevision(UUID listing) {
    return jdbc.queryForObject(
        "UPDATE listings SET capture_revision=capture_revision+1 WHERE listing_id=? RETURNING"
            + " capture_revision",
        Long.class,
        listing);
  }

  public void insert(UUID id, UUID listing, UUID owner, long revision, Instant now) {
    jdbc.update(
        "INSERT INTO capture_sessions(session_id,listing_id,owner_id,revision,status,updated_at)"
            + " VALUES (?,?,?,?,'OPEN',?)",
        id,
        listing,
        owner,
        revision,
        Timestamp.from(now));
  }

  public Optional<Session> find(UUID id, boolean lock) {
    return jdbc
        .query(
            "SELECT * FROM capture_sessions WHERE session_id=?" + (lock ? " FOR UPDATE" : ""),
            (rs, n) ->
                new Session(
                    id,
                    rs.getObject("listing_id", UUID.class),
                    rs.getObject("owner_id", UUID.class),
                    rs.getLong("revision"),
                    rs.getString("status"),
                    rs.getTimestamp("updated_at").toInstant(),
                    rs.getObject("chunk_count", Integer.class),
                    rs.getObject("frame_count", Integer.class),
                    rs.getLong("reserved_bytes"),
                    rs.getString("cancel_reason")),
            id)
        .stream()
        .findFirst();
  }

  public List<Part> chunks(UUID session) {
    return jdbc.query(
        "SELECT * FROM capture_chunks WHERE session_id=? ORDER BY chunk_index",
        (rs, n) ->
            new Part(
                rs.getInt("chunk_index"),
                rs.getLong("byte_size"),
                rs.getString("sha256"),
                rs.getString("crc32c"),
                rs.getObject("generation", Long.class)),
        session);
  }

  public Optional<Part> chunk(UUID session, int index) {
    return jdbc
        .query(
            "SELECT * FROM capture_chunks WHERE session_id=? AND chunk_index=?",
            (rs, n) ->
                new Part(
                    index,
                    rs.getLong("byte_size"),
                    rs.getString("sha256"),
                    rs.getString("crc32c"),
                    rs.getObject("generation", Long.class)),
            session,
            index)
        .stream()
        .findFirst();
  }

  public void reserve(UUID session, int index, long bytes, String sha, String crc32c) {
    jdbc.update(
        "INSERT INTO capture_chunks(session_id,chunk_index,byte_size,sha256,crc32c)"
            + " VALUES(?,?,?,?,?)",
        session,
        index,
        bytes,
        sha,
        crc32c);
    jdbc.update(
        "UPDATE capture_sessions SET reserved_bytes=reserved_bytes+? WHERE session_id=? AND"
            + " status='OPEN'",
        bytes,
        session);
  }

  public void touch(UUID session, Instant now, boolean grant) {
    jdbc.update(
        "UPDATE capture_sessions SET updated_at=?"
            + (grant ? ",last_grant_at=?" : "")
            + " WHERE session_id=? AND status='OPEN'",
        grant
            ? new Object[] {Timestamp.from(now), Timestamp.from(now), session}
            : new Object[] {Timestamp.from(now), session});
  }

  public boolean record(UUID session, int index, long generation) {
    return jdbc.update(
            "UPDATE capture_chunks SET generation=? WHERE session_id=? AND chunk_index=? AND"
                + " generation IS NULL",
            generation,
            session,
            index)
        == 1;
  }

  public boolean seal(UUID session, int count, int frames, Instant now) {
    return jdbc.update(
            """
            UPDATE capture_sessions SET status='COMPLETE',chunk_count=?,frame_count=?,updated_at=?
            WHERE session_id=? AND status='OPEN'
            """,
            count,
            frames,
            Timestamp.from(now),
            session)
        == 1;
  }

  public boolean move(UUID session, String from, String to, Instant now) {
    return jdbc.update(
            """
            UPDATE capture_sessions SET status=?,updated_at=?,
              closed_at=CASE WHEN ? IN ('DONE','FAILED','SUPERSEDED','CANCELLED','EXPIRED') THEN ? ELSE closed_at END
            WHERE session_id=? AND status=?
            """,
            to,
            Timestamp.from(now),
            to,
            Timestamp.from(now),
            session,
            from)
        == 1;
  }

  public boolean cancel(UUID session, String from, String reason, Instant now) {
    return jdbc.update(
            """
            UPDATE capture_sessions SET status='CANCELLED',cancel_reason=?,updated_at=?,closed_at=?
            WHERE session_id=? AND status=?
            """,
            reason,
            Timestamp.from(now),
            Timestamp.from(now),
            session,
            from)
        == 1;
  }

  public void initializeChecksum(UUID session, int index, String crc32c) {
    jdbc.update(
        "UPDATE capture_chunks SET crc32c=? WHERE session_id=? AND chunk_index=? AND crc32c IS"
            + " NULL",
        crc32c,
        session,
        index);
  }

  public List<UUID> openForListing(UUID listing) {
    return jdbc.queryForList(
        "SELECT session_id FROM capture_sessions WHERE listing_id=? AND status='OPEN' FOR UPDATE",
        UUID.class,
        listing);
  }

  public List<UUID> forListing(UUID listing) {
    return jdbc.queryForList(
        "SELECT session_id FROM capture_sessions WHERE listing_id=? ORDER BY revision",
        UUID.class,
        listing);
  }

  public List<UUID> stale(Instant now) {
    return jdbc.queryForList(
        """
        SELECT session_id FROM capture_sessions WHERE status='OPEN' AND updated_at<=?
        ORDER BY updated_at LIMIT 200
        """,
        UUID.class,
        Timestamp.from(now.minusSeconds(86400)));
  }

  public void schedule(Session session, Instant available, Instant now) {
    jdbc.update(
        """
        INSERT INTO capture_prefix_deletions VALUES (?,?,?,?)
        ON CONFLICT (session_id) DO UPDATE SET
          available_at=LEAST(capture_prefix_deletions.available_at,EXCLUDED.available_at),
          repeat_until=GREATEST(capture_prefix_deletions.repeat_until,EXCLUDED.repeat_until)
        """,
        session.id(),
        session.listing(),
        Timestamp.from(available),
        Timestamp.from(now.plusSeconds(7 * 86400 + 900)));
  }

  public List<Deletion> deletions(Instant now) {
    return jdbc.query(
        """
        SELECT * FROM capture_prefix_deletions WHERE available_at<=? ORDER BY available_at LIMIT 200
        """,
        (rs, n) ->
            new Deletion(
                rs.getObject("session_id", UUID.class),
                rs.getObject("listing_id", UUID.class),
                rs.getTimestamp("repeat_until").toInstant()),
        Timestamp.from(now));
  }

  public void swept(Deletion item, Instant now) {
    if (now.isBefore(item.repeatUntil()))
      jdbc.update(
          "UPDATE capture_prefix_deletions SET available_at=? WHERE session_id=?",
          Timestamp.from(now.plusSeconds(3600)),
          item.session());
    else
      jdbc.update(
          "DELETE FROM capture_prefix_deletions WHERE session_id=? AND repeat_until<=?",
          item.session(),
          Timestamp.from(now));
  }

  public UUID fromCapture(UUID capture) {
    return jdbc
        .query(
            "SELECT chunk_session_id FROM captures WHERE capture_id=?",
            (rs, n) -> rs.getObject(1, UUID.class),
            capture)
        .stream()
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }

  public UUID job(UUID session) {
    return jdbc
        .query(
            "SELECT latest_job_id FROM captures WHERE chunk_session_id=?",
            (rs, n) -> rs.getObject(1, UUID.class),
            session)
        .stream()
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }
}
