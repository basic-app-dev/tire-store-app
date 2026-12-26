package com.tirestore.identityaccess.lifecycle;

import java.util.UUID;
import java.util.regex.Pattern;

/** Shared request body for ACT-IDN-013 and ACT-IDN-014. */
public record EmployeeLifecycleRequest(String reason) {

    // Matches the lifecycle audit column's VARCHAR(256) character limit.
    private static final int MAX_REASON_LENGTH = 256;
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
            Pattern.CASE_INSENSITIVE);

    public EmployeeLifecycleRequest {
        if (reason != null) {
            if (reason.codePointCount(0, reason.length()) > MAX_REASON_LENGTH) {
                throw new IllegalArgumentException("reason must be at most 256 characters");
            }
            if (reason.codePoints().anyMatch(codePoint -> codePoint == 0
                    || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
                throw new IllegalArgumentException("reason contains an invalid character");
            }
        }
    }

    public static UUID parseEmployeeId(String value) {
        return parseUuid("employeeId", value);
    }

    /** Validates a supplied lifecycle operation ID independently of its HTTP transport. */
    public static UUID parseOperationId(String value) {
        return parseUuid("operationId", value);
    }

    private static UUID parseUuid(String field, String value) {
        if (value == null || !UUID_TEXT.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a UUID");
        }
        return UUID.fromString(value);
    }
}
