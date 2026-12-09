package com.dulleobang.job.repository;

import com.dulleobang.job.domain.JobTiming;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class WorkerQueueRepository {
  private final JdbcTemplate jdbc;

  public WorkerQueueRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public List<Map<String, Object>> due(Instant now, int limit, boolean chunked) {
    return jdbc.query(
        "SELECT j.job_id,j.type,j.chunk_session_id,s.reserved_bytes,COALESCE(a.byte_size,0) AS"
            + " archive_bytes FROM job_queue q JOIN ai_jobs j USING(job_id) LEFT JOIN"
            + " capture_sessions s ON s.session_id=j.chunk_session_id LEFT JOIN captures c ON"
            + " c.capture_id=j.capture_id LEFT JOIN assets a ON a.file_id=c.archive_file_id WHERE"
            + " q.available_at<=? AND j.due_at<=? AND j.status IN ('QUEUED','RETRY_WAIT') AND"
            + " j.attempt_no<3 AND (j.status='RETRY_WAIT' OR j.created_at>"
            + " CASE WHEN j.type='ROOM_RECONSTRUCTION' THEN ?::timestamptz ELSE ?::timestamptz END) AND"
            + " (j.chunk_session_id IS NULL OR ?) ORDER BY q.available_at,q.job_id LIMIT ?",
        (rs, n) -> {
          var row = new LinkedHashMap<String, Object>();
          row.put("jobId", rs.getObject(1, UUID.class));
          row.put("type", rs.getString(2));
          if (chunked) {
            boolean newInput = rs.getObject("chunk_session_id") != null;
            row.put("inputByteSize", rs.getLong(newInput ? "reserved_bytes" : "archive_bytes"));
            row.put("chunked", newInput);
          }
          return row;
        },
        java.sql.Timestamp.from(now),
        java.sql.Timestamp.from(now),
        java.sql.Timestamp.from(now.minus(JobTiming.ROOM_QUEUE_LIMIT)),
        java.sql.Timestamp.from(now.minus(JobTiming.QUEUE_LIMIT)),
        chunked,
        limit);
  }
}
