package verification;

import static com.dulleobang.capture.domain.ChunkCapture.MAX_CHUNK_BYTES;
import static com.dulleobang.capture.domain.ChunkCapture.prefix;

import com.dulleobang.DulleobangApplication;
import com.dulleobang.auth.service.JwtTokenIssuer;
import com.dulleobang.capture.service.ChunkCaptureCleanup;
import com.dulleobang.capture.validation.CaptureCoordinates;
import com.dulleobang.common.json.StrictJson;
import com.dulleobang.infrastructure.capture.CaptureZipReader;
import com.dulleobang.infrastructure.storage.GcsClient;
import com.dulleobang.infrastructure.storage.GcsCredentials;
import com.dulleobang.job.mapper.ArtifactMapper;
import com.dulleobang.job.repository.JobArtifactRepository;
import com.dulleobang.job.repository.JobRepository;
import com.dulleobang.job.repository.WorkerQueueRepository;
import com.dulleobang.job.service.JobAccessService;
import com.dulleobang.job.service.JobInputService;
import com.dulleobang.job.service.JobLeaseService;
import com.dulleobang.space.repository.SpaceResultRepository;
import com.dulleobang.upload.repository.UploadRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs against a disposable PostgreSQL with fake GCS, exercising the production HTTP entry points.
 */
public final class ChunkCaptureProbe {
  private static final String HASH = "a".repeat(64);
  private static final String OTHER = "b".repeat(64);
  private static final int FRAME_COUNT = 2000;
  private static final int LEGACY_FRAME_COUNT = 3813;
  private static final String CRC = "AAAAAA==";
  private static final String OTHER_CRC = "AAAAAQ==";
  private static final String RESERVE =
      json(Map.of("byteSize", 512, "sha256", HASH, "crc32c", CRC));
  private static final String FINISH =
      json(
          Map.of(
              "chunkCount",
              1,
              "frameCount",
              FRAME_COUNT,
              "chunks",
              List.of(Map.of("index", 0, "sha256", HASH))));
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @Configuration(proxyBeanMethods = false)
  static class FakeStorageConfig {
    @Bean
    @Primary
    FakeGcs fakeGcs(GcsCredentials credentials, Clock clock) {
      return new FakeGcs(credentials, clock);
    }
  }

  static final class FakeGcs extends GcsClient {
    final Set<String> deleted = ConcurrentHashMap.newKeySet();
    volatile String objectCrc;

    FakeGcs(GcsCredentials credentials, Clock clock) {
      super(credentials, clock, false, "", "");
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public Grant resumable(String key, long bytes, String crc32c) {
      require(bytes > 0 && CRC.equals(crc32c), "reservation did not pass size and CRC to GCS");
      return new Grant(
          "https://storage.googleapis.com/test/" + key + "?upload_id=probe",
          "PUT",
          Map.of(),
          Instant.now().plusSeconds(7 * 86400));
    }

    @Override
    public Grant download(String key, long generation) {
      return new Grant(
          "https://storage.googleapis.com/test/" + key + "?generation=" + generation,
          "GET",
          Map.of(),
          Instant.now().plusSeconds(900));
    }

    @Override
    public Optional<Blob> locate(String key) {
      return objectCrc == null ? Optional.empty() : Optional.of(new Blob(key, 42, 512, objectCrc));
    }

    @Override
    public void hold(Blob blob, boolean active) {
      require(active && CRC.equals(blob.crc32c()), "invalid checksum was held");
    }

    @Override
    public void delete(Blob blob) {
      objectCrc = null;
    }

    @Override
    public void deletePrefix(String key) {
      deleted.add(key);
    }
  }

  record Response(int status, JsonNode body) {
    JsonNode expect(int code) {
      require(status == code, "expected HTTP " + code + ", got " + status + ": " + body);
      return body;
    }
  }

  private final String base;
  private final String token;
  private final String outsider;

  ChunkCaptureProbe(int port, String token, String outsider) {
    this.base = "http://127.0.0.1:" + port;
    this.token = token;
    this.outsider = outsider;
  }

  static String json(Object value) {
    return StrictJson.stringify(value);
  }

