CREATE TABLE store_management.isolation_location (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    label TEXT NOT NULL UNIQUE,
    location GEOGRAPHY(POINT, 4326) NOT NULL
);

CREATE INDEX isolation_location_gist ON store_management.isolation_location USING GIST (location);

CREATE TABLE store_management.isolation_bay_hold (
    bay_id BIGINT NOT NULL,
    booked_period TSTZRANGE NOT NULL,
    CONSTRAINT isolation_bay_no_overlap EXCLUDE USING GIST (bay_id WITH =, booked_period WITH &&)
);

-- Exercise unqualified PostGIS function lookup on Flyway's migrator connection.
SELECT ST_SRID(ST_SetSRID(ST_MakePoint(0, 0), 4326)::geography);
