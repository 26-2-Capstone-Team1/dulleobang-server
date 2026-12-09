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
        code,
        request.getRequestURI(),
        switch (code) {
          case "CAPTURE_CHUNK_TOO_LARGE" -> "촬영 묶음은 128 MiB 이하로 나눠 주세요.";
          case "CAPTURE_CHUNK_LIMIT" -> "촬영 묶음은 최대 60개까지 올릴 수 있습니다.";
          case "CAPTURE_SESSION_TOO_LARGE" -> "촬영 한 건에 최대 6 GB까지 올릴 수 있습니다.";
          case "CAPTURE_SESSION_NOT_OPEN" -> "종료된 촬영 세션입니다. 새로 촬영해 주세요.";
          default -> code;
        },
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
