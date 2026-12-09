ALTER TABLE listings ADD COLUMN capture_revision bigint NOT NULL DEFAULT 0;
CREATE TABLE capture_sessions (
    session_id uuid PRIMARY KEY,
    listing_id uuid NOT NULL REFERENCES listings ON DELETE CASCADE,
    owner_id uuid NOT NULL REFERENCES users ON DELETE CASCADE,
    revision bigint NOT NULL,
    status text NOT NULL CHECK (status IN ('OPEN','COMPLETE','PROCESSING','DONE','FAILED','CANCELLED','EXPIRED','SUPERSEDED')),
    updated_at timestamptz NOT NULL,
    last_grant_at timestamptz,
    closed_at timestamptz,
    chunk_count integer,
    frame_count integer,
    reserved_bytes bigint NOT NULL DEFAULT 0 CHECK (reserved_bytes BETWEEN 0 AND 6000000000),
    UNIQUE(listing_id,revision)
);
CREATE UNIQUE INDEX one_open_capture_session ON capture_sessions(listing_id) WHERE status='OPEN';
CREATE INDEX capture_sessions_clean ON capture_sessions(status, updated_at);
CREATE TABLE capture_chunks (
    session_id uuid REFERENCES capture_sessions ON DELETE CASCADE,
    chunk_index integer CHECK(chunk_index BETWEEN 0 AND 59),
    byte_size bigint NOT NULL CHECK(byte_size BETWEEN 1 AND 134217728),
    sha256 char(64) NOT NULL,
    generation bigint,
    PRIMARY KEY(session_id,chunk_index)
);
ALTER TABLE captures ALTER COLUMN session_id DROP NOT NULL,
    ADD COLUMN chunk_session_id uuid UNIQUE REFERENCES capture_sessions ON DELETE CASCADE,
    ADD COLUMN capture_revision bigint NOT NULL DEFAULT 0,
    ADD CHECK (num_nonnulls(session_id,chunk_session_id)=1);
ALTER TABLE ai_jobs ADD COLUMN chunk_session_id uuid REFERENCES capture_sessions ON DELETE CASCADE;
DROP INDEX one_active_job_per_target;
CREATE UNIQUE INDEX one_active_job_per_target ON ai_jobs(target_type,target_id)
    WHERE chunk_session_id IS NULL AND status IN ('QUEUED','RUNNING','RETRY_WAIT');
CREATE UNIQUE INDEX one_active_job_per_capture_session ON ai_jobs(chunk_session_id)
    WHERE chunk_session_id IS NOT NULL AND status IN ('QUEUED','RUNNING','RETRY_WAIT');
CREATE TABLE capture_prefix_deletions (
    session_id uuid PRIMARY KEY,
    listing_id uuid NOT NULL,
    available_at timestamptz NOT NULL,
    repeat_until timestamptz NOT NULL
);
CREATE FUNCTION enqueue_removed_capture_session() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO capture_prefix_deletions VALUES (OLD.session_id,OLD.listing_id,now(),now()+interval '7 days')
    ON CONFLICT (session_id) DO UPDATE SET available_at=LEAST(capture_prefix_deletions.available_at,EXCLUDED.available_at);
    RETURN OLD;
END;
$$;
CREATE TRIGGER capture_session_removed AFTER DELETE ON capture_sessions
    FOR EACH ROW EXECUTE FUNCTION enqueue_removed_capture_session();

CREATE TABLE gcs_asset_objects (
    file_id uuid PRIMARY KEY REFERENCES assets ON DELETE CASCADE,
    object_key text NOT NULL UNIQUE,
    generation bigint,
    updated_at timestamptz NOT NULL
);
CREATE TABLE gcs_asset_deletions (
    object_key text PRIMARY KEY,
    generation bigint,
    available_at timestamptz NOT NULL DEFAULT now()
);
CREATE FUNCTION enqueue_removed_gcs_asset() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO gcs_asset_deletions(object_key,generation) VALUES(OLD.object_key,OLD.generation)
    ON CONFLICT (object_key) DO NOTHING;
    RETURN OLD;
END;
$$;
CREATE TRIGGER gcs_asset_removed AFTER DELETE ON gcs_asset_objects
    FOR EACH ROW EXECUTE FUNCTION enqueue_removed_gcs_asset();
CREATE TABLE retired_room_results (
    listing_id uuid REFERENCES listings ON DELETE CASCADE,
    space_version integer,
    retired_at timestamptz NOT NULL,
    rollback boolean NOT NULL,
    PRIMARY KEY(listing_id,space_version)
);