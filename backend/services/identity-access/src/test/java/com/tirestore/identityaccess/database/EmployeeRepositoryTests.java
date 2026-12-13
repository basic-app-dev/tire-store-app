package com.tirestore.identityaccess.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.IllegalTransactionStateException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmployeeRepositoryTests extends JpaPersistenceTestSupport {

    @Test
    void findsAnEmployeeByApplicationUuidAndReturnsEmptyForMissingUuid() {
        UUID id = persistEmployee("https://employee.example.test", "lookup-id", null);
        assertThat(repository().findById(id)).map(Employee::getId).contains(id);
        assertThat(repository().findById(UUID.randomUUID())).isEmpty();
    }

    @Test
    void resolvesTheSameOpaqueSubjectSeparatelyUnderDifferentIssuers() {
        String subject = "federated|employee:123";
        String issuer = "https://employee.example.test";
        String otherIssuer = "https://other-employee.example.test";
        UUID id = persistEmployee(issuer, subject, null);
        UUID otherId = persistEmployee(otherIssuer, subject, null);

        assertThat(repository().findByIdentityIssuerAndIdentitySubject(issuer, subject))
                .map(Employee::getId).contains(id);
        assertThat(repository().findByIdentityIssuerAndIdentitySubject(otherIssuer, subject))
                .map(Employee::getId).contains(otherId);
        assertThat(repository().findByIdentityIssuerAndIdentitySubject(issuer, "missing")).isEmpty();
    }

    @Test
    void findsByEmployeeCodeWithoutMatchingEmployeesWhoHaveNoCode() {
        String issuer = "https://employee.example.test";
        UUID id = persistEmployee(issuer, "lookup-by-code", "EMP-LOOKUP");
        persistEmployee(issuer, "null-code-first", null);
        persistEmployee(issuer, "null-code-second", null);

        assertThat(repository().findByEmployeeCode("EMP-LOOKUP")).map(Employee::getId).contains(id);
        assertThat(repository().findByEmployeeCode("EMP-MISSING")).isEmpty();
        assertThat(repository().findByEmployeeCode(null)).isEmpty();
    }

    @Test
    void requiresAnExistingTransactionToAcquireTheLock() {
        assertThrows(IllegalTransactionStateException.class, () -> repository().findByIdForUpdate(UUID.randomUUID()));
    }

    @Test
    void holdsAPostgresForUpdateLockUntilTheCallerTransactionEnds() throws SQLException {
        UUID id = persistEmployee("https://employee.example.test", "locked-row", null);
        try (Connection contender = runtimeConnection();
             var keyShare = contender.prepareStatement("SELECT id FROM identity_access.employees WHERE id = ? FOR KEY SHARE")) {
            contender.setAutoCommit(false);
            execute(contender, "SET LOCAL lock_timeout = '500ms'");
            keyShare.setObject(1, id);

            transaction.executeWithoutResult(status -> {
                assertThat(repository().findByIdForUpdate(id)).map(Employee::getId).contains(id);
                // KEY SHARE conflicts with FOR UPDATE, whereas weaker row locks let it proceed.
                SQLException blocked = assertThrows(SQLException.class, keyShare::executeQuery);
                assertThat(blocked.getSQLState()).isEqualTo("55P03");
            });

            contender.rollback();
            execute(contender, "SET LOCAL lock_timeout = '500ms'");
            try (var result = keyShare.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getObject("id", UUID.class)).isEqualTo(id);
            }
            contender.commit();
        }
    }

    private EmployeeRepository repository() {
        return context.getBean(EmployeeRepository.class);
    }
}
