package com.tirestore.identityaccess.keycloak;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.tirestore.identityaccess.keycloak.KeycloakProvisioningException.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KeycloakEmployeeProvisioningAdapterTests {

    private static final String REALM_PATH = "/auth/admin/realms/carzoneauto-internal";
    private static final String USERS_PATH = REALM_PATH + "/users";
    private static final String ISSUER = "https://login.example.test/auth/realms/carzoneauto-internal";
    private static final String EMAIL = "employee+ops%east@example.test";
    private static final String TOKEN = "synthetic-admin-token";
    private static final UUID CORRELATION = UUID.fromString("ab679853-e0bc-4b7f-956b-6a888fb46784");
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    @RegisterExtension
    static final WireMockExtension keycloak = WireMockExtension.newInstance()
            .options(options().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createsEmployeeWithRequiredActionsAndReturnsOpaqueSubject(boolean absoluteLocation) {
        String expectedBody = """
                {
                  "username": "${json-unit.any-string}",
                  "email": "%s",
                  "firstName": "Casey",
                  "lastName": "Taylor",
                  "enabled": true,
                  "emailVerified": false,
                  "requiredActions": ["UPDATE_PASSWORD", "VERIFY_EMAIL"],
                  "attributes": {"provisioning_correlation_id": ["%s"]}
                }
                """.formatted(EMAIL, CORRELATION);
        String location = (absoluteLocation ? baseUrl() : "") + USERS_PATH + "/%20f%3ATenant%2FA%2B1%EF%BF%BD%20";
        keycloak.stubFor(post(urlEqualTo(USERS_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(matchingJsonPath("$.username", matching("employee-[0-9a-f-]{36}")))
                .withRequestBody(equalToJson(expectedBody))
                .willReturn(created().withHeader("Location", location)));

        assertThat(create(adapter())).isEqualTo(new KeycloakEmployeeProvisioningAdapter.Identity(ISSUER, " f:Tenant/A+1\uFFFD "));
        assertOnlyRequest("POST", USERS_PATH);
    }

    @Test
    void linksOnlyTheExactCorrelationAndPreservesTheSubject() {
        String body = "[" + user("WrongByCase", CORRELATION.toString().toUpperCase(Locale.ROOT))
                + "," + user("WrongByWhitespace", CORRELATION + " ")
                + "," + user(" f:Tenant/A+1 ", CORRELATION.toString()) + "]";
        keycloak.stubFor(correlationSearch().willReturn(okJson(body)));

        assertThat(adapter().findByCorrelation(CORRELATION))
                .contains(new KeycloakEmployeeProvisioningAdapter.Identity(ISSUER, " f:Tenant/A+1 "));
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void preservesUnicodeInLookupSubjects() {
        String subject = " f:Équipe/店+🔧 ";
        keycloak.stubFor(correlationSearch().willReturn(okJson("[" + user(subject, CORRELATION.toString()) + "]")));

        assertThat(adapter().findByCorrelation(CORRELATION))
                .contains(new KeycloakEmployeeProvisioningAdapter.Identity(ISSUER, subject));
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void rejectsOverlongUtf8ThatWouldOtherwiseMatchTheCorrelation() {
        String body = "[" + user("ExistingUser", CORRELATION.toString()) + "]";
        int correlationStart = body.indexOf(CORRELATION.toString());
        byte[] prefix = body.substring(0, correlationStart).getBytes(StandardCharsets.UTF_8);
        byte[] suffix = body.substring(correlationStart + 1).getBytes(StandardCharsets.UTF_8);
        byte[] malformed = ByteBuffer.allocate(prefix.length + 3 + suffix.length)
                .put(prefix).put((byte) 0xE0).put((byte) 0x81).put((byte) 0xA1).put(suffix).array();
        keycloak.stubFor(correlationSearch().willReturn(okJson("").withBody(malformed)));

        assertFailure(() -> adapter().findByCorrelation(CORRELATION), INVALID_RESPONSE, 200, false);
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void returnsEmptyWhenNoUserMatches() {
        keycloak.stubFor(correlationSearch().willReturn(okJson("[]")));

        assertThat(adapter().findByCorrelation(CORRELATION)).isEmpty();
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void doesNotLinkAnExactEmailWithDifferentCorrelation() {
        String unrelatedCorrelation = "1173e359-b7b3-417f-87ff-4a759db9cfbf";
        keycloak.stubFor(correlationSearch().willReturn(okJson("[" + user("UnrelatedUser", unrelatedCorrelation) + "]")));

        assertThat(adapter().findByCorrelation(CORRELATION)).isEmpty();
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void rejectsAmbiguousCorrelation() {
        keycloak.stubFor(correlationSearch().willReturn(okJson("["
                + user("First", CORRELATION.toString()) + "," + user("Second", CORRELATION.toString()) + "]")));

        assertFailure(() -> adapter().findByCorrelation(CORRELATION), AMBIGUOUS_CORRELATION, 200, false);
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void refusesToLinkWhenTheSearchPageCouldHideMoreMatches() {
        var otherUsers = Collections.nCopies(99, user("OtherUser", "other-correlation"));
        String body = "[" + user("OneExactMatch", CORRELATION.toString()) + "," + String.join(",", otherUsers) + "]";
        keycloak.stubFor(correlationSearch().willReturn(okJson(body)));

        assertFailure(() -> adapter().findByCorrelation(CORRELATION), INCOMPLETE_LOOKUP, 200, false);
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void rejectsDuplicateEmailWithoutLookingUpOrChangingTheAccount() {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH))
                .willReturn(aResponse().withStatus(409).withBody("User exists with same username or email")));

        var failure = assertFailure(() -> create(adapter()), CONFLICT, 409, false);
        assertThat(failure.getMessage()).doesNotContain("User exists");
        assertOnlyRequest("POST", USERS_PATH);
    }

    @ParameterizedTest
    @CsvSource({
            "400, REJECTED, false",
            "401, AUTHENTICATION, false",
            "403, PERMISSION, false",
            "408, TIMEOUT, true",
            "429, REJECTED, false",
            "500, SERVER_ERROR, true",
            "503, SERVER_ERROR, true",
            "200, INVALID_RESPONSE, true"
    })
    void translatesCreateStatuses(int status, KeycloakProvisioningException.Reason reason, boolean uncertain) {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(status)));

        assertFailure(() -> create(adapter()), reason, status, uncertain);
        assertOnlyRequest("POST", USERS_PATH);
    }

    @Test
    void translatesLookupServerErrorsWithoutMarkingCreationUncertain() {
        keycloak.stubFor(correlationSearch().willReturn(serverError()));

        assertFailure(() -> adapter().findByCorrelation(CORRELATION), SERVER_ERROR, 500, false);
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void reportsUncertainCreateOnTimeoutAndLetsCallerReconcileByCorrelation() {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH)).willReturn(created().withFixedDelay(1500)));
        keycloak.stubFor(correlationSearch().willReturn(okJson("[" + user("CreatedUser", CORRELATION.toString()) + "]")));

        assertFailure(() -> create(adapter(Duration.ofMillis(350), () -> TOKEN)), TIMEOUT, null, true);
        assertOnlyRequest("POST", USERS_PATH);
        assertThat(adapter().findByCorrelation(CORRELATION))
                .contains(new KeycloakEmployeeProvisioningAdapter.Identity(ISSUER, "CreatedUser"));
        keycloak.verify(1, getRequestedFor(urlPathEqualTo(USERS_PATH)));
        assertThat(keycloak.getAllServeEvents()).hasSize(2);
    }

    @Test
    void reportsDroppedCreateResponseWithoutReplayingThePost() {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));

        assertFailure(() -> create(adapter()), TRANSPORT, null, true);
        assertOnlyRequest("POST", USERS_PATH);
    }

    @Test
    void doesNotForwardCredentialsOrCreateToARedirect() {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH))
                .willReturn(aResponse().withStatus(307).withHeader("Location", "/unexpected")));

        assertFailure(() -> create(adapter()), INVALID_RESPONSE, 307, true);
        assertOnlyRequest("POST", USERS_PATH);
    }

    @Test
    void rejectsRawNonAsciiInCreateLocation() {
        keycloak.stubFor(post(urlEqualTo(USERS_PATH))
                .willReturn(created().withHeader("Location", USERS_PATH + "/équipe")));

        assertFailure(() -> create(adapter()), INVALID_RESPONSE, 201, true);
        assertOnlyRequest("POST", USERS_PATH);
    }

    @ParameterizedTest
    @ValueSource(strings = {"000 Invalid", "099 Invalid", "2010 Invalid", "bad Invalid"})
    void preservesUncertainCreateWhenTheWireStatusIsMalformed(String status) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout((int) READ_TIMEOUT.toMillis());
            var received = executor.submit(() -> {
                try (var connection = server.accept()) {
                    connection.setSoTimeout((int) READ_TIMEOUT.toMillis());
                    var input = new BufferedReader(new InputStreamReader(
                            connection.getInputStream(), StandardCharsets.ISO_8859_1));
                    var headers = input.lines().takeWhile(line -> !line.isEmpty()).toList();
                    int bodyLength = headers.stream()
                            .filter(line -> line.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length()))
                            .mapToInt(line -> Integer.parseInt(line.substring("Content-Length:".length()).strip()))
                            .findFirst().orElseThrow();
                    assertThat(input.skip(bodyLength)).isEqualTo(bodyLength);
                    String response = """
                            HTTP/1.1 %s
                            Location: %s/CreatedUser
                            Content-Length: 0
                            Connection: close

                            """.formatted(status, USERS_PATH).replace("\n", "\r\n");
                    connection.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    return headers.getFirst();
                }
            });
            var configuration = new KeycloakAdminClientConfiguration(URI.create(ISSUER),
                    URI.create("http://127.0.0.1:" + server.getLocalPort() + REALM_PATH),
                    Duration.ofSeconds(2), READ_TIMEOUT);
            var adapter = new KeycloakEmployeeProvisioningAdapter(configuration, () -> TOKEN);

            assertFailure(() -> create(adapter), INVALID_RESPONSE, null, true);
            assertThat(received.get(3, TimeUnit.SECONDS)).isEqualTo("POST " + USERS_PATH + " HTTP/1.1");
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "/auth/admin/realms/carzoneauto-internal/users/",
            "/auth/admin/realms/carzoneauto-internal/users/bad%ZZ",
            "/auth/admin/realms/carzoneauto-internal/users/bad%FF",
            "/auth/admin/realms/carzoneauto-internal/users/id/extra",
            "https://unrelated.example.test/auth/admin/realms/carzoneauto-internal/users/id"
    })
    void reportsUncertainCreateWhenLocationIsUnusable(String location) {
        var response = created();
        if (location != null) {
            response.withHeader("Location", location);
        }
        keycloak.stubFor(post(urlEqualTo(USERS_PATH)).willReturn(response));

        assertFailure(() -> create(adapter()), INVALID_RESPONSE, 201, true);
        assertOnlyRequest("POST", USERS_PATH);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "null",
            "{}",
            "[null]",
            "[] []",
            "[{not-json}]",
            """
            [{"id":"same-email","email":"employee@example.test","attributes":{}}]
            """,
            """
            [{"id":12,"attributes":{"provisioning_correlation_id":["%s"]}}]
            """,
            """
            [{"id":" ","attributes":{"provisioning_correlation_id":["%s"]}}]
            """,
            """
            [{"id":"a","attributes":{"provisioning_correlation_id":"%s"}}]
            """,
            """
            [{"id":"a","attributes":{"provisioning_correlation_id":["other","%s"]}}]
            """,
            """
            [{"id":"a","id":"b","attributes":{"provisioning_correlation_id":["%s"]}}]
            """
    })
    void rejectsMalformedLookupResults(String body) {
        keycloak.stubFor(correlationSearch().willReturn(okJson(body.formatted(CORRELATION))));

        assertFailure(() -> adapter().findByCorrelation(CORRELATION), INVALID_RESPONSE, 200, false);
        assertOnlyRequest("GET", USERS_PATH);
    }

    @Test
    void translatesMissingCredentialsBeforeSendingARequest() {
        var failure = assertFailure(() -> create(adapter(READ_TIMEOUT, () -> {
            throw new IllegalStateException("sensitive upstream credential message");
        })), AUTHENTICATION, null, false);
        assertThat(failure.getMessage()).doesNotContain("sensitive upstream credential message");
        assertThat(keycloak.getAllServeEvents()).isEmpty();
    }

    @Test
    void supportedExecutionDiagnosticsDoNotLogCredentialsOrRemoteData() {
        String remoteData = "synthetic-sensitive-response";
        keycloak.stubFor(post(urlEqualTo(USERS_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .willReturn(serverError().withHeader("X-Remote-Detail", remoteData).withBody(remoteData)));
        var logger = (Logger) LoggerFactory.getLogger("org.apache.hc.client5.http.impl.classic");
        Level previousLevel = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        logger.setLevel(Level.DEBUG);
        try {
            assertFailure(() -> create(adapter()), SERVER_ERROR, 500, true);
            assertOnlyRequest("POST", USERS_PATH);
            assertThat(events.list).isNotEmpty().allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(TOKEN, remoteData);
                if (event.getThrowableProxy() != null) {
                    assertThat(ThrowableProxyUtil.asString(event.getThrowableProxy())).doesNotContain(TOKEN, remoteData);
                }
            });
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(events);
            events.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.apache.hc.client5.http.headers", "org.apache.hc.client5.http.wire"})
    void refusesToSendCredentialsWhenTransportDumpingIsEnabled(String category) {
        var logger = (Logger) LoggerFactory.getLogger(category);
        Level previousLevel = logger.getLevel();
        var adapter = adapter();
        logger.setLevel(Level.DEBUG);
        try {
            var failure = assertThrows(IllegalStateException.class, () -> create(adapter));
            assertThat(failure.getMessage()).contains("diagnostics").doesNotContain(TOKEN);
            assertThat(keycloak.getAllServeEvents()).isEmpty();
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    private static MappingBuilder correlationSearch() {
        return get(urlPathEqualTo(USERS_PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withQueryParam("q", equalTo("provisioning_correlation_id:" + CORRELATION))
                .withQueryParam("email", absent())
                .withQueryParam("search", absent())
                .withQueryParam("exact", equalTo("true"))
                .withQueryParam("max", equalTo("100"))
                .withQueryParam("briefRepresentation", equalTo("false"));
    }

    private static String user(String id, String correlation) {
        return """
                {"id":"%s","email":"%s","attributes":{"provisioning_correlation_id":["%s"]}}
                """.formatted(id, EMAIL, correlation);
    }

    private static KeycloakEmployeeProvisioningAdapter adapter() {
        return adapter(READ_TIMEOUT, () -> TOKEN);
    }

    private static KeycloakEmployeeProvisioningAdapter adapter(Duration readTimeout, Supplier<String> token) {
        var configuration = new KeycloakAdminClientConfiguration(URI.create(ISSUER),
                URI.create(baseUrl() + REALM_PATH), Duration.ofSeconds(2), readTimeout);
        return new KeycloakEmployeeProvisioningAdapter(configuration, token);
    }

    private static String baseUrl() {
        return "http://127.0.0.1:" + keycloak.getPort();
    }

    private static KeycloakEmployeeProvisioningAdapter.Identity create(KeycloakEmployeeProvisioningAdapter adapter) {
        return adapter.createEmployee(EMAIL, "Casey", "Taylor", CORRELATION);
    }

    private static void assertOnlyRequest(String method, String path) {
        assertThat(keycloak.getAllServeEvents()).singleElement().satisfies(event -> {
            assertThat(event.getRequest().getMethod().getName()).isEqualTo(method);
            assertThat(event.getRequest().getUrl()).startsWith(path);
        });
    }

    private static KeycloakProvisioningException assertFailure(
            Executable operation, KeycloakProvisioningException.Reason reason,
            Integer status, boolean uncertain) {
        var failure = assertThrows(KeycloakProvisioningException.class, operation);
        assertThat(failure.reason()).isEqualTo(reason);
        assertThat(failure.httpStatus()).isEqualTo(status);
        assertThat(failure.creationMayHaveSucceeded()).isEqualTo(uncertain);
        assertThat(failure.getCause()).isNull();
        return failure;
    }
}
