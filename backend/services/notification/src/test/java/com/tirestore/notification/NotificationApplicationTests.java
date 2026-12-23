package com.tirestore.notification;

import com.tirestore.notification.database.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationApplicationTests {
	@Test
	void contextLoads() throws Exception {
		try (var database = DatabaseTestSupport.start();
				var context = database.startDevelopmentContext(true)) {
			assertTrue(context.isActive());
			database.assertRuntimeDataSource(context);
			assertEquals("notification_migrator", database.queryAsAdmin("""
					SELECT installed_by FROM flyway_metadata.flyway_schema_history
					WHERE version = '2' AND success
					"""));
			assertEquals("true", database.queryAsAdmin("""
					SELECT (to_regclass('notification.persistence_pending_probe') IS NOT NULL)::text
					"""));
		}
	}
}
