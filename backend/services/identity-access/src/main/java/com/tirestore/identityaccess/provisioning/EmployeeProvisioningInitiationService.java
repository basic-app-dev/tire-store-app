package com.tirestore.identityaccess.provisioning;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard;
import com.tirestore.identityaccess.employee.role.GlobalRole;
import com.tirestore.identityaccess.employee.role.StoreRole;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Internal ACT-IDN-008 TX 1 workflow. Wire it when the authoritative Store Management client is available. */
public final class EmployeeProvisioningInitiationService {

    private static final Duration TERMINAL_RETENTION = Duration.ofDays(90);
    private static final String IDEMPOTENCY_CONSTRAINT = "uq_emp_provisioning_idempotency";
    private static final String ACTIVE_EMAIL_CONSTRAINT = "uq_active_provisioning_email";

    private final EmployeeAuthorizationGuard authorization;
    private final EmployeeProvisioningAttemptRepository attempts;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final StoreValidation storeValidation;

    public EmployeeProvisioningInitiationService(EmployeeAuthorizationGuard authorization,
            EmployeeProvisioningAttemptRepository attempts, JdbcClient jdbc,
            PlatformTransactionManager transactionManager, StoreValidation storeValidation) {
        this.authorization = authorization;
        this.attempts = attempts;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.storeValidation = Objects.requireNonNull(storeValidation);
    }

    /** The caller ID must come from trusted server-side resolution of an authenticated employee. */
    public EmployeeProvisioningResponse initiate(UUID callerId, String idempotencyKeyHeader,
            EmployeeProvisioningRequest request) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Provisioning initiation requires a non-transactional caller");
        }
        UUID key = ProvisioningIdempotencyKey.parse(idempotencyKeyHeader);
        String requestHash = request.requestHash();

        var replay = transaction.execute(status -> authorizeAndFindReplay(callerId, key, request, requestHash));
        if (replay.isPresent()) {
            return replay.get();
        }
        if (request.storeId() != null && !storeValidation.isActive(request.storeId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target store does not exist or is inactive");
        }

        try {
            return transaction.execute(status -> authorizeAndFindReplay(callerId, key, request, requestHash)
                    .orElseGet(() -> insertPending(callerId, key, request, requestHash)));
        } catch (DataIntegrityViolationException failure) {
            if (!(failure.getCause() instanceof ConstraintViolationException violation)
                    || !"23505".equals(violation.getSQLState())) {
                throw failure;
            }
            String constraint = violation.getConstraintName();
            boolean activeEmailCollision = ACTIVE_EMAIL_CONSTRAINT.equals(constraint);
            if (!activeEmailCollision && !IDEMPOTENCY_CONSTRAINT.equals(constraint)) {
                throw failure;
            }

            // The write has rolled back. The winning row may also have hit the email index first.
            var winner = transaction.execute(status -> authorizeAndFindReplay(callerId, key, request, requestHash));
            if (winner.isPresent()) {
                return winner.get();
            }
            if (activeEmailCollision) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "An active provisioning attempt exists for this email");
            }
            throw failure;
        }
    }

    private Optional<EmployeeProvisioningResponse> authorizeAndFindReplay(UUID callerId, UUID key,
            EmployeeProvisioningRequest request, String requestHash) {
        switch (request.roleName()) {
            case "shop_worker" -> authorization.requireInitialStoreRole(callerId, request.storeId(), StoreRole.SHOP_WORKER);
            case "store_manager" -> authorization.requireInitialStoreRole(callerId, request.storeId(), StoreRole.STORE_MANAGER);
            case "super_admin" -> authorization.requireInitialGlobalRole(callerId, GlobalRole.SUPER_ADMIN);
            default -> throw new IllegalArgumentException("Unsupported provisioning role");
        }
        return attempts.findByRequestingEmployeeIdAndIdempotencyKey(callerId, key).map(attempt -> {
            if (!attempt.getRequestHash().equals(requestHash)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
            }
            return response(attempt);
        });
    }

    private EmployeeProvisioningResponse insertPending(UUID callerId, UUID key, EmployeeProvisioningRequest request,
            String requestHash) {
        var now = jdbc.sql("SELECT statement_timestamp()")
                .query((row, number) -> row.getObject(1, OffsetDateTime.class).toInstant()).single();
        var attempt = new EmployeeProvisioningAttempt(callerId, key, requestHash,
                request.email(), request.firstName(), request.lastName(), request.phoneNumber(), request.employeeCode(),
                request.roleName(), request.storeId(), now.plus(TERMINAL_RETENTION), now, now);
        attempts.insert(attempt);
        return response(attempt);
    }

    private static EmployeeProvisioningResponse response(EmployeeProvisioningAttempt attempt) {
        return new EmployeeProvisioningResponse(attempt.getId(), attempt.getStatus().name(), attempt.getEmployeeId());
    }

    @FunctionalInterface
    public interface StoreValidation {

        /** Return true only for a verified active store. Throw if the authoritative check cannot be completed. */
        boolean isActive(UUID storeId);
    }
}
