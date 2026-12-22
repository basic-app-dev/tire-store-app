package com.tirestore.identityaccess.bootstrap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class InitialSuperAdminBootstrapLock {

    private final JdbcTemplate jdbcTemplate;

    public InitialSuperAdminBootstrapLock(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Acquires the global lock before the identity lock. The caller keeps the same
     * transaction open for both locks, the bootstrap and identity checks, and the writes.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void acquire() {
        jdbcTemplate.execute("""
                SELECT pg_catalog.pg_advisory_xact_lock(
                    pg_catalog.hashtextextended('identity-access:initial-super-admin-bootstrap', 0))
                """);
    }
}
