package com.dulleobang.infrastructure.storage;

import com.dulleobang.common.exception.ApiException;
import com.dulleobang.common.json.StrictJson;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import org.springframework.stereotype.Component;

@Component
public class GcsCredentials {
  private static final String METADATA =
      "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/";
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
  private String accessToken;
  private Instant refreshAt = Instant.EPOCH;

  public synchronized String accessToken() {
    if (Instant.now().isAfter(refreshAt)) {
      var body = StrictJson.parse(metadata("token"));
      accessToken = body.path("access_token").asText();
      if (accessToken.isBlank()) throw new ApiException(503, "GCS_AUTH_UNAVAILABLE");
      refreshAt = Instant.now().plusSeconds(Math.max(0, body.path("expires_in").asLong() - 60));
    }
    return accessToken;
  }

  public String identity(String audience) {
    return new String(
        metadata("identity?audience=" + GcsClient.encode(audience) + "&format=full"),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  private byte[] metadata(String query) {
    try {
      var request =
          HttpRequest.newBuilder(URI.create(METADATA + query))
              .header("Metadata-Flavor", "Google")
              .timeout(Duration.ofSeconds(5))
              .GET()
              .build();
      var result = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
      if (result.statusCode() == 200) return result.body();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.io.IOException e) {
      // Metadata errors are reported without token or request details.
    }
    throw new ApiException(503, "GCS_AUTH_UNAVAILABLE");
  }
}
