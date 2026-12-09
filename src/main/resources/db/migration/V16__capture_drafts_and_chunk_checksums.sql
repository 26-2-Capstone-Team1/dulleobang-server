ALTER TABLE capture_sessions ADD COLUMN cancel_reason text
    CHECK (cancel_reason IS NULL OR
        (cancel_reason IN ('USER_CANCELLED','REPLACED','LISTING_DELETED') AND status='CANCELLED'));
ALTER TABLE capture_chunks ADD COLUMN crc32c text
    CHECK (crc32c ~ '^[A-Za-z0-9+/]{5}[AQgw]==$');

ALTER TABLE listings
    ALTER COLUMN road_address DROP NOT NULL,
    ALTER COLUMN latitude DROP NOT NULL,
    ALTER COLUMN longitude DROP NOT NULL,
    ALTER COLUMN lease_type DROP NOT NULL,
    ALTER COLUMN deposit DROP NOT NULL,
    ALTER COLUMN monthly_rent DROP NOT NULL,
    ALTER COLUMN exclusive_area DROP NOT NULL,
    ALTER COLUMN room_type DROP NOT NULL,
    ALTER COLUMN rental_options DROP NOT NULL;
