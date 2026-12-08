package com.tirestore.identityaccess.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmployeePersistenceTests extends JpaPersistenceTestSupport {

    @Test
    void validatesTheFlywaySchemaUsingRestrictedRuntimeCredentials() throws SQLException {
        var factory = context.getBean(EntityManagerFactory.class);
        assertThat(factory.getProperties()).containsEntry("hibernate.hbm2ddl.auto", "validate")
                .containsEntry("hibernate.default_schema", APPLICATION_SCHEMA);
        assertThat(factory.getMetamodel().entity(Employee.class).getName()).isEqualTo("Employee");
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo(RUNTIME_USER);

        try (Connection migrator = migratorConnection(); Connection runtime = runtimeConnection()) {
            assertThat(queryLong(migrator, """
                    SELECT count(*) FROM flyway_metadata.flyway_schema_history
                    WHERE success AND version IN ('1', '2', '3', '4', '5')
                    """)).isEqualTo(5);
            assertThat(queryString(migrator, """
                    SELECT to_regclass('identity_access.flyway_schema_history')::text
                    """)).isNull();
            assertPermissionDenied(() -> queryLong(runtime, "SELECT count(*) FROM flyway_metadata.flyway_schema_history"));
        }
    }

    @Test
    void persistsAnApplicationUuidWithOpaqueIdentityAndInitialDefaults() {
        String issuer = "https://employee.example.test";
        String subject = "employee|external-provider:42";
        Employee employee = new Employee(issuer, subject, "initial@example.test",
                "An", "Nguyen", null, null, null);
        assertThat(employee.getId()).isNull();

        transaction.executeWithoutResult(status -> {
            entityManager.persist(employee);
            entityManager.flush();
            assertThat(employee.getId()).isNotNull();
            assertThat(employee.getCreatedAt()).isNotNull().isEqualTo(employee.getUpdatedAt());
        });

        Employee loaded = entityManager.find(Employee.class, employee.getId());
        assertThat(loaded.getId()).isEqualTo(employee.getId());
        assertThat(loaded.getIdentityIssuer()).isEqualTo(issuer);
        assertThat(loaded.getIdentitySubject()).isEqualTo(subject);
        assertThat(loaded.getEmail()).isEqualTo("initial@example.test");
        assertThat(loaded.getFirstName()).isEqualTo("An");
        assertThat(loaded.getLastName()).isEqualTo("Nguyen");
        assertThat(loaded.getAccountStatus()).isEqualTo(EmployeeAccountStatus.PENDING_INVITATION);
        assertThat(loaded.getLifecycleVersion()).isZero();
        assertThat(loaded.getCreatedAt()).isEqualTo(employee.getCreatedAt());
        assertThat(loaded.getUpdatedAt()).isEqualTo(employee.getUpdatedAt());
        assertThat(loaded.getPhoneNumber()).isNull();
        assertThat(loaded.getEmployeeCode()).isNull();
        assertThat(loaded.getInvitationSentAt()).isNull();
        assertThat(loaded.getActivatedAt()).isNull();
        assertThat(loaded.getDeactivatedAt()).isNull();
        assertThat(loaded.getDeactivatedByEmployeeId()).isNull();
        assertThat(loaded.getCreatedByEmployeeId()).isNull();
        assertThat(jdbc.queryForObject("SELECT account_status FROM identity_access.employees WHERE id = ?",
                String.class, loaded.getId())).isEqualTo("PENDING_INVITATION");
    }

    @ParameterizedTest
    @EnumSource(value = EmployeeAccountStatus.class, names = {"ACTIVE", "INACTIVE"})
    void readsExistingLifecycleStateAndTimezoneAwareTimestamps(EmployeeAccountStatus accountStatus) {
        UUID actorId = persistEmployee("https://employee.example.test", "actor:" + accountStatus, null);
        UUID employeeId = jdbc.queryForObject("""
                INSERT INTO identity_access.employees (
                    identity_issuer, identity_subject, email, first_name, last_name, phone_number, employee_code,
                    account_status, lifecycle_version, invitation_sent_at, activated_at, deactivated_at,
                    deactivated_by_employee_id, created_by_employee_id
                ) VALUES (?, ?, ?, 'An', 'Nguyen', '+84123456789', ?, ?, 4294967296,
                    TIMESTAMPTZ '2026-12-01 08:00:00+07', TIMESTAMPTZ '2026-12-02 08:00:00+07',
                    TIMESTAMPTZ '2026-12-03 08:00:00+07', ?, ?
                ) RETURNING id
                """, UUID.class, "https://employee.example.test", "existing:" + accountStatus,
                accountStatus + "@example.test", "EMP-" + accountStatus, accountStatus.name(), actorId, actorId);

        Employee loaded = entityManager.find(Employee.class, employeeId);
        assertThat(loaded.getAccountStatus()).isEqualTo(accountStatus);
        assertThat(loaded.getLifecycleVersion()).isEqualTo(4_294_967_296L);
        assertThat(loaded.getPhoneNumber()).isEqualTo("+84123456789");
        assertThat(loaded.getEmployeeCode()).isEqualTo("EMP-" + accountStatus);
        assertThat(loaded.getInvitationSentAt()).isEqualTo(Instant.parse("2026-12-01T01:00:00Z"));
        assertThat(loaded.getActivatedAt()).isEqualTo(Instant.parse("2026-12-02T01:00:00Z"));
        assertThat(loaded.getDeactivatedAt()).isEqualTo(Instant.parse("2026-12-03T01:00:00Z"));
        assertThat(loaded.getDeactivatedByEmployeeId()).isEqualTo(actorId);
        assertThat(loaded.getCreatedByEmployeeId()).isEqualTo(actorId);
    }

    @Test
    void rejectsDuplicateIssuerAndSubjectWithDifferentEmails() {
        String issuer = "https://employee.example.test";
        String subject = "same-issuer/same-subject";
        persistEmployee(issuer, subject, null);

        ConstraintViolationException duplicate = assertThrows(ConstraintViolationException.class,
                () -> transaction.executeWithoutResult(status -> {
                    entityManager.persist(new Employee(issuer, subject, "duplicate@example.test",
                            "An", "Nguyen", null, null, null));
                    entityManager.flush();
                }));
        assertThat(duplicate.getConstraintName()).isEqualTo("uq_employees_oidc_identity");
    }
}