  static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  Response call(String method, String path, String actor, String body, String key)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + actor);
    if (key != null) request.header("Idempotency-Key", key);
    if (body != null) request.header("Content-Type", "application/json");
    var response =
        HTTP.send(
            request
                .method(
                    method,
                    body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    return new Response(
        response.statusCode(),
        response.body().isEmpty() ? null : StrictJson.parse(response.body()));
  }

  Response call(String method, String path, String body) throws Exception {
    return call(method, path, token, body, null);
  }

  String start(String path, String key) throws Exception {
    var response = call("POST", path, token, null, key).expect(201);
    require(response.path("maxFrameCount").asInt() == FRAME_COUNT, "wrong session frame limit");
    return response.path("sessionId").asText();
  }

  UUID finish(String path, FakeGcs gcs) throws Exception {
    call("POST", path + "/chunks/0", RESERVE).expect(200);
    gcs.objectCrc = CRC;
    call("PUT", path + "/chunks/0/complete", null).expect(200);
    return UUID.fromString(
        call("POST", path + "/complete", FINISH).expect(202).path("jobId").asText());
  }

  void sessions(
      String path,
      UUID listing,
      FakeGcs gcs,
      JdbcTemplate db,
      JobRepository jobs,
      JobInputService input,
      SpaceResultRepository spaces,
      JobAccessService access,
      TransactionTemplate tx,
      ChunkCaptureCleanup cleanup)
      throws Exception {
    String key = UUID.randomUUID().toString();
    String first = start(path, key);
    require(first.equals(start(path, key)), "same idempotency key changed session");
    var original = path + "/" + first;
    call("GET", original, outsider, null, null).expect(403);
    call("POST", original + "/chunks/0", outsider, RESERVE, null).expect(403);
    call("POST", original + "/chunks/60", RESERVE).expect(413);
    call(
            "POST",
            original + "/chunks/0",
            "{\"byteSize\":18446744073709551617,\"sha256\":\""
                + HASH
                + "\",\"crc32c\":\""
                + CRC
                + "\"}")
        .expect(413);
    var pending = call("POST", original + "/complete", FINISH).expect(409);
    require(pending.path("missingChunks").path(0).asInt(-1) == 0, "missing chunk absent");
    var grant = call("POST", original + "/chunks/0", RESERVE).expect(200);
    require(
        grant.path("method").asText().equals("PUT")
            && grant.path("url").asText().contains("upload_id"),
        "wrong resumable method");
    call("POST", original + "/chunks/0", RESERVE).expect(200);
    require(
        call("POST", original + "/chunks/0", RESERVE.replace(HASH, OTHER))
            .expect(409)
            .path("code")
            .asText()
            .equals("CAPTURE_CHUNK_CONFLICT"),
        "hash conflict was not identified");
    call("POST", original + "/chunks/0", RESERVE.replace(CRC, OTHER_CRC)).expect(409);
    call("POST", original + "/complete", FINISH.replace("2000", "2001")).expect(422);
    call("PUT", original + "/chunks/0/complete", null).expect(409);
    gcs.objectCrc = OTHER_CRC;
    call("PUT", original + "/chunks/0/complete", null).expect(422);
    require(gcs.objectCrc == null, "bad generation wasn't deleted");
    gcs.objectCrc = CRC;
    call("PUT", original + "/chunks/0/complete", null).expect(200);

    UUID earlierJob;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      Callable<Response> request =
          () -> {
            start.await();
            return call("POST", original + "/complete", FINISH);
          };
      var a = pool.submit(request);
      var b = pool.submit(request);
      start.countDown();
      var responses = List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
      require(
          responses.stream().map(Response::status).sorted().toList().equals(List.of(200, 202)),
          "concurrent finish");
      earlierJob = UUID.fromString(responses.getFirst().body().path("jobId").asText());
      require(
          earlierJob.toString().equals(responses.getLast().body().path("jobId").asText()),
          "duplicate job");
    }
    require(
        db.queryForObject(
                "SELECT count(*) FROM ai_jobs WHERE chunk_session_id=?",
                Integer.class,
                UUID.fromString(first))
            == 1,
        "duplicate row");
    call("PUT", original + "/chunks/0/complete", null).expect(200);
    require(
        call("GET", "/api/captures/" + first, null)
            .expect(200)
            .path("captureSessionId")
            .asText()
            .equals(first),
        "capture lookup did not expose the session");

    String next = start(path, UUID.randomUUID().toString());
    String latest = path + "/" + next;
    UUID latestJob = finish(latest, gcs);
    cleanup.clean();
    require(!gcs.deleted.contains(prefix(listing, UUID.fromString(next))), "active input deleted");
    tx.executeWithoutResult(
        status -> {
          var job = access.get(latestJob, true);
          jobs.claim(latestJob, "test", "a".repeat(64), Instant.now());
          var assignment = StrictJson.parse(json(input.input(job)));
          require(
              assignment.path("captureSession").path("frameCount").asInt() == FRAME_COUNT,
              "manifest missing");
          require(
              assignment
                  .path("chunkDownloads")
                  .path(0)
                  .path("url")
                  .asText()
                  .endsWith("?generation=42"),
              "generation missing");
          require(spaces.currentCapture(job.captureId()), "newest capture isn't current");
          spaces.space(listing, 1, StrictJson.parse("{}"), Instant.now());
          jobs.terminal(
              latestJob,
              "COMPLETED",
              StrictJson.parse(
                  json(Map.of("resourceType", "SPACE", "resourceId", listing, "version", 1))),
              Instant.now());
        });
    tx.executeWithoutResult(
        status -> {
          var job = access.get(earlierJob, true);
          jobs.claim(earlierJob, "test", "b".repeat(64), Instant.now());
          require(!spaces.currentCapture(job.captureId()), "out-of-order capture can publish");
          jobs.terminal(earlierJob, "COMPLETED", null, Instant.now());
        });
    require(
        call("GET", latest, null).expect(200).path("status").asText().equals("DONE"),
        "latest not done");
    require(
        call("GET", original, null).expect(200).path("status").asText().equals("SUPERSEDED"),
        "older not superseded");

    String failed = path + "/" + start(path, UUID.randomUUID().toString());
    UUID failedJob = finish(failed, gcs);
    tx.executeWithoutResult(
        status -> {
          access.get(failedJob, true);
          jobs.claim(failedJob, "test", "c".repeat(64), Instant.now());
          jobs.fail(
              failedJob,
              "DEPENDENCY_UNAVAILABLE",
              "retry",
              true,
              true,
              Instant.now(),
              Instant.now());
        });
    require(
        call("GET", failed, null).expect(200).path("status").asText().equals("PROCESSING"),
        "retry changed session backwards");
    tx.executeWithoutResult(
        status -> {
          access.get(failedJob, true);
          jobs.fail(
              failedJob, "INVALID_INPUT", "retake", false, false, Instant.now(), Instant.now());
        });
    require(
        call("GET", failed, null).expect(200).path("status").asText().equals("FAILED"),
        "failed job did not close session");
    require(
        db.queryForObject(
                "SELECT current_space_version FROM listings WHERE listing_id=?",
                Integer.class,
                listing)
            == 1,
        "failed job removed previous space");

    String replaced = start(path, UUID.randomUUID().toString());
    String expiring = start(path, UUID.randomUUID().toString());
    require(
        call("POST", path + "/" + replaced + "/chunks/0", RESERVE)
            .expect(409)
            .path("code")
            .asText()
            .equals("CAPTURE_SUPERSEDED"),
        "replacement not identified");
    db.update(
        "UPDATE capture_sessions SET updated_at=? WHERE session_id=?",
        Timestamp.from(Instant.now().minusSeconds(90_000)),
        UUID.fromString(expiring));
    cleanup.clean();
    require(
        call("GET", path + "/" + expiring, null)
            .expect(200)
            .path("status")
            .asText()
            .equals("EXPIRED"),
        "session did not expire");
    require(
        gcs.deleted.containsAll(
            List.of(
                prefix(listing, UUID.fromString(replaced)),
                prefix(listing, UUID.fromString(expiring)))),
        "closed captures were not cleaned");
    String cancel = path + "/" + start(path, UUID.randomUUID().toString());
    call("DELETE", cancel, null).expect(204);
    call("DELETE", cancel, null).expect(204);
    require(
        call("PUT", cancel + "/chunks/0/complete", null)
            .expect(409)
            .path("code")
            .asText()
            .equals("UPLOAD_SESSION_CANCELLED"),
        "cancellation not identified");
    require(
        db.queryForObject(
                "SELECT current_space_version FROM listings WHERE listing_id=?",
                Integer.class,
                listing)
            == 1,
        "new captures cleared the published space");

    String quota = path + "/" + start(path, UUID.randomUUID().toString());
    String full = json(Map.of("byteSize", MAX_CHUNK_BYTES, "sha256", HASH, "crc32c", CRC));
    for (int index = 0; index < 44; index++)
      call("POST", quota + "/chunks/" + index, full).expect(200);
    call("POST", quota + "/chunks/44", full).expect(413);
    cleanup.clean();
  }

