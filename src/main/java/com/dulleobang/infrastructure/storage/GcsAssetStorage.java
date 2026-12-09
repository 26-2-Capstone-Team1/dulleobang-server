package com.dulleobang.infrastructure.storage;

import com.dulleobang.common.exception.ApiException;
import com.dulleobang.upload.domain.AssetFile;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class GcsAssetStorage implements AssetStorage {
  public record Location(String key, Long generation) {}

  private final LocalAssetStorage local;
  private final GcsClient gcs;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public GcsAssetStorage(LocalAssetStorage local, GcsClient gcs, JdbcTemplate jdbc, Clock clock) {
    this.local = local;
    this.gcs = gcs;
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Optional<Location> location(UUID file) {
    return jdbc
        .query(
            "SELECT object_key,generation FROM gcs_asset_objects WHERE file_id=?",
            (rs, n) -> new Location(rs.getString(1), rs.getObject(2, Long.class)),
            file)
        .stream()
        .findFirst();
  }

  public void plan(AssetFile file, UUID job, int attempt) {
    if (!gcs.enabled()) return;
    jdbc.update(
        """
        INSERT INTO gcs_asset_objects(file_id,object_key,updated_at) VALUES(?,?,?)
        ON CONFLICT (file_id) DO NOTHING
        """,
        file.id(),
        "results/jobs/" + job + "/" + attempt + "/" + file.id(),
        Timestamp.from(clock.instant()));
  }

  public GcsClient.Grant grant(AssetFile file, Location location, String method) {
    if (method.equals("PUT"))
      return gcs.upload(location.key(), file.byteSize(), file.contentType());
    if (location.generation() == null) throw new ApiException(409, "UPLOAD_INCOMPLETE");
    return gcs.download(location.key(), location.generation());
  }

  /**
   * Read an asset by its recorded provider; deduplicated local files use the original SHA store.
   */
  public byte[] read(AssetFile file) {
    var location = location(file.id());
    if (location.isEmpty()) return local.read(file.sha256(), file.byteSize());
    return verified(file, location.orElseThrow());
  }

  public byte[] verified(AssetFile file, Location location) {
    var blob =
        gcs.locate(location.key()).orElseThrow(() -> new ApiException(409, "UPLOAD_INCOMPLETE"));
    if (location.generation() != null && location.generation() != blob.generation())
      throw new ApiException(409, "GCS_OBJECT_CHANGED");
    byte[] data = gcs.verifiedArtifact(blob, file.byteSize(), file.sha256());
    if (location.generation() == null) {
      jdbc.update(
          "UPDATE gcs_asset_objects SET generation=?,updated_at=? WHERE file_id=? AND generation IS"
              + " NULL",
          blob.generation(),
          Timestamp.from(clock.instant()),
          file.id());
      jdbc.update("UPDATE assets SET stored=TRUE WHERE file_id=?", file.id());
    }
    return data;
  }

  private String contentKey(String sha) {
    if (!sha.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid content hash");
    return "results/blobs/" + sha;
  }

  public Staged stage(InputStream input, long expected, String sha) {
    return local.stage(input, expected, sha);
  }

  public void promote(Staged staged, String sha) {
    gcs.promote(staged.path(), contentKey(sha), "application/octet-stream");
  }

  public byte[] read(String sha, long expected) {
    var blob =
        gcs.locate(contentKey(sha)).orElseThrow(() -> new ApiException(409, "UPLOAD_INCOMPLETE"));
    return gcs.verifiedArtifact(blob, expected, sha);
  }

  public boolean exists(String sha) {
    return gcs.locate(contentKey(sha)).isPresent();
  }
}
