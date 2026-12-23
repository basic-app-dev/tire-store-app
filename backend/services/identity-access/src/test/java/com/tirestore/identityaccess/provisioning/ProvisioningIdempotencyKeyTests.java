package com.tirestore.identityaccess.provisioning;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProvisioningIdempotencyKeyTests {

    @ParameterizedTest
    @ValueSource(strings = {"01234567-89ab-4def-8123-456789abcdef", "01234567-89AB-4DEF-8123-456789ABCDEF"})
    void acceptsUuidV4InEitherHexCase(String value) {
        assertEquals(UUID.fromString("01234567-89ab-4def-8123-456789abcdef"), ProvisioningIdempotencyKey.parse(value));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "invalid", "1-1-4000-8000-1", " 01234567-89ab-4def-8123-456789abcdef",
            "01234567-89ab-7def-8123-456789abcdef", "01234567-89ab-4def-7123-456789abcdef"})
    void rejectsMissingMalformedAndNonV4Keys(String value) {
        var error = assertThrows(ResponseStatusException.class, () -> ProvisioningIdempotencyKey.parse(value));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertEquals("Idempotency-Key must be a UUIDv4", error.getReason());
    }
}
