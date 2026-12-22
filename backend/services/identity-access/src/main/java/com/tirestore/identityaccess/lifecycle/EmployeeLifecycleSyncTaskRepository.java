package com.tirestore.identityaccess.lifecycle;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EmployeeLifecycleSyncTaskRepository extends Repository<EmployeeLifecycleSyncTask, UUID> {

    <S extends EmployeeLifecycleSyncTask> S save(S task);

    Optional<EmployeeLifecycleSyncTask> findById(UUID id);

    /**
     * The caller must keep its transaction open until it finishes using the row locks.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT *
            FROM identity_access.employee_lifecycle_sync_tasks
            WHERE status = 'PENDING'
              AND next_retry_at <= statement_timestamp()
              AND (lease_expires_at IS NULL OR lease_expires_at <= statement_timestamp())
            ORDER BY next_retry_at, id
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<EmployeeLifecycleSyncTask> lockEligiblePendingTasks(@Param("batchSize") int batchSize);

    /**
     * Run in the lifecycle transition transaction. Flush pending changes and clear managed
     * entities so callers reading tasks again see the bulk update and its version increment.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE identity_access.employee_lifecycle_sync_tasks
            SET status = 'SUPERSEDED',
                task_version = task_version + 1,
                updated_at = clock_timestamp()
            WHERE employee_id = :employeeId
              AND expected_lifecycle_version < :lifecycleVersion
              AND status = 'PENDING'
            """, nativeQuery = true)
    int supersedeOlderPendingTasks(@Param("employeeId") UUID employeeId,
                                   @Param("lifecycleVersion") long lifecycleVersion);
}