  UUID draft(JdbcTemplate db) throws Exception {
    String key = UUID.randomUUID().toString();
    String drafts = "/api/listings/drafts";
    var draft = call("POST", drafts, token, null, key).expect(201);
    String id = draft.path("listingId").asText();
    require(
        call("POST", drafts, token, null, key).expect(201).path("listingId").asText().equals(id),
        "draft duplicated");
    require(draft.path("status").asText().equals("DRAFT"), "not a draft");
    String path = "/api/listings/" + id;
    var view = call("GET", path, null).expect(200);
    require(
        view.path("area").isNull()
            && view.path("price").isNull()
            && view.path("location").isNull()
            && view.path("roomType").isNull(),
        "draft contains placeholder values");
    call("GET", path, outsider, null, null).expect(404);
    require(
        db.queryForObject(
            "SELECT rental_options IS NULL FROM listings WHERE listing_id=?",
            Boolean.class,
            UUID.fromString(id)),
        "draft stored placeholder options");
    return UUID.fromString(id);
  }

  void jobDeadlines(ConfigurableApplicationContext context, UUID listing) throws Exception {
    var db = context.getBean(JdbcTemplate.class);
    var path = "/api/listings/" + listing + "/capture-sessions";
    UUID id = finish(path + "/" + start(path, UUID.randomUUID().toString()), context.getBean(FakeGcs.class));
    var jobs = context.getBean(JobRepository.class);
    var queue = context.getBean(WorkerQueueRepository.class);
    var lease = context.getBean(JobLeaseService.class);
    var artifacts = context.getBean(JobArtifactRepository.class);
    var now = Instant.now();
    var earlier = Timestamp.from(now.minus(Duration.ofHours(4)));
    db.update("UPDATE ai_jobs SET created_at=?,due_at=? WHERE job_id=?", earlier, earlier, id);
    db.update("INSERT INTO job_queue(job_id,available_at) VALUES (?,?)", id, earlier);
    require(queue.due(now, 20, true).stream().anyMatch(row -> id.equals(row.get("jobId"))),
        "four-hour-old room job missing from queue");
    require(queue.due(now.plus(Duration.ofHours(4)), 20, true).stream()
        .noneMatch(row -> id.equals(row.get("jobId"))), "eight-hour room job still visible");
    var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    tx.executeWithoutResult(status -> {
      String token = lease.claim(jobs.find(id, true).orElseThrow(), "probe", "probe");
      db.update("UPDATE ai_jobs SET attempt_started_at=? WHERE job_id=?", earlier, id);
      var running = jobs.find(id, false).orElseThrow();
      lease.require(running, "probe", token);
      var file = ArtifactMapper.file(running, StrictJson.parse(json(Map.of(
          "clientFileId", UUID.randomUUID(), "role", "SCENE", "contentType", "application/octet-stream",
          "format", "DULLEOBANG_GS_PLY_V1", "byteSize", 10, "sha256", HASH))), 0, now);
      context.getBean(UploadRepository.class).add(file);
      artifacts.link(file.id(), id, running.attempt());
      require(artifacts.putAllowed(file.id(), now), "room result rejected after four hours");
      db.update("UPDATE ai_jobs SET attempt_started_at=? WHERE job_id=?",
          Timestamp.from(now.minus(Duration.ofHours(5)).minusSeconds(1)), id);
      require(!artifacts.putAllowed(file.id(), now), "room result accepted after five hours");
    });
  }

