package verification;

import static com.dulleobang.capture.domain.ChunkCapture.MAX_CHUNK_BYTES;
import static com.dulleobang.capture.domain.ChunkCapture.prefix;

import com.dulleobang.DulleobangApplication;
import com.dulleobang.auth.service.JwtTokenIssuer;
import com.dulleobang.capture.service.ChunkCaptureCleanup;
import com.dulleobang.common.exception.ApiException;
import com.dulleobang.common.json.StrictJson;
import com.dulleobang.infrastructure.storage.GcsClient;
import com.dulleobang.infrastructure.storage.GcsCredentials;
import com.dulleobang.job.repository.JobRepository;
import com.dulleobang.job.service.JobAccessService;
import com.dulleobang.job.service.JobInputService;
import com.dulleobang.space.repository.SpaceResultRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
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
  private static final String RESERVE = json(Map.of("byteSize", 512, "sha256", HASH));
  private static final String FINISH =
      json(
          Map.of(
              "chunkCount",
              1,
              "frameCount",
              12,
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
    volatile String objectHash;

    FakeGcs(GcsCredentials credentials, Clock clock) {
      super(credentials, clock, false, "", "", "");
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public Grant resumable(String key) {
      return new Grant(
          "https://storage.googleapis.com/test/" + key,
          "POST",
          Map.of("x-goog-resumable", "start", "x-goog-if-generation-match", "0"),
          Instant.now().plusSeconds(900));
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
    public Optional<Blob> verifyChunk(String key, long bytes, String sha) {
      if (objectHash == null) return Optional.empty();
      if (!sha.equals(objectHash)) {
        objectHash = null;
        throw new ApiException(422, "CHECKSUM_MISMATCH");
      }
      return Optional.of(new Blob(key, 42, bytes));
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
    return call("POST", path, token, null, key).expect(201).path("sessionId").asText();
  }

  UUID finish(String path, FakeGcs gcs) throws Exception {
    call("POST", path + "/chunks/0", RESERVE).expect(200);
    gcs.objectHash = HASH;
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
            "{\"byteSize\":18446744073709551617,\"sha256\":\"" + HASH + "\"}")
        .expect(413);
    var pending = call("POST", original + "/complete", FINISH).expect(409);
    require(pending.path("missingChunks").path(0).asInt(-1) == 0, "missing chunk absent");
    var grant = call("POST", original + "/chunks/0", RESERVE).expect(200);
    require(grant.path("method").asText().equals("POST"), "wrong resumable method");
    call("POST", original + "/chunks/0", RESERVE).expect(200);
    call("POST", original + "/chunks/0", RESERVE.replace(HASH, OTHER)).expect(409);
    call("PUT", original + "/chunks/0/complete", null).expect(409);
    gcs.objectHash = OTHER;
    call("PUT", original + "/chunks/0/complete", null).expect(422);
    require(gcs.objectHash == null, "bad generation wasn't deleted");
    gcs.objectHash = HASH;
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
              assignment.path("captureSession").path("frameCount").asInt() == 12,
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
    call("POST", path + "/" + replaced + "/chunks/0", RESERVE).expect(409);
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
        db.queryForObject(
                "SELECT current_space_version FROM listings WHERE listing_id=?",
                Integer.class,
                listing)
            == 1,
        "new captures cleared the published space");

    String quota = path + "/" + start(path, UUID.randomUUID().toString());
    String full = json(Map.of("byteSize", MAX_CHUNK_BYTES, "sha256", HASH));
    for (int index = 0; index < 44; index++)
      call("POST", quota + "/chunks/" + index, full).expect(200);
    call("POST", quota + "/chunks/44", full).expect(413);
    cleanup.clean();
  }

  public static void main(String[] args) throws Exception {
    try (var context =
        new SpringApplicationBuilder(DulleobangApplication.class, FakeStorageConfig.class)
            .run("--server.port=0", "--dulleobang.scheduler.enabled=false")) {
      var db = context.getBean(JdbcTemplate.class);
      var issuer = context.getBean(JwtTokenIssuer.class);
      var listing = UUID.randomUUID();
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
        if (i == 0)
          db.update("INSERT INTO listings(listing_id,owner_id) VALUES (?,?)", listing, user);
      }
      int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
      new ChunkCaptureProbe(port, tokens[0], tokens[1])
          .sessions(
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
      System.out.println("CHUNK_CAPTURE_PROBE=OK");
    }
  }
}
