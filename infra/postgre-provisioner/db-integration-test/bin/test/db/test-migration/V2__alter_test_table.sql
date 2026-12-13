ALTER TABLE "${applicationSchema}".migration_test_records
ADD COLUMN description TEXT;

UPDATE "${applicationSchema}".migration_test_records
SET description = 'migrated'
WHERE id = 1;