package com.tirestore.identityaccess.provisioning;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/** Validated business input for ACT-IDN-008. */
public record EmployeeProvisioningRequest(
        String email,
        String firstName,
        String lastName,
        String phoneNumber,
        String employeeCode,
        String roleName,
        UUID storeId) {

    private static final Pattern EMAIL = Pattern.compile(
            "[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)*", Pattern.UNICODE_CHARACTER_CLASS);

    public EmployeeProvisioningRequest {
        requireText("email", email, 255);
        if (!EMAIL.matcher(email).matches()) {
            throw badRequest("email must be an email address");
        }
        requireText("firstName", firstName, 100);
        requireText("lastName", lastName, 100);
        validateText("phoneNumber", phoneNumber, 32);
        validateText("employeeCode", employeeCode, 64);

        switch (roleName) {
            case "shop_worker", "store_manager" -> {
                if (storeId == null) {
                    throw badRequest("storeId is required for a store role");
                }
            }
            case "super_admin" -> {
                if (storeId != null) {
                    throw badRequest("storeId must be omitted for super_admin");
                }
            }
            case null, default -> throw badRequest("roleName must be shop_worker, store_manager or super_admin");
        }
    }

    /**
     * Hashes email, first name, last name, phone, employee code, role and store UUID (canonical text)
     * in that order. Each field starts with a signed, four-byte big-endian UTF-8 byte count,
     * followed by its bytes. Null uses -1 and empty uses 0. Keep this format stable for persisted replays.
     */
    public String requestHash() {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }

        addField(digest, email);
        addField(digest, firstName);
        addField(digest, lastName);
        addField(digest, phoneNumber);
        addField(digest, employeeCode);
        addField(digest, roleName);
        addField(digest, storeId == null ? null : storeId.toString());
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void addField(MessageDigest digest, String value) {
        byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
        if (bytes != null) {
            digest.update(bytes);
        }
    }

    private static void requireText(String field, String value, int maxLength) {
        if (value == null || value.isBlank()) {
            throw badRequest(field + " is required");
        }
        validateText(field, value, maxLength);
    }

    private static void validateText(String field, String value, int maxLength) {
        if (value == null) {
            return;
        }
        if (value.codePointCount(0, value.length()) > maxLength) {
            throw badRequest(field + " must be at most " + maxLength + " characters");
        }
        // PostgreSQL rejects NUL and UTF-8 encoding would replace an unpaired surrogate.
        if (value.codePoints().anyMatch(codePoint -> codePoint == 0
                || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw badRequest(field + " contains an invalid character");
        }
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
