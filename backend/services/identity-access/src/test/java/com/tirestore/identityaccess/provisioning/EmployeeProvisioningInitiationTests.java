package com.tirestore.identityaccess.provisioning;

import java.util.UUID;

import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class EmployeeProvisioningInitiationTests {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "10c0e8fc-0f23-11ef-8c45-1bfebb651597")
    void invalidKeyStopsBeforeAuthorizationOrStoreValidation(String key) {
        var transactions = mock(PlatformTransactionManager.class);
        var authorization = mock(EmployeeAuthorizationGuard.class);
        var attempts = mock(EmployeeProvisioningAttemptRepository.class);
        var stores = mock(EmployeeProvisioningInitiationService.StoreValidation.class);
        var service = new EmployeeProvisioningInitiationService(authorization, attempts, mock(JdbcClient.class),
                transactions, stores);
        var request = new EmployeeProvisioningRequest("employee@example.test", "Test", "Employee",
                null, null, "shop_worker", UUID.randomUUID());

        assertThatThrownBy(() -> service.initiate(UUID.randomUUID(), key, request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(transactions, authorization, attempts, stores);
    }
}
