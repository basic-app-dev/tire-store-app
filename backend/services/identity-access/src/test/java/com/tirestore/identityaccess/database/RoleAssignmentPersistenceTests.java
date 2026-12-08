package com.tirestore.identityaccess.database;

import java.util.UUID;

import com.tirestore.identityaccess.employee.role.GlobalRole;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignment;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoleAssignmentPersistenceTests extends JpaPersistenceTestSupport {

    @Test
    void savesStoreRolesAndFindsOnlyActiveAssignmentsForTheRequestedEmployeeOrStore() {
        var repository = context.getBean(StoreRoleAssignmentRepository.class);
        String issuer = "https://employee.example.test";
        UUID employee = persistEmployee(issuer, "store-employee", null);
        UUID otherEmployee = persistEmployee(issuer, "other-store-employee", null);
        UUID store = UUID.randomUUID();
        UUID otherStore = UUID.randomUUID();

        var original = repository.save(new StoreRoleAssignment(employee, store, StoreRole.SHOP_WORKER, otherEmployee));
        var manager = repository.save(new StoreRoleAssignment(otherEmployee, store, StoreRole.STORE_MANAGER, null));
        var elsewhere = repository.save(new StoreRoleAssignment(employee, otherStore, StoreRole.SHOP_WORKER, null));
        var loaded = repository.findById(original.getId()).orElseThrow();
        assertThat(loaded.getEmployeeId()).isEqualTo(employee);
        assertThat(loaded.getStoreId()).isEqualTo(store);
        assertThat(loaded.getRole()).isEqualTo(StoreRole.SHOP_WORKER);
        assertThat(loaded.isActive()).isTrue();
        assertThat(loaded.getAssignedAt()).isNotNull();
        assertThat(loaded.getAssignedByEmployeeId()).isEqualTo(otherEmployee);
        assertThat(loaded.getRevokedAt()).isNull();
        assertThat(loaded.getRevokedByEmployeeId()).isNull();
        assertThat(jdbc.queryForObject("SELECT role_name FROM identity_access.store_role_assignments WHERE id = ?",
                String.class, original.getId())).isEqualTo("shop_worker");
        assertThat(jdbc.queryForObject("SELECT role_name FROM identity_access.store_role_assignments WHERE id = ?",
                String.class, manager.getId())).isEqualTo("store_manager");

        assertThat(jdbc.update("""
                UPDATE identity_access.store_role_assignments
                SET is_active = FALSE, revoked_at = now(), revoked_by_employee_id = ? WHERE id = ?
                """, otherEmployee, original.getId())).isEqualTo(1);
        assertThat(repository.findActiveByEmployeeId(employee)).extracting(StoreRoleAssignment::getId)
                .containsExactly(elsewhere.getId());
        assertThat(repository.findActiveByStoreId(store)).extracting(StoreRoleAssignment::getId)
                .containsExactly(manager.getId());

        var replacement = repository.save(new StoreRoleAssignment(employee, store, StoreRole.SHOP_WORKER, null));
        assertThat(replacement.getId()).isNotEqualTo(original.getId());
        assertThat(repository.findActiveByEmployeeId(employee)).extracting(StoreRoleAssignment::getId)
                .containsExactlyInAnyOrder(elsewhere.getId(), replacement.getId());
        assertThat(repository.findActiveByStoreId(store)).extracting(StoreRoleAssignment::getId)
                .containsExactlyInAnyOrder(manager.getId(), replacement.getId());
        var historical = repository.findById(original.getId()).orElseThrow();
        assertThat(historical.isActive()).isFalse();
        assertThat(historical.getRevokedAt()).isNotNull();
        assertThat(historical.getRevokedByEmployeeId()).isEqualTo(otherEmployee);
    }

    @Test
    void savesGlobalRolesAndCanReplaceARevokedAssignmentWithoutLosingHistory() {
        var repository = context.getBean(GlobalRoleAssignmentRepository.class);
        String issuer = "https://employee.example.test";
        UUID employee = persistEmployee(issuer, "global-employee", null);
        UUID otherEmployee = persistEmployee(issuer, "other-global-employee", null);

        var original = repository.save(new GlobalRoleAssignment(employee, GlobalRole.SUPER_ADMIN, null));
        var other = repository.save(new GlobalRoleAssignment(otherEmployee, GlobalRole.SUPER_ADMIN, employee));
        var loaded = repository.findById(original.getId()).orElseThrow();
        assertThat(loaded.getEmployeeId()).isEqualTo(employee);
        assertThat(loaded.getRole()).isEqualTo(GlobalRole.SUPER_ADMIN);
        assertThat(loaded.isActive()).isTrue();
        assertThat(loaded.getAssignedAt()).isNotNull();
        assertThat(loaded.getAssignedByEmployeeId()).isNull();
        assertThat(loaded.getRevokedAt()).isNull();
        assertThat(loaded.getRevokedByEmployeeId()).isNull();
        assertThat(jdbc.queryForObject("SELECT role_name FROM identity_access.global_role_assignments WHERE id = ?",
                String.class, original.getId())).isEqualTo("super_admin");

        assertThat(jdbc.update("""
                UPDATE identity_access.global_role_assignments
                SET is_active = FALSE, revoked_at = now(), revoked_by_employee_id = ? WHERE id = ?
                """, otherEmployee, original.getId())).isEqualTo(1);
        assertThat(repository.findActiveByEmployeeId(employee)).isEmpty();
        assertThat(repository.findActiveByEmployeeId(otherEmployee)).extracting(GlobalRoleAssignment::getId)
                .containsExactly(other.getId());

        var replacement = repository.save(new GlobalRoleAssignment(employee, GlobalRole.SUPER_ADMIN, otherEmployee));
        assertThat(replacement.getId()).isNotEqualTo(original.getId());
        assertThat(repository.findActiveByEmployeeId(employee)).extracting(GlobalRoleAssignment::getId)
                .containsExactly(replacement.getId());
        var historical = repository.findById(original.getId()).orElseThrow();
        assertThat(historical.isActive()).isFalse();
        assertThat(historical.getRevokedAt()).isNotNull();
        assertThat(historical.getRevokedByEmployeeId()).isEqualTo(otherEmployee);
    }
}
