package com.tirestore.identityaccess.provisioning;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.ValueInstantiationException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmployeeProvisioningRequestTests {

    // Even a mapper that accepts extra properties must only bind the business fields.
    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final String VALID_JSON = """
            {
              "email": "Ada@example.com",
              "firstName": "Adéla",
              "lastName": "Lovelace",
              "employeeCode": "EMP|42",
              "roleName": "shop_worker",
              "storeId": "01234567-89ab-4def-8123-456789abcdef"
            }
            """;
    private static final UUID STORE_ID = UUID.fromString("01234567-89ab-4def-8123-456789abcdef");

    @Test
    void bindsValidBusinessFields() {
        assertEquals(
                new EmployeeProvisioningRequest("Ada@example.com", "Adéla", "Lovelace", null, "EMP|42",
                        "shop_worker", STORE_ID),
                JSON.readValue(VALID_JSON, EmployeeProvisioningRequest.class));
    }

    @Test
    void acceptsGlobalRoleWithoutStoreOrOptionalProfileFields() {
        var request = new EmployeeProvisioningRequest("admin@example.com", "Ada", "Lovelace", null, null,
                "super_admin", null);

        assertEquals("super_admin", request.roleName());
        assertNull(request.storeId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "firstName", "lastName", "roleName", "storeId"})
    void rejectsMissingRequiredFields(String field) {
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        payload.remove(field);

        assertBadRequest(payload);
    }

    @ParameterizedTest
    @CsvSource({"email, invalid-email", "firstName, '  '", "lastName, ''", "roleName, customer",
            "roleName, super_admin"})
    void rejectsInvalidBusinessValues(String field, String value) {
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        payload.put(field, value);

        assertBadRequest(payload);
    }

    @ParameterizedTest
    @CsvSource({"email, 255", "firstName, 100", "lastName, 100", "phoneNumber, 32", "employeeCode, 64"})
    void enforcesStorageLengthLimits(String field, int maximum) {
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        String validValue = field.equals("email") ? "a@" + "b".repeat(maximum - 6) + ".com" : "x".repeat(maximum);
        payload.put(field, validValue);
        JSON.treeToValue(payload, EmployeeProvisioningRequest.class);

        payload.put(field, "x" + validValue);
        assertBadRequest(payload);
    }

    @Test
    void doesNotBindServerManagedFields() {
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        for (String field : List.of("employee_id", "account_status", "requesting_employee_id", "attempt_id",
                "provisioning_correlation_id", "keycloak_provisioning_correlation_id", "request_hash",
                "employeeId", "accountStatus", "requestingEmployeeId", "attemptId", "provisioningCorrelationId",
                "keycloakProvisioningCorrelationId", "requestHash")) {
            payload.put(field, "client value");
        }

        var original = JSON.readValue(VALID_JSON, EmployeeProvisioningRequest.class);
        var submitted = JSON.treeToValue(payload, EmployeeProvisioningRequest.class);

        assertEquals(original, submitted);
        assertEquals(original.requestHash(), submitted.requestHash());
    }

    @Test
    void preservesFingerprintAcrossEquivalentRepresentations() {
        var original = JSON.readValue(VALID_JSON, EmployeeProvisioningRequest.class);
        String reordered = """
                {
                  "storeId": "01234567-89AB-4DEF-8123-456789ABCDEF",
                  "roleName": "shop_worker",
                  "employeeCode": "EMP|42",
                  "phoneNumber": null,
                  "lastName": "Lovelace",
                  "firstName": "Adéla",
                  "email": "Ada@example.com"
                }
                """;

        assertEquals("82bd08e99fd74a1943b5a4898115f20552947c298adc01bb8875ed29ce21901e",
                original.requestHash());
        assertEquals(original.requestHash(), JSON.readValue(reordered, EmployeeProvisioningRequest.class).requestHash());
    }

    @ParameterizedTest
    @CsvSource({"email, ada@example.com", "firstName, Ada", "lastName, Byron", "phoneNumber, ''",
            "employeeCode, EMP|43", "roleName, store_manager", "storeId, 91234567-89ab-4def-8123-456789abcdef"})
    void changesFingerprintWhenAnyBusinessFieldChanges(String field, String value) {
        var original = JSON.readValue(VALID_JSON, EmployeeProvisioningRequest.class);
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        payload.put(field, value);

        assertNotEquals(original.requestHash(), JSON.treeToValue(payload, EmployeeProvisioningRequest.class).requestHash());
    }

    @Test
    void lengthPrefixesKeepFieldBoundariesDistinct() {
        var first = new EmployeeProvisioningRequest("ada@example.com", "A|B", "C", null, null, "shop_worker", STORE_ID);
        var second = new EmployeeProvisioningRequest("ada@example.com", "A", "B|C", null, null, "shop_worker", STORE_ID);

        assertNotEquals(first.requestHash(), second.requestHash());
    }

    @Test
    void rejectsTextThatCannotBePreservedInStorageOrUtf8() {
        ObjectNode payload = (ObjectNode) JSON.readTree(VALID_JSON);
        payload.put("phoneNumber", "\u0000");
        assertBadRequest(payload);

        payload.putNull("phoneNumber");
        payload.put("employeeCode", String.valueOf((char) 0xd800));
        assertBadRequest(payload);
    }

    private static void assertBadRequest(ObjectNode payload) {
        var mappingError = assertThrows(ValueInstantiationException.class,
                () -> JSON.treeToValue(payload, EmployeeProvisioningRequest.class));
        var validationError = assertInstanceOf(ResponseStatusException.class, mappingError.getCause());
        assertEquals(HttpStatus.BAD_REQUEST, validationError.getStatusCode());
    }
}
