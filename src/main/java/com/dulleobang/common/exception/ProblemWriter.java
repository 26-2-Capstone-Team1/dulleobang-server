package com.dulleobang.common.exception;

import com.dulleobang.common.json.StrictJson;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class ProblemWriter {
  public ApiProblem body(HttpServletRequest request, int status, String code) {
    String id = (String) request.getAttribute("requestId");
    if (id == null) id = UUID.randomUUID().toString();
    return new ApiProblem(
        "urn:dulleobang:problem:" + code.toLowerCase(java.util.Locale.ROOT),
        HttpStatus.valueOf(status).getReasonPhrase(),
        status,
        switch (code) {
          case "CAPTURE_CHUNK_TOO_LARGE" -> "촬영 묶음은 128 MiB 이하로 나눠 주세요.";
          case "CAPTURE_CHUNK_LIMIT" -> "촬영 묶음은 최대 60개까지 올릴 수 있습니다.";
          case "CAPTURE_SESSION_TOO_LARGE" -> "촬영 한 건에 최대 6 GB까지 올릴 수 있습니다.";
          case "UPLOAD_SESSION_CANCELLED" -> "사용자가 취소한 촬영입니다.";
          case "CAPTURE_SUPERSEDED" -> "같은 매물에서 새 촬영을 시작해 이 촬영은 종료됐습니다.";
          case "CAPTURE_CHUNK_CONFLICT" -> "같은 촬영 묶음 번호에 다른 파일이 등록되어 있습니다.";
          case "CAPTURE_CHUNK_ALREADY_UPLOADED" -> "이미 업로드된 촬영 묶음입니다. 완료 상태를 확인해 주세요.";
          case "CAPTURE_SESSION_NOT_OPEN" -> "종료된 촬영 세션입니다. 새로 촬영해 주세요.";
          default -> code;
        },
        request.getRequestURI(),
        code,
        id,
        List.of());
  }

  public void write(
      HttpServletRequest request, HttpServletResponse response, int status, String code)
      throws IOException {
    ApiProblem problem = body(request, status, code);
    response.setStatus(status);
    response.setContentType("application/problem+json");
    response.setCharacterEncoding("UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Request-Id", problem.requestId());
    if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
    if (status == 429 || status == 503)
      response.setHeader(
          "Retry-After",
          status == 429 ? Long.toString(60 - java.time.Instant.now().getEpochSecond() % 60) : "1");
    response.getWriter().write(StrictJson.stringify(problem));
  }
}
