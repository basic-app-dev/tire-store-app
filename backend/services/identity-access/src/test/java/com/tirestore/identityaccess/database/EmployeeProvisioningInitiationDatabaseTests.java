package com.tirestore.identityaccess.database;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttempt;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttemptRepository;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningInitiationService;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningInitiationService.StoreValidation;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningRequest;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.INACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.PENDING_INVITATION;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.role.StoreRole.STORE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmployeeProvisioningInitiationDatabaseTests extends AuthorizationDatabaseTestSupport {

    private final UUID store = UUID.randomUUID();

    @BeforeEach
    void deletePreviousAttempts() {
        jdbc.update("DELETE FROM identity_access.employee_provisioning_attempts");
    }

    @Test
    void commitsPendingSnapshotAndMakesItImmediatelyRecoverable() {
        UUID admin = employee(ACTIVE);
        grantSuperAdmin(admin);
        UUID key = UUID.randomUUID();
        var request = request("manager@example.test", "store_manager", store);
        var service = service(checkedStore -> {
            assertThat(checkedStore).isEqualTo(store);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(attemptCount()).isZero();
            return true;
        });

        var result = service.initiate(admin, key.toString(), request);

        assertThat(result.attemptId()).isNotNull();
        assertThat(result.status()).isEqualTo("PENDING");
        assertThat(result.employeeId()).isNull();
        assertThat(attempts().findByRequestingEmployeeIdAndIdempotencyKey(admin, key)).hasValueSatisfying(attempt -> {
            assertThat(attempt.getId()).isEqualTo(result.attemptId());
            assertThat(attempt.getRequestHash()).isEqualTo(request.requestHash());
            assertThat(attempt.getTargetEmail()).isEqualTo(request.email());
            assertThat(attempt.getTargetFirstName()).isEqualTo(request.firstName());
            assertThat(attempt.getTargetLastName()).isEqualTo(request.lastName());
            assertThat(attempt.getTargetPhoneNumber()).isEqualTo(request.phoneNumber());
            assertThat(attempt.getTargetEmployeeCode()).isEqualTo(request.employeeCode());
            assertThat(attempt.getRequestedRoleName()).isEqualTo(request.roleName());
            assertThat(attempt.getRequestedStoreId()).isEqualTo(store);
            assertThat(attempt.getKeycloakProvisioningCorrelationId()).isNotNull();
            assertThat(attempt.getKeycloakIssuer()).isNull();
            assertThat(attempt.getKeycloakSubject()).isNull();
            assertThat(attempt.getNextRetryAt()).isEqualTo(attempt.getCreatedAt());
            assertThat(attempt.getExpiresAt()).isEqualTo(attempt.getCreatedAt().plus(Duration.ofDays(90)));
            assertThat(attempt.getWorkerOwner()).isNull();
            assertThat(attempt.getLeaseExpiresAt()).isNull();
        });
        List<EmployeeProvisioningAttempt> recoverable = transaction.execute(status -> attempts().lockRecoverableAttempts(10));
        assertThat(recoverable).extracting(EmployeeProvisioningAttempt::getId).containsExactly(result.attemptId());
    }

    @Test
    void replaysPersistedStatusAndRejectsAChangedPayloadBeforeStoreValidation() {
        UUID caller = storeManager();
        String key = UUID.randomUUID().toString();
        var request = request("employee@example.test", "shop_worker", store);
        var pending = service(ignored -> true).initiate(caller, key, request);
        var service = service(EmployeeProvisioningInitiationDatabaseTests::unexpectedStoreValidation);

        assertThat(service.initiate(caller, key, request)).isEqualTo(pending);
        assertThatThrownBy(() -> service.initiate(caller, key, request("changed@example.test", "shop_worker", store)))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode().value()).isEqualTo(422);
                    assertThat(error.getReason()).isEqualTo("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
                });

        UUID provisioned = employee(PENDING_INVITATION);
        jdbc.update("""
                UPDATE identity_access.employee_provisioning_attempts SET status = 'COMPLETED', employee_id = ?
                WHERE id = ?
                """, provisioned, pending.attemptId());
        assertThat(service.initiate(caller, key, request))
                .isEqualTo(new EmployeeProvisioningResponse(pending.attemptId(), "COMPLETED", provisioned));

        deactivate(caller);
        denied(FORBIDDEN, () -> service.initiate(caller, key, request));
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void deniesInactiveCallersAndStoreManagersOutsideTheirAuthority() {
        UUID manager = storeManager();
        UUID inactive = employee(INACTIVE);
        grantStoreRole(inactive, store, STORE_MANAGER);
        String key = UUID.randomUUID().toString();
        var service = service(EmployeeProvisioningInitiationDatabaseTests::unexpectedStoreValidation);
        String email = "employee@example.test";

        denied(FORBIDDEN, () -> service.initiate(inactive, key, request(email, "shop_worker", store)));
        denied(FORBIDDEN, () -> service.initiate(manager, key, request(email, "shop_worker", UUID.randomUUID())));
        denied(FORBIDDEN, () -> service.initiate(manager, key, request(email, "store_manager", store)));
        denied(FORBIDDEN, () -> service.initiate(manager, key, request(email, "super_admin", null)));
        assertThat(attemptCount()).isZero();
    }

    @Test
    void scopesTheSameKeyToEachRequesterAndOmitsStoreValidationForGlobalRoles() {
        UUID first = employee(ACTIVE);
        UUID second = employee(ACTIVE);
        grantSuperAdmin(first);
        grantSuperAdmin(second);
        String key = UUID.randomUUID().toString();
        var service = service(EmployeeProvisioningInitiationDatabaseTests::unexpectedStoreValidation);

        var firstResult = service.initiate(first, key, request("first@example.test", "super_admin", null));
        var secondResult = service.initiate(second, key, request("second@example.test", "super_admin", null));

        assertThat(firstResult.attemptId()).isNotEqualTo(secondResult.attemptId());
        assertThat(attemptCount()).isEqualTo(2);
    }

    @Test
    void failsClosedForInactiveOrUnverifiedStores() {
        UUID caller = storeManager();
        String key = UUID.randomUUID().toString();
        var request = request("employee@example.test", "shop_worker", store);

        assertThatThrownBy(() -> service(ignored -> false).initiate(caller, key, request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        var unavailable = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        assertThatThrownBy(() -> service(ignored -> { throw unavailable; }).initiate(caller, key, request))
                .isSameAs(unavailable);
        assertThat(attemptCount()).isZero();
    }

    @Test
    void rejectsCallsFromAnOpenTransaction() {
        UUID caller = storeManager();
        var service = service(EmployeeProvisioningInitiationDatabaseTests::unexpectedStoreValidation);

        assertThatThrownBy(() -> transaction.execute(status -> service.initiate(caller, UUID.randomUUID().toString(),
                request("employee@example.test", "shop_worker", store))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(attemptCount()).isZero();
    }

    @Test
    void revalidatesStoreManagerAuthorityAfterTheStoreCall() {
        UUID caller = employee(ACTIVE);
        UUID assignment = grantStoreRole(caller, store, STORE_MANAGER);
        var service = service(ignored -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            revokeStoreRole(assignment);
            return true;
        });

        denied(FORBIDDEN, () -> service.initiate(caller, UUID.randomUUID().toString(),
                request("employee@example.test", "shop_worker", store)));
        assertThat(attemptCount()).isZero();
    }

    @Test
    void concurrentMatchingKeysReturnTheSameCommittedAttempt() throws Exception {
        UUID caller = storeManager();
        String key = UUID.randomUUID().toString();
        var request = request("employee@example.test", "shop_worker", store);
        var service = service(racingValidation());

        var results = race(() -> service.initiate(caller, key, request), () -> service.initiate(caller, key, request));

        assertThat(results.getFirst().get()).isEqualTo(results.getLast().get());
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void concurrentCaseInsensitiveEmailCollisionReturnsConflictAcrossRequesters() throws Exception {
        UUID first = storeManager();
        UUID second = storeManager();
        String key = UUID.randomUUID().toString();
        var service = service(racingValidation());

        var results = race(
                () -> service.initiate(first, key, request("Employee@example.test", "shop_worker", store)),
                () -> service.initiate(second, key, request("employee@EXAMPLE.TEST", "shop_worker", store)));

        int successes = 0;
        for (var result : results) {
            try {
                assertThat(result.get().attemptId()).isNotNull();
                successes++;
            } catch (ExecutionException collision) {
                assertThat(collision.getCause()).isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
            }
        }
        assertThat(successes).isEqualTo(1);
        assertThat(attemptCount()).isEqualTo(1);
    }

    private UUID storeManager() {
        UUID caller = employee(ACTIVE);
        grantStoreRole(caller, store, STORE_MANAGER);
        return caller;
    }

    private int attemptCount() {
        return jdbc.queryForObject("SELECT count(*) FROM identity_access.employee_provisioning_attempts", Integer.class);
    }

    private EmployeeProvisioningAttemptRepository attempts() {
        return context.getBean(EmployeeProvisioningAttemptRepository.class);
    }

    private EmployeeProvisioningInitiationService service(StoreValidation validator) {
        return new EmployeeProvisioningInitiationService(context.getBean(EmployeeAuthorizationGuard.class), attempts(),
                context.getBean(JdbcClient.class), context.getBean(PlatformTransactionManager.class), validator);
    }

    private static EmployeeProvisioningRequest request(String email, String role, UUID store) {
        return new EmployeeProvisioningRequest(email, "Test", "Employee", "555-0100", "EMP-42", role, store);
    }

    private static boolean unexpectedStoreValidation(UUID store) {
        throw new AssertionError("Unexpected store lookup for " + store);
    }

    private static StoreValidation racingValidation() {
        var barrier = new CyclicBarrier(2);
        return store -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            try {
                barrier.await(10, TimeUnit.SECONDS);
                return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for both store validations", interrupted);
            } catch (BrokenBarrierException | TimeoutException failed) {
                throw new AssertionError("Both requests must reach store validation before either writes", failed);
            }
        };
    }

    private static List<Future<EmployeeProvisioningResponse>> race(Callable<EmployeeProvisioningResponse> first,
            Callable<EmployeeProvisioningResponse> second) throws InterruptedException {
        try (var executor = Executors.newFixedThreadPool(2)) {
            return executor.invokeAll(List.of(first, second), 20, TimeUnit.SECONDS);
        }
    }
}
