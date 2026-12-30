package com.tirestore.identityaccess.keycloak;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.apache.hc.client5.http.ClientProtocolException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.tirestore.identityaccess.keycloak.KeycloakProvisioningException.Reason.*;

/** Keycloak-specific transport for employee creation and trusted correlation lookup. */
public final class KeycloakEmployeeProvisioningAdapter {

    private static final String CORRELATION_ATTRIBUTE = "provisioning_correlation_id";
    private static final int SEARCH_LIMIT = 100;
    private static final int SEARCH_BODY_LIMIT = 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final RestClient client;
    private final Supplier<String> accessToken;
    private final String issuer;
    private final URI usersUri;

    /** The token supplier is owned by the caller and uses the dedicated administrative credential. */
    public KeycloakEmployeeProvisioningAdapter(KeycloakAdminClientConfiguration configuration,
            Supplier<String> accessToken) {
        this.client = configuration.restClient(RestClient.builder());
        this.accessToken = Objects.requireNonNull(accessToken);
        this.issuer = configuration.issuer().toString();
        this.usersUri = UriComponentsBuilder.fromUri(configuration.adminRealmUri()).pathSegment("users")
                .build(true).toUri();
    }

    /** The caller supplies the correlation generated and stored by the provisioning workflow. */
    public Identity createEmployee(String email, String firstName, String lastName, UUID correlationId) {
        if (email == null || email.isBlank() || firstName == null || firstName.isBlank()
                || lastName == null || lastName.isBlank()) {
            throw new IllegalArgumentException("Employee creation requires an email and both names");
        }
        // The realm supports email sign-in and applies different character rules to usernames.
        var user = new CreateUser("employee-" + UUID.randomUUID(), email, firstName, lastName, true, false,
                List.of("UPDATE_PASSWORD", "VERIFY_EMAIL"),
                Map.of(CORRELATION_ATTRIBUTE, List.of(correlationId.toString())));
        String token = bearerToken();
        try {
            return client.post().uri(usersUri)
                    .headers(headers -> headers.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JSON.writeValueAsBytes(user))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != 201) {
                            throw statusFailure(status, true);
                        }
                        return new Identity(issuer, createdSubject(response.getHeaders().get(HttpHeaders.LOCATION)));
                    });
        } catch (ResourceAccessException failure) {
            throw transportFailure(failure, true);
        }
    }

    public Optional<Identity> findByCorrelation(UUID correlationId) {
        String expected = correlationId.toString();
        URI searchUri = UriComponentsBuilder.fromUri(usersUri)
                .queryParam("q", CORRELATION_ATTRIBUTE + ":" + expected)
                .queryParam("exact", true)
                .queryParam("briefRepresentation", false)
                .queryParam("max", SEARCH_LIMIT)
                .build(true).toUri();
        String token = bearerToken();
        try {
            return client.get().uri(searchUri)
                    .headers(headers -> headers.setBearerAuth(token))
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != 200) {
                            throw statusFailure(status, false);
                        }
                        return findMatch(response.getBody().readNBytes(SEARCH_BODY_LIMIT + 1), expected);
                    });
        } catch (ResourceAccessException failure) {
            throw transportFailure(failure, false);
        }
    }

    private String createdSubject(List<String> locations) {
        if (locations == null || locations.size() != 1) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }
        String header = locations.getFirst();
        if (!StandardCharsets.US_ASCII.newEncoder().canEncode(header)) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }
        URI location;
        try {
            location = URI.create(header);
        } catch (IllegalArgumentException invalidUri) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }
        String prefix = usersUri.getRawPath() + "/";
        String path = location.getRawPath();
        boolean sameOrigin = usersUri.getScheme().equalsIgnoreCase(location.getScheme())
                && usersUri.getRawAuthority().equalsIgnoreCase(location.getRawAuthority());
        boolean relativePath = !location.isAbsolute() && location.getRawAuthority() == null;
        if ((!sameOrigin && !relativePath) || location.getRawQuery() != null || location.getRawFragment() != null
                || path == null || !path.startsWith(prefix) || path.indexOf('/', prefix.length()) >= 0) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }

        String subject;
        try {
            subject = decodePathSegment(path.substring(prefix.length()));
        } catch (CharacterCodingException invalidEncoding) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }
        if (!validSubject(subject) || ".".equals(subject) || "..".equals(subject)) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 201, true);
        }
        return subject;
    }

    private static String decodePathSegment(String segment) throws CharacterCodingException {
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        // URI validates the percent escapes. Decode UTF-8 strictly to preserve the opaque subject.
        byte[] raw = segment.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer bytes = ByteBuffer.allocate(raw.length);
        for (int index = 0; index < raw.length; index++) {
            byte value = raw[index];
            if (value == '%') {
                int high = HexFormat.fromHexDigit(raw[++index]);
                int low = HexFormat.fromHexDigit(raw[++index]);
                value = (byte) (high * 16 + low);
            }
            bytes.put(value);
        }
        return StandardCharsets.UTF_8.newDecoder().decode(bytes.flip()).toString();
    }

    private Optional<Identity> findMatch(byte[] body, String expected) {
        if (body.length > SEARCH_BODY_LIMIT) {
            throw new KeycloakProvisioningException(INCOMPLETE_LOOKUP, 200, false);
        }
        JsonNode users;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            users = JSON.readTree(json);
        } catch (CharacterCodingException | JacksonException invalidResponse) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 200, false);
        }
        if (users == null || !users.isArray()) {
            throw new KeycloakProvisioningException(INVALID_RESPONSE, 200, false);
        }

        String matchingSubject = null;
        for (JsonNode user : users) {
            JsonNode subject = user.path("id");
            JsonNode correlation = user.path("attributes").path(CORRELATION_ATTRIBUTE);
            if (!subject.isString() || !validSubject(subject.stringValue()) || !correlation.isArray()
                    || correlation.size() != 1 || !correlation.get(0).isString()
                    || correlation.get(0).stringValue().isBlank()) {
                throw new KeycloakProvisioningException(INVALID_RESPONSE, 200, false);
            }
            if (expected.equals(correlation.get(0).stringValue())) {
                if (matchingSubject != null) {
                    throw new KeycloakProvisioningException(AMBIGUOUS_CORRELATION, 200, false);
                }
                matchingSubject = subject.stringValue();
            }
        }
        // A full page can hide a second exact match. Leave that lookup unresolved.
        if (users.size() >= SEARCH_LIMIT) {
            throw new KeycloakProvisioningException(INCOMPLETE_LOOKUP, 200, false);
        }
        return Optional.ofNullable(matchingSubject).map(subject -> new Identity(issuer, subject));
    }

    private String bearerToken() {
        String token;
        try {
            token = accessToken.get();
        } catch (RuntimeException failure) {
            throw new KeycloakProvisioningException(AUTHENTICATION, null, false);
        }
        if (token == null || !token.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new KeycloakProvisioningException(AUTHENTICATION, null, false);
        }
        return token;
    }

    private static boolean validSubject(String subject) {
        return !subject.isBlank() && subject.codePoints().noneMatch(Character::isISOControl)
                && StandardCharsets.UTF_8.newEncoder().canEncode(subject);
    }

    private static KeycloakProvisioningException statusFailure(int status, boolean create) {
        return switch (status) {
            case 401 -> new KeycloakProvisioningException(AUTHENTICATION, status, false);
            case 403 -> new KeycloakProvisioningException(PERMISSION, status, false);
            case 408 -> new KeycloakProvisioningException(TIMEOUT, status, create);
            case 409 -> new KeycloakProvisioningException(CONFLICT, status, false);
            default -> {
                if (status >= 500 && status < 600) {
                    yield new KeycloakProvisioningException(SERVER_ERROR, status, create);
                }
                if (status >= 400 && status < 500) {
                    yield new KeycloakProvisioningException(REJECTED, status, false);
                }
                yield new KeycloakProvisioningException(INVALID_RESPONSE, status, create);
            }
        };
    }

    private static KeycloakProvisioningException transportFailure(ResourceAccessException failure, boolean create) {
        var reason = switch (failure.getCause()) {
            case ClientProtocolException invalidResponse -> INVALID_RESPONSE;
            case SocketTimeoutException timeout -> TIMEOUT;
            case ConnectionRequestTimeoutException timeout -> TIMEOUT;
            case null, default -> TRANSPORT;
        };
        return new KeycloakProvisioningException(reason, null, create);
    }

    public record Identity(String issuer, String subject) {
    }

    private record CreateUser(String username, String email, String firstName, String lastName, boolean enabled,
            boolean emailVerified, List<String> requiredActions, Map<String, List<String>> attributes) {
    }
}
