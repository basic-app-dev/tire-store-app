package com.tirestore.identityaccess.provisioning;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.regex.Pattern;

public final class ProvisioningIdempotencyKey {

    private static final Pattern UUID_V4 = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
            Pattern.CASE_INSENSITIVE);

    private ProvisioningIdempotencyKey() {
    }

    public static UUID parse(String headerValue) {
        if (headerValue == null || !UUID_V4.matcher(headerValue).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUIDv4");
        }
        return UUID.fromString(headerValue);
    }
}
