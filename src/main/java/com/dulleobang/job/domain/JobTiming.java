package com.dulleobang.job.domain;

import java.time.Duration;

public final class JobTiming {
  public static final Duration ATTEMPT_LIMIT = Duration.ofHours(2);
  public static final Duration QUEUE_LIMIT = Duration.ofHours(3);
  public static final Duration ROOM_ATTEMPT_LIMIT = Duration.ofHours(5);
  public static final Duration ROOM_QUEUE_LIMIT = Duration.ofHours(8);
  public static final Duration WORKER_LEASE = Duration.ofMinutes(2);

  public static Duration attemptLimit(String type) {
    return "ROOM_RECONSTRUCTION".equals(type) ? ROOM_ATTEMPT_LIMIT : ATTEMPT_LIMIT;
  }

  public static Duration queueLimit(String type) {
    return "ROOM_RECONSTRUCTION".equals(type) ? ROOM_QUEUE_LIMIT : QUEUE_LIMIT;
  }

  private JobTiming() {}
}
