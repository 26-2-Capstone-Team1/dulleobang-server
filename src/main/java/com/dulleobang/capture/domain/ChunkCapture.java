package com.dulleobang.capture.domain;

import java.time.Instant;
import java.util.UUID;

public final class ChunkCapture {
  public static final int MAX_CHUNKS = 60;
  public static final long MAX_CHUNK_BYTES = 128L * 1024 * 1024;
  public static final long MAX_SESSION_BYTES = 6_000_000_000L;

  private ChunkCapture() {}

  public record Session(
      UUID id,
      UUID listing,
      UUID owner,
      long revision,
      String status,
      Instant updated,
      Integer chunkCount,
      Integer frameCount,
      long reservedBytes,
      String cancelReason) {}

  public record Part(int index, long byteSize, String sha256, String crc32c, Long generation) {}

  public record Finish(int chunkCount, int frameCount, java.util.List<ExpectedPart> chunks) {}

  public record ExpectedPart(int index, String sha256) {}

  public static String prefix(UUID listing, UUID session) {
    return "captures/" + listing + "/" + session + "/";
  }

  public static String key(UUID listing, UUID session, int index) {
    return prefix(listing, session) + String.format(java.util.Locale.ROOT, "chunk-%04d.zip", index);
  }
}
