package com.dulleobang.capture.service;

import static com.dulleobang.capture.domain.CaptureLimits.*;
import static com.dulleobang.capture.domain.ChunkCapture.*;

import com.dulleobang.capture.repository.CaptureRepository;
import com.dulleobang.capture.repository.ChunkCaptureRepository;
import com.dulleobang.common.exception.ApiException;
import com.dulleobang.common.idempotency.StoredResponse;
import com.dulleobang.common.idempotency.service.IdempotencyService;
import com.dulleobang.common.json.ApiTime;
import com.dulleobang.common.json.StrictJson;
import com.dulleobang.infrastructure.storage.GcsClient;
import com.dulleobang.job.service.JobCommandService;
import com.dulleobang.listing.repository.ListingRepository;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ChunkCaptureService {
  public record Response(int status, Map<String, Object> body) {}

  private final ChunkCaptureRepository sessions;
  private final CaptureRepository captures;
  private final ListingRepository listings;
  private final JobCommandService jobs;
  private final IdempotencyService idempotency;
  private final GcsClient gcs;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final boolean acceptsNewSessions;

  public ChunkCaptureService(
      ChunkCaptureRepository sessions,
      CaptureRepository captures,
      ListingRepository listings,
      JobCommandService jobs,
      IdempotencyService idempotency,
      GcsClient gcs,
      PlatformTransactionManager manager,
      Clock clock,
      @Value("${dulleobang.gcs.accept-new-sessions:true}") boolean acceptsNewSessions) {
    this.sessions = sessions;
    this.captures = captures;
    this.listings = listings;
    this.jobs = jobs;
    this.idempotency = idempotency;
    this.gcs = gcs;
    this.tx = new TransactionTemplate(manager);
    this.clock = clock;
    this.acceptsNewSessions = acceptsNewSessions;
  }

  private void owned(UUID actor, UUID listing, boolean lock) {
    var row =
        listings
            .find(listing, lock)
            .filter(item -> !item.deleted())
            .orElseThrow(() -> new ApiException(404, "RESOURCE_NOT_FOUND"));
    if (!row.owner().equals(actor)) throw new ApiException(403, "FORBIDDEN");
    if (!gcs.enabled()) throw new ApiException(503, "GCS_NOT_CONFIGURED");
  }

  private Session session(UUID actor, UUID listing, UUID id, boolean lock) {
    owned(actor, listing, lock);
    return sessions
        .find(id, lock)
        .filter(s -> s.listing().equals(listing))
        .orElseThrow(() -> new ApiException(404, "RESOURCE_NOT_FOUND"));
  }

  private boolean expired(Session session, Instant now) {
    return !session.updated().plus(Duration.ofDays(1)).isAfter(now);
  }

  private void assertNotCancelled(Session session) {
    if (session.status().equals("CANCELLED")) {
      String code =
          "REPLACED".equals(session.cancelReason())
              ? "CAPTURE_SUPERSEDED"
              : "UPLOAD_SESSION_CANCELLED";
      throw new ApiException(409, code);
    }
  }

  private void open(Session session, Instant now) {
    assertNotCancelled(session);
    if (!session.status().equals("OPEN") || expired(session, now))
      throw new ApiException(409, "CAPTURE_SESSION_NOT_OPEN");
  }

  private static Map<String, Object> view(
      Session session, List<Part> parts, UUID job, String status) {
    var body = new LinkedHashMap<String, Object>();
    body.put("sessionId", session.id());
    body.put("status", status);
    if (session.cancelReason() != null) body.put("cancelReason", session.cancelReason());
    body.put("maxChunkBytes", MAX_CHUNK_BYTES);
    body.put("maxChunks", MAX_CHUNKS);
    body.put("maxFrameCount", MAX_CAPTURE_SESSION_FRAMES);
    body.put("maxSessionBytes", MAX_SESSION_BYTES);
    body.put("expiresAt", ApiTime.format(session.updated().plus(Duration.ofDays(1))));
    body.put(
        "chunks",
        parts.stream()
            .filter(p -> p.generation() != null)
            .map(p -> Map.of("index", p.index(), "byteSize", p.byteSize(), "sha256", p.sha256()))
            .toList());
    body.put("jobId", job);
    if (session.frameCount() != null) body.put("frameCount", session.frameCount());
    if (session.chunkCount() != null) body.put("chunkCount", session.chunkCount());
    return body;
  }

  public StoredResponse start(UUID actor, UUID listing, String path, String key) {
    return idempotency.execute(
        actor.toString(),
        "POST",
        path,
        key,
        "{}",
        () -> owned(actor, listing, true),
        () -> {
          if (!acceptsNewSessions) throw new ApiException(503, "GCS_NOT_CONFIGURED");
          var now = clock.instant();
          for (UUID old : sessions.openForListing(listing)) {
            var prior = sessions.find(old, true).orElseThrow();
            if (sessions.cancel(old, "OPEN", "REPLACED", now)) sessions.schedule(prior, now, now);
          }
          UUID id = UUID.randomUUID();
          sessions.insert(id, listing, actor, sessions.beginRevision(listing), now);
          return new StoredResponse(
              201,
              StrictJson.stringify(
                  view(sessions.find(id, false).orElseThrow(), List.of(), null, "OPEN")),
              Map.of("Location", path + "/" + id));
        });
  }

  public Map<String, Object> get(UUID actor, UUID listing, UUID id) {
    var value = session(actor, listing, id, false);
    String status =
        value.status().equals("OPEN") && expired(value, clock.instant())
            ? "EXPIRED"
            : value.status();
    return view(value, sessions.chunks(id), sessions.job(id), status);
  }

  public Map<String, Object> grant(
      UUID actor, UUID listing, UUID id, int index, long bytes, String sha, String crc32c) {
    tx.executeWithoutResult(
        status -> {
          var value = session(actor, listing, id, true);
          var now = clock.instant();
          open(value, now);
          validateIndex(index);
          if (bytes < 1 || bytes > MAX_CHUNK_BYTES)
            throw new ApiException(413, "CAPTURE_CHUNK_TOO_LARGE");
          if (sha == null
              || !sha.matches("[0-9a-f]{64}")
              || crc32c == null
              || !crc32c.matches("[A-Za-z0-9+/]{5}[AQgw]=="))
            throw new ApiException(422, "VALIDATION_FAILED");
          var existing = sessions.chunk(id, index);
          if (existing.isPresent()) {
            var part = existing.orElseThrow();
            if (part.byteSize() != bytes
                || !part.sha256().equals(sha)
                || (part.crc32c() != null && !part.crc32c().equals(crc32c)))
              throw new ApiException(409, "CAPTURE_CHUNK_CONFLICT");
            if (part.generation() != null)
              throw new ApiException(409, "CAPTURE_CHUNK_ALREADY_UPLOADED");
            if (part.crc32c() == null) sessions.initializeChecksum(id, index, crc32c);
          } else {
            if (value.reservedBytes() + bytes > MAX_SESSION_BYTES)
              throw new ApiException(413, "CAPTURE_SESSION_TOO_LARGE");
            sessions.reserve(id, index, bytes, sha, crc32c);
          }
          sessions.touch(id, now, true);
        });
    String key = key(listing, id, index);
    var grant = gcs.resumable(key, bytes, crc32c);
    open(session(actor, listing, id, false), clock.instant());
    return Map.of(
        "index",
        index,
        "objectKey",
        key,
        "url",
        grant.url(),
        "method",
        grant.method(),
        "headers",
        grant.headers(),
        "expiresAt",
        ApiTime.format(grant.expiresAt()));
  }

  public Map<String, Object> completeChunk(UUID actor, UUID listing, UUID id, int index) {
    var before = session(actor, listing, id, false);
    assertNotCancelled(before);
    if (before.status().equals("EXPIRED")) throw new ApiException(409, "CAPTURE_SESSION_NOT_OPEN");
    validateIndex(index);
    var part =
        sessions
            .chunk(id, index)
            .orElseThrow(() -> new ApiException(409, "CAPTURE_CHUNK_NOT_RESERVED"));
    if (part.generation() != null
        && (!before.status().equals("OPEN") || !expired(before, clock.instant())))
      return verified(part);
    open(before, clock.instant());
    if (part.crc32c() == null) throw new ApiException(409, "CAPTURE_CHUNK_NOT_RESERVED");
    var object =
        gcs.verifyChunk(key(listing, id, index), part.byteSize(), part.crc32c())
            .orElseThrow(() -> new ApiException(409, "UPLOAD_INCOMPLETE"));
    return tx.execute(
        status -> {
          var locked = session(actor, listing, id, true);
          var current = sessions.chunk(id, index).orElseThrow();
          if (current.generation() != null
              && !Set.of("CANCELLED", "EXPIRED").contains(locked.status())
              && (!locked.status().equals("OPEN") || !expired(locked, clock.instant()))) {
            if (current.generation() != object.generation())
              throw new ApiException(409, "GCS_OBJECT_CHANGED");
            return verified(current);
          }
          open(locked, clock.instant());
          sessions.record(id, index, object.generation());
          sessions.touch(id, clock.instant(), false);
          return verified(current);
        });
  }

  private static Map<String, Object> verified(Part part) {
    return Map.of(
        "index",
        part.index(),
        "byteSize",
        part.byteSize(),
        "sha256",
        part.sha256(),
        "verified",
        true);
  }

  private static void validateIndex(int index) {
    if (index < 0 || index >= MAX_CHUNKS) throw new ApiException(413, "CAPTURE_CHUNK_LIMIT");
  }

  public Response finish(UUID actor, UUID listing, UUID id, Finish form) {
    return tx.execute(
        status -> {
          // Jobs use the owner lock before the listing lock as well.
          jobs.lockOwner(actor);
          var value = session(actor, listing, id, true);
          var existing = sessions.job(id);
          if (existing != null && !Set.of("CANCELLED", "EXPIRED").contains(value.status()))
            return new Response(
                200, Map.of("captureId", id, "jobId", existing, "status", value.status()));
          var now = clock.instant();
          open(value, now);
          if (form.chunkCount() < 1
              || form.chunkCount() > MAX_CHUNKS
              || form.frameCount() < MIN_ROOM_FRAMES
              || form.frameCount() > MAX_CAPTURE_SESSION_FRAMES
              || form.chunks() == null
              || form.chunks().size() != form.chunkCount())
            throw new ApiException(422, "VALIDATION_FAILED");
          Map<Integer, String> hashes = new HashMap<>();
          for (var expected : form.chunks()) {
            if (expected.index() < 0
                || expected.index() >= form.chunkCount()
                || expected.sha256() == null
                || !expected.sha256().matches("[0-9a-f]{64}")
                || hashes.putIfAbsent(expected.index(), expected.sha256()) != null)
              throw new ApiException(422, "VALIDATION_FAILED");
          }
          var parts = sessions.chunks(id);
          if (parts.stream().anyMatch(p -> p.index() >= form.chunkCount()))
            throw new ApiException(409, "CAPTURE_UNEXPECTED_CHUNK");
          var present = new HashSet<Integer>();
          for (var part : parts) {
            if (!part.sha256().equals(hashes.get(part.index())))
              throw new ApiException(409, "CAPTURE_CHUNK_CONFLICT");
            if (part.generation() != null) present.add(part.index());
          }
          var missing =
              java.util.stream.IntStream.range(0, form.chunkCount())
                  .filter(i -> !present.contains(i))
                  .boxed()
                  .toList();
          if (!missing.isEmpty())
            return new Response(
                409,
                Map.of(
                    "code",
                    "CAPTURE_MISSING_CHUNKS",
                    "missingChunks",
                    missing,
                    "message",
                    "아직 도착하지 않은 촬영 묶음을 다시 올려 주세요."));
          if (!sessions.seal(id, form.chunkCount(), form.frameCount(), now))
            throw new ApiException(409, "CAPTURE_SESSION_NOT_OPEN");
          captures.createChunked(value, now);
          var job =
              jobs.create(actor, "ROOM_RECONSTRUCTION", "LISTING", listing, listing, id, null);
          captures.latest(id, job.id());
          return new Response(
              202,
              Map.of(
                  "captureId", id, "jobId", job.id(), "status", "COMPLETE", "pollAfterSeconds", 3));
        });
  }

  public void cancel(UUID actor, UUID listing, UUID id) {
    tx.executeWithoutResult(
        status -> {
          var value = session(actor, listing, id, true);
          if ("USER_CANCELLED".equals(value.cancelReason())) return;
          var now = clock.instant();
          open(value, now);
          if (sessions.cancel(id, "OPEN", "USER_CANCELLED", now))
            sessions.schedule(value, now, now);
        });
  }
}
