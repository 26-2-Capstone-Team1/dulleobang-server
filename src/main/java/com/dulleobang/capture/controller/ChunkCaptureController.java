package com.dulleobang.capture.controller;

import com.dulleobang.capture.domain.ChunkCapture.Finish;
import com.dulleobang.capture.service.ChunkCaptureService;
import com.dulleobang.common.contract.HttpResponses;
import com.dulleobang.common.contract.JsonInput;
import com.dulleobang.common.exception.ApiException;
import com.dulleobang.common.json.StrictJson;
import java.security.Principal;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/listings/{listing}/capture-sessions")
public class ChunkCaptureController {
  private final ChunkCaptureService sessions;
  private final JsonInput input;

  public ChunkCaptureController(ChunkCaptureService sessions, JsonInput input) {
    this.sessions = sessions;
    this.input = input;
  }

  private UUID actor(Principal actor) {
    return UUID.fromString(actor.getName());
  }

  @PostMapping
  public ResponseEntity<String> start(
      Principal actor,
      @PathVariable UUID listing,
      @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    return HttpResponses.stored(
        sessions.start(
            actor(actor), listing, "/api/listings/" + listing + "/capture-sessions", key));
  }

  @GetMapping("/{sid}")
  public Map<String, Object> get(
      Principal actor, @PathVariable UUID listing, @PathVariable UUID sid) {
    return sessions.get(actor(actor), listing, sid);
  }

  @PostMapping("/{sid}/chunks/{index}")
  public ResponseEntity<Map<String, Object>> grant(
      Principal actor,
      @PathVariable UUID listing,
      @PathVariable UUID sid,
      @PathVariable int index,
      @RequestBody(required = false) byte[] body,
      @RequestHeader(value = "Content-Type", required = false) String type) {
    var request = input.readMobile(body, type, "CaptureChunkReservation");
    var size = request.path("byteSize");
    if (!size.canConvertToLong()) throw new ApiException(413, "CAPTURE_CHUNK_TOO_LARGE");
    return ResponseEntity.ok()
        .header("Cache-Control", "no-store")
        .body(
            sessions.grant(
                actor(actor),
                listing,
                sid,
                index,
                size.longValue(),
                request.path("sha256").asText(),
                request.path("crc32c").asText()));
  }

  @PutMapping("/{sid}/chunks/{index}/complete")
  public Map<String, Object> chunk(
      Principal actor,
      @PathVariable UUID listing,
      @PathVariable UUID sid,
      @PathVariable int index) {
    return sessions.completeChunk(actor(actor), listing, sid, index);
  }

  @PostMapping("/{sid}/complete")
  public ResponseEntity<Map<String, Object>> seal(
      Principal actor,
      @PathVariable UUID listing,
      @PathVariable UUID sid,
      @RequestBody(required = false) byte[] body,
      @RequestHeader(value = "Content-Type", required = false) String type) {
    var form = StrictJson.bind(input.readMobile(body, type, "CaptureSessionFinish"), Finish.class);
    var result = sessions.finish(actor(actor), listing, sid, form);
    return ResponseEntity.status(result.status()).body(result.body());
  }

  @DeleteMapping("/{sid}")
  public ResponseEntity<Void> cancel(
      Principal actor, @PathVariable UUID listing, @PathVariable UUID sid) {
    sessions.cancel(actor(actor), listing, sid);
    return ResponseEntity.noContent().build();
  }
}
