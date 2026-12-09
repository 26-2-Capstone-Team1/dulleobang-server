package com.dulleobang.capture.service;

import static com.dulleobang.capture.domain.ChunkCapture.prefix;

import com.dulleobang.capture.repository.ChunkCaptureRepository;
import com.dulleobang.infrastructure.storage.GcsClient;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ChunkCaptureCleanup {
  private record DeleteObject(String key, Long generation) {}

  private static final Logger LOG = LoggerFactory.getLogger(ChunkCaptureCleanup.class);
  private final ChunkCaptureRepository sessions;
  private final GcsClient gcs;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;

  public ChunkCaptureCleanup(
      ChunkCaptureRepository sessions,
      GcsClient gcs,
      JdbcTemplate jdbc,
      PlatformTransactionManager manager,
      Clock clock) {
    this.sessions = sessions;
    this.gcs = gcs;
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(manager);
    this.clock = clock;
  }

  /** Called while the listing is locked and before the jobs are cancelled. */
  public void listingDeleted(UUID listing) {
    var now = clock.instant();
    for (UUID id : sessions.forListing(listing)) {
      var value = sessions.find(id, true);
      if (value.isEmpty()) continue;
      var session = value.orElseThrow();
      if (Set.of("OPEN", "COMPLETE", "PROCESSING").contains(session.status()))
        sessions.cancel(id, session.status(), "LISTING_DELETED", now);
      sessions.schedule(session, now, now);
    }
  }

  public void clean() {
    if (!gcs.enabled()) return;
    var now = clock.instant();
    for (UUID id : sessions.stale(now))
      tx.executeWithoutResult(
          action ->
              sessions
                  .find(id, true)
                  .ifPresent(
                      session -> {
                        if (session.status().equals("OPEN")
                            && !session.updated().plusSeconds(86400).isAfter(now)
                            && sessions.move(id, "OPEN", "EXPIRED", now))
                          sessions.schedule(session, now, now);
                      }));
    for (var item : sessions.deletions(now)) {
      try {
        var session = sessions.find(item.session(), false);
        if (session.isPresent()
            && Set.of("OPEN", "COMPLETE", "PROCESSING").contains(session.orElseThrow().status()))
          continue;
        gcs.deletePrefix(prefix(item.listing(), item.session()));
        sessions.swept(item, now);
      } catch (com.dulleobang.common.exception.ApiException e) {
        LOG.warn("Capture prefix cleanup deferred for {}", item.session());
      }
    }
    retireResults(now);
    deleteResults(now);
  }

  private void retireResults(Instant now) {
    Timestamp cutoff = Timestamp.from(now.minusSeconds(86400));
    // Take only assets referenced from retired versions, or outputs of superseded/failed attempts.
    // A reference from a retained space or a room-state snapshot keeps a file alive.
    tx.executeWithoutResult(
        status -> {
          var candidates =
              jdbc.queryForList(
                  """
                  SELECT a.file_id FROM assets a
                  LEFT JOIN ai_jobs j ON j.job_id=a.job_id
                  WHERE
                    ((a.job_id IS NOT NULL AND (
                      (j.finished_at<=? AND j.status='COMPLETED' AND j.result_type IS NULL)
                      OR (a.created_at<=? AND NOT a.verified
                          AND (j.attempt_no<>a.attempt_no OR j.status NOT IN ('QUEUED','RUNNING','RETRY_WAIT')))
                    )) OR EXISTS (
                      SELECT 1 FROM retired_room_results rr JOIN spaces s USING(listing_id,space_version)
                      WHERE NOT rr.rollback AND rr.retired_at<=?
                        AND jsonb_path_exists(s.bundle,'$.**.fileId ? (@ == $id)',jsonb_build_object('id',a.file_id::text))
                    ) OR (NOT a.stored AND EXISTS(SELECT 1 FROM gcs_asset_objects g
                      WHERE g.file_id=a.file_id AND a.verified)))
                    AND (a.stored OR EXISTS(SELECT 1 FROM gcs_asset_objects g WHERE g.file_id=a.file_id))
                    AND NOT EXISTS (
                      SELECT 1 FROM spaces s LEFT JOIN retired_room_results rr USING(listing_id,space_version)
                      WHERE (rr.space_version IS NULL OR rr.rollback OR rr.retired_at>?)
                        AND jsonb_path_exists(s.bundle,'$.**.fileId ? (@ == $id)',jsonb_build_object('id',a.file_id::text))
                    )
                    AND NOT EXISTS (
                      SELECT 1 FROM room_states r JOIN listings l USING(listing_id)
                      WHERE r.deleted_at IS NULL AND l.deleted_at IS NULL AND (
                        jsonb_path_exists(r.bundle,'$.**.fileId ? (@ == $id)',jsonb_build_object('id',a.file_id::text))
                        OR jsonb_path_exists(r.source_bundle,'$.**.fileId ? (@ == $id)',jsonb_build_object('id',a.file_id::text)))
                    )
                  ORDER BY a.created_at,a.file_id LIMIT 200 FOR UPDATE OF a SKIP LOCKED
                  """,
                  UUID.class,
                  cutoff,
                  cutoff,
                  cutoff,
                  cutoff);
          for (UUID file : candidates) {
            jdbc.update("UPDATE assets SET stored=FALSE WHERE file_id=?", file);
            jdbc.update("DELETE FROM gcs_asset_objects WHERE file_id=?", file);
          }
          // The common retention job may retire assets of a deleted listing before this sweep.
          jdbc.update(
              """
              DELETE FROM gcs_asset_objects g USING assets a
              WHERE g.file_id=a.file_id AND NOT a.stored AND a.verified AND (
                EXISTS(SELECT 1 FROM listings l WHERE l.listing_id=a.listing_id AND l.deleted_at IS NOT NULL)
                OR EXISTS(SELECT 1 FROM furniture f WHERE f.furniture_id=a.furniture_id AND f.deleted_at IS NOT NULL)
                OR EXISTS(SELECT 1 FROM room_states r JOIN listings l USING(listing_id)
                     WHERE r.state_id=a.room_state_id AND (r.deleted_at IS NOT NULL OR l.deleted_at IS NOT NULL)))
              """);
        });
  }

  private void deleteResults(Instant now) {
    var entries =
        jdbc.query(
            """
            SELECT object_key,generation FROM gcs_asset_deletions WHERE available_at<=?
            ORDER BY available_at LIMIT 200
            """,
            (rs, n) -> new DeleteObject(rs.getString(1), rs.getObject(2, Long.class)),
            Timestamp.from(now));
    for (var entry : entries) {
      try {
        var current = gcs.locate(entry.key());
        if (current.isPresent()
            && (entry.generation() == null
                || current.orElseThrow().generation() == entry.generation()))
          gcs.delete(current.orElseThrow());
        jdbc.update("DELETE FROM gcs_asset_deletions WHERE object_key=?", entry.key());
      } catch (com.dulleobang.common.exception.ApiException e) {
        LOG.warn("GCS result cleanup deferred");
      }
    }
  }
}
