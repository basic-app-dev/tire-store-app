package com.tirestore.identityaccess.keycloak;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.apache.hc.client5.http.ClientProtocolException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import com.tirestore.identityaccess.keycloak.KeycloakEmployeeProvisioningAdapter.Identity;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.tirestore.identityaccess.keycloak.KeycloakLifecycleException.Reason.*;

/** Keycloak Admin REST operations for a trusted employee identity. */
public final class KeycloakEmployeeLifecycleAdapter {

    private static final List<String> INVITATION_ACTIONS = List.of("UPDATE_PASSWORD", "VERIFY_EMAIL");
    private static final int ACCOUNT_BODY_LIMIT = 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final RestClient client;
    private final Supplier<String> accessToken;
    private final String issuer;
    private final URI adminRealmUri;

    /** The caller owns the token supplier and supplies identities from trusted employee records. */
    public KeycloakEmployeeLifecycleAdapter(KeycloakAdminClientConfiguration configuration,
            Supplier<String> accessToken) {
        this.client = configuration.restClient(RestClient.builder());
        this.accessToken = Objects.requireNonNull(accessToken);
        this.issuer = configuration.issuer().toString();
        this.adminRealmUri = configuration.adminRealmUri();
    }

    public AccountState getAccountState(Identity identity) {
        URI uri = userUri(identity);
        String token = bearerToken();
        try {
            return client.get().uri(uri)
                    .headers(headers -> headers.setBearerAuth(token))
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != 200) {
                            throw statusFailure(status, false);
                        }
                        return accountState(response.getBody().readNBytes(ACCOUNT_BODY_LIMIT + 1));
                    });
        } catch (ResourceAccessException failure) {
            throw transportFailure(failure, false);
        }
    }

    public void sendInvitation(Identity identity) {
        mutate(client.put().uri(userUri(identity, "execute-actions-email"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.writeValueAsBytes(INVITATION_ACTIONS)));
    }

    public void enableAccount(Identity identity) {
        setEnabled(identity, true);
    }

    public void disableAccount(Identity identity) {
        setEnabled(identity, false);
    }

    public void revokeSessions(Identity identity) {
        mutate(client.post().uri(userUri(identity, "logout")));
    }

    private void setEnabled(Identity identity, boolean enabled) {
        mutate(client.put().uri(userUri(identity))
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.writeValueAsBytes(Map.of("enabled", enabled))));
    }

    private void mutate(RestClient.RequestHeadersSpec<?> request) {
        String token = bearerToken();
        try {
            request.headers(headers -> headers.setBearerAuth(token))
                    .exchange((sent, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != 204) {
                            throw statusFailure(status, true);
                        }
                        return null;
                    });
        } catch (ResourceAccessException failure) {
            throw transportFailure(failure, true);
        }
    }

    private URI userUri(Identity identity, String... subresource) {
        if (identity == null || !issuer.equals(identity.issuer())) {
            throw new IllegalArgumentException("Expected an identity from the configured Keycloak issuer");
        }
        String subject = identity.subject();
        if (subject == null || subject.isBlank() || ".".equals(subject) || "..".equals(subject)
                || subject.codePoints().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(subject)) {
            throw new IllegalArgumentException("Invalid Keycloak subject");
        }
        String encodedSubject = UriUtils.encode(subject, StandardCharsets.UTF_8);
        return UriComponentsBuilder.fromUri(adminRealmUri)
                .pathSegment("users", encodedSubject)
                .pathSegment(subresource)
                .build(true).toUri();
    }

    private static AccountState accountState(byte[] body) {
        if (body.length > ACCOUNT_BODY_LIMIT) {
            throw invalidAccountState();
        }
        JsonNode user;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            user = JSON.readTree(json);
        } catch (CharacterCodingException | JacksonException invalidResponse) {
            throw invalidAccountState();
        }
        if (user == null || !user.isObject()) {
            throw invalidAccountState();
        }
        JsonNode enabled = user.path("enabled");
        JsonNode emailVerified = user.path("emailVerified");
        JsonNode requiredActions = user.path("requiredActions");
        if (!enabled.isBoolean() || !emailVerified.isBoolean() || !requiredActions.isArray()) {
            throw invalidAccountState();
        }
        List<String> actions = new ArrayList<>();
        for (JsonNode action : requiredActions) {
            if (!action.isString() || action.stringValue().isBlank()) {
                throw invalidAccountState();
            }
            actions.add(action.stringValue());
        }
        return new AccountState(enabled.booleanValue(), emailVerified.booleanValue(), actions);
    }

    private String bearerToken() {
        String token;
        try {
            token = accessToken.get();
        } catch (RuntimeException failure) {
            throw new KeycloakLifecycleException(AUTHENTICATION, null, false);
        }
        if (token == null || !token.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new KeycloakLifecycleException(AUTHENTICATION, null, false);
        }
        return token;
    }

    private static KeycloakLifecycleException invalidAccountState() {
        return new KeycloakLifecycleException(INVALID_RESPONSE, 200, false);
    }

    private static KeycloakLifecycleException statusFailure(int status, boolean mutation) {
        return switch (status) {
            case 401 -> new KeycloakLifecycleException(AUTHENTICATION, status, false);
            case 403 -> new KeycloakLifecycleException(PERMISSION, status, false);
            case 404 -> new KeycloakLifecycleException(NOT_FOUND, status, false);
            case 408 -> new KeycloakLifecycleException(TIMEOUT, status, mutation);
            case 409 -> new KeycloakLifecycleException(CONFLICT, status, false);
            default -> {
                if (status >= 500 && status < 600) {
                    yield new KeycloakLifecycleException(SERVER_ERROR, status, mutation);
                }
                if (status >= 400 && status < 500) {
                    yield new KeycloakLifecycleException(REJECTED, status, false);
                }
                yield new KeycloakLifecycleException(INVALID_RESPONSE, status, mutation);
            }
        };
    }

    private static KeycloakLifecycleException transportFailure(ResourceAccessException failure, boolean mutation) {
        var reason = switch (failure.getCause()) {
            case ClientProtocolException invalidResponse -> INVALID_RESPONSE;
            case SocketTimeoutException timeout -> TIMEOUT;
            case ConnectionRequestTimeoutException timeout -> TIMEOUT;
            case null, default -> TRANSPORT;
        };
        return new KeycloakLifecycleException(reason, null, mutation);
    }

    public record AccountState(boolean enabled, boolean emailVerified, List<String> requiredActions) {
        public AccountState {
            requiredActions = List.copyOf(requiredActions);
        }
    }
}
