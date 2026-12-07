CREATE TABLE "${applicationSchema}".migration_test_records (
    id BIGINT PRIMARY KEY,
    name TEXT NOT NULL
);

INSERT INTO "${applicationSchema}".migration_test_records (
    id,
    name
)
VALUES (
    1,
    'initial'
);