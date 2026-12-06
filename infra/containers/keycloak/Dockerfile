# Stage 1: Build and test the Keycloak extension.
FROM eclipse-temurin:25-jdk AS extension-builder

WORKDIR /build/employee-email-guard

COPY extensions/employee-email-guard/ ./

RUN chmod +x gradlew \
    && ./gradlew --no-daemon clean test jar

# Stage 2: Extend the official Keycloak image.
FROM quay.io/keycloak/keycloak:26.8.2

COPY --from=extension-builder \
    --chown=keycloak:keycloak \
    /build/employee-email-guard/build/libs/employee-email-guard.jar \
    /opt/keycloak/providers/employee-email-guard.jar

RUN /opt/keycloak/bin/kc.sh build --db=postgres
