package com.dulleobang.capture.domain;

public final class CaptureLimits {
  public static final int MIN_ROOM_FRAMES = 30;
  public static final int MAX_ROOM_FRAMES = 6000;
  public static final int MAX_CAPTURE_SESSION_FRAMES = 2000;
  public static final int MAX_FURNITURE_FRAMES = 300;
  public static final long MAX_ROOM_ZIP_BYTES = 3L * 1024 * 1024 * 1024;
  public static final long MAX_FURNITURE_ZIP_BYTES = 2L * 1024 * 1024 * 1024;
  public static final int MAX_ROOM_ZIP_ENTRIES = 20_000;

  private CaptureLimits() {}
}
