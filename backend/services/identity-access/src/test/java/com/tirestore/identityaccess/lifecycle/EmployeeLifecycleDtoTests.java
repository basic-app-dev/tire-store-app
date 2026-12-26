package com.tirestore.identityaccess.lifecycle;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmployeeLifecycleDtoTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID EMPLOYEE_ID = UUID.fromString("a423945d-3341-4dac-ac3a-7a389ebf2301");
    private static final long LIFECYCLE_VERSION = 4_294_967_296L;

    @Test
    void validatesEmployeeAndOperationIdsOutsideTheBody() {
        assertThat(EmployeeLifecycleRequest.parseEmployeeId("A423945D-3341-4DAC-AC3A-7A389EBF2301"))
                .isEqualTo(EMPLOYEE_ID);
        assertThat(EmployeeLifecycleRequest.parseOperationId("01936ab0-40c2-7c08-9f2b-e26c20a75f24").version())
                .isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"reason\":null}"})
    void acceptsAbsentOrNullReason(String body) {
        assertThat(JSON.readValue(body, EmployeeLifecycleRequest.class).reason()).isNull();
    }

    @Test
    void preservesReasonTextAndCountsUnicodeCharacters() {
        String reason = "\uD83D\uDE97".repeat(255) + " ";

        assertThat(new EmployeeLifecycleRequest(reason).reason()).isEqualTo(reason);
        assertThat(new EmployeeLifecycleRequest(" ").reason()).isEqualTo(" ");
        assertThatThrownBy(() -> new EmployeeLifecycleRequest(reason + "x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("256 characters");
    }

    @ParameterizedTest
    @ValueSource(strings = {"embedded\0nul", "unpaired\uD800"})
    void rejectsReasonTextThatCannotBeStored(String reason) {
        assertThatThrownBy(() -> new EmployeeLifecycleRequest(reason))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("invalid character");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "1-2-3-4-5", "not-a-uuid", "a423945d-3341-4dac-ac3a-7a389ebf2301 "})
    void rejectsInvalidEmployeeAndOperationIds(String value) {
        assertThatThrownBy(() -> EmployeeLifecycleRequest.parseEmployeeId(value))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("employeeId must be a UUID");
        assertThatThrownBy(() -> EmployeeLifecycleRequest.parseOperationId(value))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("operationId must be a UUID");
    }

    @Test
    void excludesServerManagedValuesAndRouteInputsFromTheRequestBody() {
        String body = """
                {"reason":"Employee request","employee_id":"forged","actor_employee_id":"forged",
                 "account_status":"ACTIVE","lifecycle_version":42,"sync_status":"COMPLETED",
                 "operation_id":"forged"}
                """;

        EmployeeLifecycleRequest request = JSON.readerFor(EmployeeLifecycleRequest.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(body);

        assertThat(request).isEqualTo(new EmployeeLifecycleRequest("Employee request"));
        assertThatThrownBy(() -> JSON.readerFor(EmployeeLifecycleRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(body))
                .isInstanceOf(UnrecognizedPropertyException.class);
    }

    @Test
    void serializesCommittedDeactivationWithPendingSynchronization() {
        var result = EmployeeLifecycleResponse.deactivated(EMPLOYEE_ID, LIFECYCLE_VERSION);

        assertThat(JSON.readTree(JSON.writeValueAsString(result))).isEqualTo(JSON.readTree("""
                {"employee_id":"a423945d-3341-4dac-ac3a-7a389ebf2301","account_status":"INACTIVE",
                 "lifecycle_version":4294967296,"sync_status":"PENDING"}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "PENDING_INVITATION"})
    void mapsConfirmedReactivationUsingTheCommittedAccountStatus(String accountStatus) {
        var result = EmployeeLifecycleResponse.reactivated(EMPLOYEE_ID, LIFECYCLE_VERSION, accountStatus);

        assertThat(result).isEqualTo(new EmployeeLifecycleResponse(
                EMPLOYEE_ID, accountStatus, LIFECYCLE_VERSION, "COMPLETED"));
    }

    @Test
    void rejectsInvalidResponseValues() {
        assertThatThrownBy(() -> EmployeeLifecycleResponse.reactivated(EMPLOYEE_ID, 1, "INACTIVE"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reactivated account");
        assertThatThrownBy(() -> new EmployeeLifecycleResponse(EMPLOYEE_ID, "DISABLED", 1, "PENDING"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("unsupported account status");
        assertThatThrownBy(() -> new EmployeeLifecycleResponse(EMPLOYEE_ID, "INACTIVE", 1, "UNKNOWN"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("unsupported synchronization status");
        assertThatThrownBy(() -> EmployeeLifecycleResponse.deactivated(EMPLOYEE_ID, -1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-negative");
        assertThatThrownBy(() -> EmployeeLifecycleResponse.deactivated(null, 1))
                .isInstanceOf(NullPointerException.class).hasMessage("employeeId is required");
    }
}
