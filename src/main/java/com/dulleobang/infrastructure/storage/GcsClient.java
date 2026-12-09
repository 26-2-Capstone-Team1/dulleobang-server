package com.dulleobang.infrastructure.storage;

import com.dulleobang.common.crypto.Hashes;
import com.dulleobang.common.exception.ApiException;
import com.dulleobang.common.json.StrictJson;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class GcsClient {
  public record Blob(String key, long generation, long byteSize, String crc32c) {}

  public record Grant(String url, String method, Map<String, String> headers, Instant expiresAt) {}

  private static final String HOST = "storage.googleapis.com";
  private static final ZoneId UTC = ZoneOffset.UTC;
  private static final DateTimeFormatter DAY =
      DateTimeFormatter.ofPattern("uuuuMMdd", Locale.ROOT).withZone(UTC);
  private static final DateTimeFormatter DATE =
      DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(UTC);
  private static final long MAX_ARTIFACT_BYTES = 256L * 1024 * 1024;
  private final String bucket;
  private final String signer;
  private final boolean enabled;
  private final GcsCredentials credentials;
  private final Clock clock;
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  public GcsClient(
      GcsCredentials credentials,
      Clock clock,
      @Value("${dulleobang.gcs.enabled:false}") boolean enabled,
      @Value("${dulleobang.gcs.bucket:dulleobang-capstone-files}") String bucket,
      @Value("${dulleobang.gcs.signer:}") String signer) {
    this.credentials = credentials;
    this.clock = clock;
    this.enabled = enabled;
    this.bucket = bucket;
    this.signer = signer;
    if (enabled && (!bucket.matches("[a-z0-9][a-z0-9._-]+") || !signer.matches("[^@ /]+@[^@ /]+")))
      throw new IllegalArgumentException("GCS requires a bucket and signing service account");
  }

  public boolean enabled() {
    return enabled;
  }

  public Grant resumable(String key, long byteSize, String crc32c) {
    if (!enabled) throw new ApiException(503, "GCS_NOT_CONFIGURED");
    var url =
        "https://"
            + HOST
            + "/upload/storage/v1/b/"
            + encode(bucket)
            + "/o?"
            + query(Map.of("uploadType", "resumable", "name", key, "ifGenerationMatch", "0"));
    var metadata = StrictJson.stringify(Map.of("contentType", "application/zip", "crc32c", crc32c));
    var request =
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + credentials.accessToken())
            .header("Content-Type", "application/json")
            .header("X-Upload-Content-Type", "application/zip")
            .header("X-Upload-Content-Length", Long.toString(byteSize))
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(metadata))
            .build();
    var response = send(request, HttpResponse.BodyHandlers.discarding());
    if (response.statusCode() == 412) throw new ApiException(409, "CAPTURE_CHUNK_ALREADY_UPLOADED");
    if (response.statusCode() != 200 && response.statusCode() != 201)
      throw new ApiException(503, "GCS_UNAVAILABLE");
    var location =
        response
            .headers()
            .firstValue("Location")
            .map(URI::create)
            .filter(uri -> "https".equals(uri.getScheme()) && HOST.equals(uri.getAuthority()))
            .orElseThrow(() -> new ApiException(503, "GCS_UNAVAILABLE"));
    return new Grant(
        location.toString(), "PUT", Map.of(), clock.instant().plus(Duration.ofDays(7)));
  }

  public Grant upload(String key, long size, String mime) {
    return sign(
        key,
        "PUT",
        Map.of(),
        Map.of(
            "content-type",
            mime,
            "x-goog-if-generation-match",
            "0",
            "x-goog-content-length-range",
            size + "," + size));
  }

  public Grant download(String key, long generation) {
    return sign(key, "GET", Map.of("generation", Long.toString(generation)), Map.of());
  }

  static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8)
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~");
  }

  private static String query(Map<String, String> params) {
    return params.entrySet().stream()
        .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
        .sorted()
        .collect(Collectors.joining("&"));
  }

  private Grant sign(
      String key, String method, Map<String, String> extra, Map<String, String> headers) {
    if (!enabled) throw new ApiException(503, "GCS_NOT_CONFIGURED");
    var now = clock.instant();
    String scope = DAY.format(now) + "/auto/storage/goog4_request";
    String path =
        "/"
            + bucket
            + "/"
            + Arrays.stream(key.split("/", -1))
                .map(GcsClient::encode)
                .collect(Collectors.joining("/"));
    var allHeaders = new TreeMap<>(headers);
    allHeaders.put("host", HOST);
    String signed = String.join(";", allHeaders.keySet());
    var params = new LinkedHashMap<>(extra);
    params.putAll(
        Map.of(
            "X-Goog-Algorithm",
            "GOOG4-RSA-SHA256",
            "X-Goog-Credential",
            signer + "/" + scope,
            "X-Goog-Date",
            DATE.format(now),
            "X-Goog-Expires",
            "900",
            "X-Goog-SignedHeaders",
            signed));
    String canonicalHeaders =
        allHeaders.entrySet().stream()
            .map(e -> e.getKey() + ":" + e.getValue() + "\n")
            .collect(Collectors.joining());
    String canonical =
        String.join(
            "\n", method, path, query(params), canonicalHeaders, signed, "UNSIGNED-PAYLOAD");
    String toSign =
        String.join(
            "\n",
            "GOOG4-RSA-SHA256",
            DATE.format(now),
            scope,
            Hashes.sha256(canonical.getBytes(StandardCharsets.UTF_8)));
    String url =
        "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/"
            + encode(signer)
            + ":signBlob";
    var signedBlob =
        json(
            request(
                url,
                "POST",
                StrictJson.stringify(
                    Map.of(
                        "payload",
                        Base64.getEncoder()
                            .encodeToString(toSign.getBytes(StandardCharsets.UTF_8))))),
            200);
    String signature =
        HexFormat.of()
            .formatHex(Base64.getDecoder().decode(signedBlob.path("signedBlob").asText()));
    return new Grant(
        "https://" + HOST + path + "?" + query(params) + "&X-Goog-Signature=" + signature,
        method,
        headers,
        now.plusSeconds(900));
  }

  private String objects() {
    return "https://" + HOST + "/storage/v1/b/" + encode(bucket) + "/o";
  }

  private String object(String key) {
    return objects() + "/" + encode(key);
  }

  public Optional<Blob> locate(String key) {
    var response = send(request(object(key), "GET", null), HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() == 404) return Optional.empty();
    return Optional.of(blob(key, checked(response, 200)));
  }

  private Blob blob(String key, JsonNode data) {
    return new Blob(
        key,
        data.path("generation").asLong(),
        data.path("size").asLong(),
        data.path("crc32c").asText());
  }

  public Optional<Blob> verifyChunk(String key, long size, String crc32c) {
    var found = locate(key);
    if (found.isEmpty()) return found;
    var object = found.orElseThrow();
    if (object.byteSize() != size || !crc32c.equals(object.crc32c())) {
      delete(object);
      throw new ApiException(422, "CHECKSUM_MISMATCH");
    }
    hold(object, true);
    return found;
  }

  public byte[] verifiedArtifact(Blob object, long expected, String sha) {
    if (expected != object.byteSize() || expected < 1 || expected > MAX_ARTIFACT_BYTES)
      throw new ApiException(422, "BYTE_SIZE_MISMATCH");
    String uri = object(object.key()) + "?alt=media&generation=" + object.generation();
    var response = send(request(uri, "GET", null), HttpResponse.BodyHandlers.ofInputStream());
    try (var stream = response.body()) {
      if (response.statusCode() != 200) throw new ApiException(503, "GCS_READ_UNAVAILABLE");
      byte[] raw = stream.readNBytes(Math.toIntExact(expected + 1));
      if (raw.length != expected || !Hashes.sha256(raw).equals(sha))
        throw new ApiException(422, "CHECKSUM_MISMATCH");
      return raw;
    } catch (IOException e) {
      throw new ApiException(503, "GCS_READ_UNAVAILABLE");
    }
  }

  public void hold(Blob blob, boolean active) {
    var reply =
        send(
            request(
                object(blob.key()) + "?ifGenerationMatch=" + blob.generation(),
                "PATCH",
                StrictJson.stringify(Map.of("temporaryHold", active))),
            HttpResponse.BodyHandlers.ofByteArray());
    if (reply.statusCode() == 404 || reply.statusCode() == 412) {
      if (active) throw new ApiException(409, "GCS_OBJECT_CHANGED");
      return;
    }
    checked(reply, 200);
  }

  public void delete(Blob blob) {
    hold(blob, false);
    var response =
        send(
            request(object(blob.key()) + "?ifGenerationMatch=" + blob.generation(), "DELETE", null),
            HttpResponse.BodyHandlers.discarding());
    if (!Set.of(204, 404, 412).contains(response.statusCode()))
      throw new ApiException(503, "GCS_DELETE_UNAVAILABLE");
  }

  public void deletePrefix(String prefix) {
    String page = "";
    do {
      var params = new LinkedHashMap<String, String>();
      params.put("prefix", prefix);
      if (!page.isEmpty()) params.put("pageToken", page);
      var result = json(request(objects() + "?" + query(params), "GET", null), 200);
      for (var item : result.path("items")) {
        String name = item.path("name").asText();
        if (!name.startsWith(prefix)) throw new ApiException(503, "GCS_DELETE_UNAVAILABLE");
        delete(blob(name, item));
      }
      page = result.path("nextPageToken").asText();
    } while (!page.isEmpty());
  }

  public void promote(Path file, String key, String mime) {
    try {
      var uri =
          URI.create(
              "https://"
                  + HOST
                  + "/upload/storage/v1/b/"
                  + encode(bucket)
                  + "/o?"
                  + query(Map.of("uploadType", "media", "name", key, "ifGenerationMatch", "0")));
      var req =
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + credentials.accessToken())
              .header("Content-Type", mime)
              .timeout(Duration.ofMinutes(5))
              .POST(HttpRequest.BodyPublishers.ofFile(file))
              .build();
      int status = send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
      if (status != 200 && status != 412) throw new ApiException(503, "GCS_WRITE_UNAVAILABLE");
    } catch (IOException e) {
      throw new ApiException(503, "GCS_WRITE_UNAVAILABLE");
    }
  }

  private HttpRequest request(String url, String method, String body) {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + credentials.accessToken())
            .timeout(Duration.ofSeconds(60));
    if (body != null) builder.header("Content-Type", "application/json");
    return builder
        .method(
            method,
            body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
    try {
      return http.send(request, handler);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "GCS_UNAVAILABLE");
    } catch (IOException e) {
      throw new ApiException(503, "GCS_UNAVAILABLE");
    }
  }

  private JsonNode checked(HttpResponse<byte[]> response, int status) {
    if (response.statusCode() != status) throw new ApiException(503, "GCS_UNAVAILABLE");
    return StrictJson.parse(response.body());
  }

  private JsonNode json(HttpRequest request, int status) {
    return checked(send(request, HttpResponse.BodyHandlers.ofByteArray()), status);
  }
}