  void fillDraft(JdbcTemplate db) throws Exception {
    UUID id = draft(db);
    String path = "/api/listings/" + id;
    var payload =
        json(
            Map.of(
                "location",
                "Test Road 1",
                "latitude",
                37.5,
                "longitude",
                127,
                "dealType",
                "MONTHLY",
                "price",
                Map.of("deposit", 100, "monthly", 30),
                "area",
                85,
                "roomType",
                "ONE_ROOM",
                "rentalOptions",
                List.of()));
    var patch =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .header("If-Match", "\"1\"")
            .method("PATCH", HttpRequest.BodyPublishers.ofString(payload))
            .build();
    var response = HTTP.send(patch, HttpResponse.BodyHandlers.ofString());
    var view = new Response(response.statusCode(), StrictJson.parse(response.body())).expect(200);
    require(
        view.path("area").asInt() == 85 && view.path("price").path("monthly").asInt() == 30,
        "draft values were not saved");
    require(call("GET", path, outsider, null, null).expect(404).isObject(), "draft was public");
  }

  static void legacyZip(CaptureZipReader validator) throws Exception {
    var path = Files.createTempFile("dulleobang-room-3813", ".zip");
    try {
      var poses =
          IntStream.range(0, LEGACY_FRAME_COUNT)
              .mapToObj(
                  i ->
                      Map.of(
                          "frameId",
                          i,
                          "ts",
                          i / 24.0,
                          "tracking",
                          "normal",
                          "width",
                          32,
                          "height",
                          24,
                          "K",
                          List.of(12, 0, 0, 0, 12, 0, 16, 12, 1),
                          "T_wc",
                          CaptureCoordinates.identity()))
              .toList();
      var meta =
          Map.of(
              "captureId",
              UUID.randomUUID(),
              "kind",
              "room",
              "arSdk",
              "ARKit",
              "coordinate",
              "arkit_world; meters; y-up; right-handed",
              "frameCount",
              LEGACY_FRAME_COUNT,
              "imageOrientation",
              "sensor_native_landscape (not rotated; K matches the JPG)",
              "createdAt",
              "2026-12-09T00:00:00Z",
              "colorSize",
              List.of(32, 24),
              "resumed",
              List.of(Map.of("atFrame", 1840)));
      try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
        zipEntry(zip, "meta.json", json(meta).getBytes(StandardCharsets.UTF_8));
        zipEntry(zip, "poses.json", json(poses).getBytes(StandardCharsets.UTF_8));
        var buffer = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
            new java.awt.image.BufferedImage(32, 24, java.awt.image.BufferedImage.TYPE_INT_RGB),
            "jpeg",
            buffer);
        byte[] image = buffer.toByteArray();
        for (int index = 0; index < LEGACY_FRAME_COUNT; index++) {
          zipEntry(zip, "frames/" + index + ".jpg", image);
          zipEntry(zip, "extras/" + index + ".txt", new byte[] {1});
        }
      }
      try (var prepared = validator.prepare(path, true)) {
        require(prepared.files().size() == LEGACY_FRAME_COUNT + 1, "large room ZIP lost frames");
      }
    } finally {
      Files.deleteIfExists(path);
    }
  }

  private static void zipEntry(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
    zip.putNextEntry(new ZipEntry(name));
    zip.write(bytes);
    zip.closeEntry();
  }

  public static void main(String[] args) throws Exception {
    try (var context =
        new SpringApplicationBuilder(DulleobangApplication.class, FakeStorageConfig.class)
            .run("--server.port=0", "--dulleobang.scheduler.enabled=false")) {
      var db = context.getBean(JdbcTemplate.class);
      var issuer = context.getBean(JwtTokenIssuer.class);
      String[] tokens = new String[2];
      for (int i = 0; i < tokens.length; i++) {
        UUID user = UUID.randomUUID(), session = UUID.randomUUID();
        db.update("INSERT INTO users(user_id,display_name) VALUES (?,?)", user, "Capture probe");
        db.update(
            "INSERT INTO sessions(id,user_id,expires_at) VALUES (?,?,?)",
            session,
            user,
            Timestamp.from(Instant.now().plusSeconds(3600)));
        tokens[i] = issuer.access(user, session);
      }
      int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
      var probe = new ChunkCaptureProbe(port, tokens[0], tokens[1]);
      var listing = probe.draft(db);
      probe.fillDraft(db);
      legacyZip(context.getBean(CaptureZipReader.class));
      probe.sessions(
          "/api/listings/" + listing + "/capture-sessions",
          listing,
          context.getBean(FakeGcs.class),
          db,
          context.getBean(JobRepository.class),
          context.getBean(JobInputService.class),
          context.getBean(SpaceResultRepository.class),
          context.getBean(JobAccessService.class),
          new TransactionTemplate(context.getBean(PlatformTransactionManager.class)),
          context.getBean(ChunkCaptureCleanup.class));
      probe.jobDeadlines(context, listing);
      System.out.println("CHUNK_CAPTURE_PROBE=OK");
    }
  }
}
