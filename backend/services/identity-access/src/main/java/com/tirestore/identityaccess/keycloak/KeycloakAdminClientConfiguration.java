package com.tirestore.identityaccess.keycloak;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.impl.io.DefaultClassicHttpResponseFactory;
import org.apache.hc.core5.http.impl.io.DefaultHttpResponseParserFactory;
import org.apache.hc.core5.http.message.BasicLineParser;
import org.apache.hc.core5.http.message.StatusLine;
import org.apache.hc.core5.util.CharArrayBuffer;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Settings for an explicitly constructed Keycloak Admin REST adapter.
 *
 * <p>Keep Apache header and wire logging below DEBUG and JSSE plaintext tracing
 * disabled while administrative traffic is active. Apache request execution
 * diagnostics can remain enabled.
 */
public record KeycloakAdminClientConfiguration(URI issuer, URI adminRealmUri,
        Duration connectTimeout, Duration readTimeout) {

    public KeycloakAdminClientConfiguration {
        validateEndpoint(issuer);
        validateEndpoint(adminRealmUri);
        String issuerPath = issuer.getRawPath();
        int realmStart = issuerPath.lastIndexOf("/realms/");
        if (realmStart < 0 || !issuerPath.substring(realmStart + "/realms/".length()).matches("[^/]+")
                || !adminRealmUri.getRawPath().endsWith("/admin" + issuerPath.substring(realmStart))) {
            throw new IllegalArgumentException("Keycloak issuer and Admin REST URI must identify the same realm");
        }
        validateTimeout(connectTimeout);
        validateTimeout(readTimeout);
    }

    RestClient restClient(RestClient.Builder builder) {
        Timeout responseTimeout = Timeout.of(readTimeout);
        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setConnectionFactory(connectionFactory())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(connectTimeout))
                        .setSocketTimeout(responseTimeout)
                        .build())
                .build();
        var client = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setAuthenticationEnabled(false)
                        .setConnectionRequestTimeout(responseTimeout)
                        .setResponseTimeout(responseTimeout)
                        .build())
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableContentCompression()
                // This unbound adapter does not own an application shutdown lifecycle.
                .setConnectionReuseStrategy((request, response, context) -> false)
                .addExecInterceptorFirst("verifyKeycloakDiagnostics", (request, scope, chain) -> {
                    if (LoggerFactory.getLogger("org.apache.hc.client5.http.headers").isDebugEnabled()
                            || LoggerFactory.getLogger("org.apache.hc.client5.http.wire").isDebugEnabled()) {
                        throw new IllegalStateException("Keycloak Admin REST requires header and wire diagnostics below DEBUG");
                    }
                    return chain.proceed(request, scope);
                })
                .build();
        return builder.requestFactory(new HttpComponentsClientHttpRequestFactory(client)).build();
    }

    private static ManagedHttpClientConnectionFactory connectionFactory() {
        var lineParser = new BasicLineParser() {
            @Override
            public StatusLine parseStatusLine(CharArrayBuffer buffer) throws ParseException {
                StatusLine line = super.parseStatusLine(buffer);
                if (line.getStatusCode() < 100 || line.getStatusCode() > 599) {
                    throw new ParseException("Invalid HTTP response status");
                }
                return line;
            }
        };
        return ManagedHttpClientConnectionFactory.builder()
                .responseParserFactory(new DefaultHttpResponseParserFactory(
                        lineParser, DefaultClassicHttpResponseFactory.INSTANCE))
                .build();
    }

    private static void validateEndpoint(URI uri) {
        Objects.requireNonNull(uri);
        if (uri.getHost() == null || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.normalize().equals(uri)) {
            throw new IllegalArgumentException("Expected an absolute Keycloak HTTP endpoint without credentials");
        }
    }

    private static void validateTimeout(Duration timeout) {
        Objects.requireNonNull(timeout);
        if (timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("Keycloak timeouts must fit in a positive number of milliseconds");
        }
    }
}
