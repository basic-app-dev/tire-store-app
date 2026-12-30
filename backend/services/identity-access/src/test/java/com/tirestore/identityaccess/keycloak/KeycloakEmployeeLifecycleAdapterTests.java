package com.tirestore.identityaccess.keycloak;

import java.net.URI;
import java.time.Duration;
import java.util.function.Supplier;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.tirestore.identityaccess.keycloak.KeycloakEmployeeProvisioningAdapter.Identity;
import com.tirestore.identityaccess.keycloak.KeycloakLifecycleException.Reason;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.tirestore.identityaccess.keycloak.KeycloakLifecycleException.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KeycloakEmployeeLifecycleAdapterTests {

    private static final String REALM_PATH = "/auth/admin/realms/carzoneauto-internal";
    private static final String ISSUER = "https://login.example.test/auth/realms/carzoneauto-internal";
    private static final Identity EMPLOYEE = new Identity(ISSUER, " f:\u00C9quipe/A+%2F?#;\uD83D\uDD27 ");
    private static final String USER_PATH = REALM_PATH + "/users/%20f%3A%C3%89quipe%2FA%2B%252F%3F%23%3B%F0%9F%94%A7%20";
    private static final String INVITATION_PATH = USER_PATH + "/execute-actions-email";
    private static final String LOGOUT_PATH = USER_PATH + "/logout";
    private static final String TOKEN = "synthetic-admin-token";
    private static final String REMOTE_SECRET = "sensitive-upstream-detail";
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    @RegisterExtension
    static final WireMockExtension keycloak = WireMockExtension.newInstance()
            .options(options().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @Test
    void readsIncompleteSetupAndPreservesEveryRequiredAction() {
        keycloak.stubFor(get(urlEqualTo(USER_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withHeader("Accept", containing("application/json"))
                .willReturn(okJson("""
                        {
                          "enabled": true,
                          "emailVerified": false,
                          "requiredActions": ["UPDATE_PASSWORD", "VERIFY_EMAIL", "custom-action"],
                          "email": "employee@example.test",
                          "attributes": {"provisioning_correlation_id": ["existing"]}
                        }
                        """)));

        var state = adapter().getAccountState(EMPLOYEE);

        assertThat(state.enabled()).isTrue();
        assertThat(state.emailVerified()).isFalse();
        assertThat(state.requiredActions()).containsExactly("UPDATE_PASSWORD", "VERIFY_EMAIL", "custom-action");
        assertOnlyRequest("GET", USER_PATH);
    }

    @Test
    void readsDisabledAccountWithVerifiedEmailAndNoRequiredActions() {
        keycloak.stubFor(get(urlEqualTo(USER_PATH)).willReturn(okJson("""
                {"enabled":false,"emailVerified":true,"requiredActions":[]}
                """)));

        var state = adapter().getAccountState(EMPLOYEE);

        assertThat(state.enabled()).isFalse();
        assertThat(state.emailVerified()).isTrue();
        assertThat(state.requiredActions()).isEmpty();
        assertOnlyRequest("GET", USER_PATH);
    }

    @Test
    void sendsOnlyTheApprovedInvitationActions() {
        keycloak.stubFor(put(urlEqualTo(INVITATION_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(equalToJson("""
                        ["UPDATE_PASSWORD","VERIFY_EMAIL"]
                        """))
                .willReturn(noContent()));

        adapter().sendInvitation(EMPLOYEE);

        assertOnlyRequest("PUT", INVITATION_PATH);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changesOnlyTheEnabledFlag(boolean enabled) {
        keycloak.stubFor(put(urlEqualTo(USER_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(equalToJson("""
                        {"enabled":%s}
                        """.formatted(enabled)))
                .willReturn(noContent()));

        if (enabled) {
            adapter().enableAccount(EMPLOYEE);
        } else {
            adapter().disableAccount(EMPLOYEE);
        }

        assertOnlyRequest("PUT", USER_PATH);
    }

    @Test
    void revokesSessionsOnlyForTheTargetUser() {
        keycloak.stubFor(post(urlEqualTo(LOGOUT_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .willReturn(noContent()));

        adapter().revokeSessions(EMPLOYEE);

        assertOnlyRequest("POST", LOGOUT_PATH);
        assertThat(keycloak.getAllServeEvents().getFirst().getRequest().getBody()).isNullOrEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "sensitive-upstream-detail", "[]", "{}",
            "{\"emailVerified\":true,\"requiredActions\":[]}",
            "{\"enabled\":true,\"requiredActions\":[]}",
            "{\"enabled\":true,\"emailVerified\":true}",
            "{\"enabled\":\"true\",\"emailVerified\":true,\"requiredActions\":[]}",
            "{\"enabled\":true,\"emailVerified\":null,\"requiredActions\":[]}",
            "{\"enabled\":true,\"emailVerified\":true,\"requiredActions\":null}",
            "{\"enabled\":true,\"emailVerified\":true,\"requiredActions\":\"VERIFY_EMAIL\"}",
            "{\"enabled\":true,\"emailVerified\":true,\"requiredActions\":[null]}",
            "{\"enabled\":true,\"emailVerified\":true,\"requiredActions\":[\" \"]}",
            "{\"enabled\":false,\"enabled\":true,\"emailVerified\":true,\"requiredActions\":[]}",
            "{\"enabled\":true,\"emailVerified\":true,\"requiredActions\":[]}{}"
    })
    void rejectsMalformedAccountState(String body) {
        keycloak.stubFor(get(urlEqualTo(USER_PATH)).willReturn(okJson(body)));

        assertFailure(() -> adapter().getAccountState(EMPLOYEE), INVALID_RESPONSE, 200, false);
        assertOnlyRequest("GET", USER_PATH);
    }

    @Test
    void rejectsAnOversizedAccountState() {
        String body = """
                {"enabled":true,"emailVerified":true,"requiredActions":[],"other":"%s"}
                """.formatted("x".repeat(1024 * 1024));
        keycloak.stubFor(get(urlEqualTo(USER_PATH)).willReturn(okJson(body)));

        assertFailure(() -> adapter().getAccountState(EMPLOYEE), INVALID_RESPONSE, 200, false);
        assertOnlyRequest("GET", USER_PATH);
    }

    @ParameterizedTest
    @CsvSource({
            "400, REJECTED", "401, AUTHENTICATION", "403, PERMISSION", "404, NOT_FOUND",
            "408, TIMEOUT", "429, REJECTED", "500, SERVER_ERROR", "204, INVALID_RESPONSE"
    })
    void translatesReadStatusWithoutMarkingAMutationUncertain(int status, Reason reason) {
        keycloak.stubFor(get(urlEqualTo(USER_PATH)).willReturn(status(status).withBody(REMOTE_SECRET)));

        assertFailure(() -> adapter().getAccountState(EMPLOYEE), reason, status, false);
        assertOnlyRequest("GET", USER_PATH);
    }

    @ParameterizedTest
    @CsvSource({
            "400, REJECTED, false", "401, AUTHENTICATION, false", "403, PERMISSION, false",
            "404, NOT_FOUND, false", "408, TIMEOUT, true", "409, CONFLICT, false", "429, REJECTED, false",
            "500, SERVER_ERROR, true", "503, SERVER_ERROR, true", "200, INVALID_RESPONSE, true"
    })
    void translatesMutationStatusWithoutReplayingTheRequest(int status, Reason reason, boolean uncertain) {
        keycloak.stubFor(put(urlEqualTo(INVITATION_PATH))
                .willReturn(status(status).withHeader("Retry-After", "0").withBody(REMOTE_SECRET)));

        assertFailure(() -> adapter().sendInvitation(EMPLOYEE), reason, status, uncertain);
        assertOnlyRequest("PUT", INVITATION_PATH);
    }

    @Test
    void reportsEnableTimeoutWithoutReplayingThePut() {
        keycloak.stubFor(put(urlEqualTo(USER_PATH)).willReturn(noContent().withFixedDelay(1200)));
        var adapter = adapter(Duration.ofMillis(350), () -> TOKEN);

        assertFailure(() -> adapter.enableAccount(EMPLOYEE), TIMEOUT, null, true);
        assertOnlyRequest("PUT", USER_PATH);
    }

    @Test
    void reportsLostDisableResponseWithoutReplayingThePut() {
        keycloak.stubFor(put(urlEqualTo(USER_PATH)).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));

        assertFailure(() -> adapter().disableAccount(EMPLOYEE), TRANSPORT, null, true);
        assertOnlyRequest("PUT", USER_PATH);
    }

    @Test
    void reportsLostLogoutResponseWithoutReplayingThePost() {
        keycloak.stubFor(post(urlEqualTo(LOGOUT_PATH)).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));

        assertFailure(() -> adapter().revokeSessions(EMPLOYEE), TRANSPORT, null, true);
        assertOnlyRequest("POST", LOGOUT_PATH);
    }

    @Test
    void reportsLostReadResponseWithoutMarkingAMutationUncertain() {
        keycloak.stubFor(get(urlEqualTo(USER_PATH)).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));

        assertFailure(() -> adapter().getAccountState(EMPLOYEE), TRANSPORT, null, false);
        assertOnlyRequest("GET", USER_PATH);
    }

    @Test
    void doesNotFollowAMutationRedirect() {
        keycloak.stubFor(post(urlEqualTo(LOGOUT_PATH))
                .willReturn(status(307).withHeader("Location", "/another-account/logout")));

        assertFailure(() -> adapter().revokeSessions(EMPLOYEE), INVALID_RESPONSE, 307, true);
        assertOnlyRequest("POST", LOGOUT_PATH);
    }

    @Test
    void rejectsForeignIssuerBeforeObtainingCredentialsOrSendingARequest() {
        var adapter = adapter(READ_TIMEOUT, () -> {
            throw new AssertionError("Unexpected token request");
        });
        var foreignIdentity = new Identity(ISSUER.replace("internal", "external"), EMPLOYEE.subject());

        assertThrows(IllegalArgumentException.class, () -> adapter.disableAccount(foreignIdentity));
        assertThat(keycloak.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", ".", "..", "line\nbreak", "\uD800"})
    void rejectsUnsafeSubjectsWithoutSendingARequest(String subject) {
        assertThrows(IllegalArgumentException.class,
                () -> adapter().getAccountState(new Identity(ISSUER, subject)));
        assertThat(keycloak.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "bad token", "token\r\nother-header: injected"})
    void rejectsInvalidCredentialsBeforeSendingAMutation(String token) {
        var adapter = adapter(READ_TIMEOUT, () -> token);

        assertFailure(() -> adapter.sendInvitation(EMPLOYEE), AUTHENTICATION, null, false);
        assertThat(keycloak.getAllServeEvents()).isEmpty();
    }

    @Test
    void sanitizesCredentialSupplierFailures() {
        var adapter = adapter(READ_TIMEOUT, () -> {
            throw new IllegalStateException(REMOTE_SECRET);
        });

        assertFailure(() -> adapter.enableAccount(EMPLOYEE), AUTHENTICATION, null, false);
        assertThat(keycloak.getAllServeEvents()).isEmpty();
    }

    private static KeycloakEmployeeLifecycleAdapter adapter() {
        return adapter(READ_TIMEOUT, () -> TOKEN);
    }

    private static KeycloakEmployeeLifecycleAdapter adapter(Duration readTimeout, Supplier<String> tokenSupplier) {
        URI adminRealm = URI.create("http://127.0.0.1:" + keycloak.getPort() + REALM_PATH);
        var configuration = new KeycloakAdminClientConfiguration(URI.create(ISSUER), adminRealm,
                Duration.ofSeconds(2), readTimeout);
        return new KeycloakEmployeeLifecycleAdapter(configuration, tokenSupplier);
    }

    private static void assertOnlyRequest(String method, String path) {
        assertThat(keycloak.getAllServeEvents()).singleElement().satisfies(event -> {
            assertThat(event.getRequest().getMethod().getName()).isEqualTo(method);
            assertThat(event.getRequest().getUrl()).isEqualTo(path);
        });
    }

    private static void assertFailure(Executable call, Reason reason, Integer status, boolean uncertain) {
        var failure = assertThrows(KeycloakLifecycleException.class, call);
        assertThat(failure.reason()).isEqualTo(reason);
        assertThat(failure.httpStatus()).isEqualTo(status);
        assertThat(failure.mutationMayHaveSucceeded()).isEqualTo(uncertain);
        assertThat(failure).hasNoCause().hasMessageNotContaining(TOKEN).hasMessageNotContaining(REMOTE_SECRET);
    }
}
