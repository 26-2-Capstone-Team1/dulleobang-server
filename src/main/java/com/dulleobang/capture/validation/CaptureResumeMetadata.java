package com.dulleobang.capture.validation;

import com.dulleobang.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;

final class CaptureResumeMetadata {
  private CaptureResumeMetadata() {}

  static void validate(JsonNode meta, JsonNode poses) {
    if (!meta.has("resumed")) return;
    var resumes = meta.path("resumed");
    if (!resumes.isArray() || resumes.size() >= poses.size()) throw invalid();
    var ids = new HashSet<Long>();
    for (int i = 1; i < poses.size(); i++)
      ids.add(CaptureCoordinates.integer(poses.get(i).path("frameId")));
    long last = -1;
    for (var boundary : resumes) {
      var frame = boundary.path("atFrame");
      if (!boundary.isObject()
          || boundary.size() != 1
          || !frame.isIntegralNumber()
          || !frame.canConvertToLong()
          || frame.longValue() <= last
          || !ids.contains(frame.longValue())) throw invalid();
      last = frame.longValue();
    }
  }

  private static ApiException invalid() {
    return new ApiException(422, "INVALID_RESUME_METADATA");
  }
}
