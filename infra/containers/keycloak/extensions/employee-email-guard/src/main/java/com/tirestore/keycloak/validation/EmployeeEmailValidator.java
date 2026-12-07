package com.tirestore.keycloak.validation;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.provider.ConfiguredProvider;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.validate.AbstractStringValidator;
import org.keycloak.validate.ValidationContext;
import org.keycloak.validate.ValidationError;
import org.keycloak.validate.ValidatorConfig;

import java.util.List;
import java.util.Locale;

public final class EmployeeEmailValidator
        extends AbstractStringValidator
        implements ConfiguredProvider {

    public static final String ID = "employee-email-guard";

    private static final String INTERNAL_REALM =
            "carzoneauto-internal";

    private static final String EMAIL_CONFLICT_MESSAGE =
            "An employee is already using this email address.";

    private static final String VALIDATION_UNAVAILABLE_MESSAGE =
            "Email validation is temporarily unavailable. "
                    + "Please try again later.";

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public String getHelpText() {
        return "Prevents customer registration and email "
                + "updates using an existing employee email.";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return List.of();
    }

    @Override
    protected void doValidate(
            String value,
            String inputHint,
            ValidationContext context,
            ValidatorConfig config
    ) {
        if (value.isBlank()) {
            return;
        }

        String normalizedEmail = value.trim()
                .toLowerCase(Locale.ROOT);

        KeycloakSession session = context.getSession();

        try {
            RealmModel internalRealm = session.realms()
                    .getRealmByName(INTERNAL_REALM);

            if (internalRealm == null) {
                reject(
                        inputHint,
                        context,
                        VALIDATION_UNAVAILABLE_MESSAGE
                );
                return;
            }

            boolean employeeEmailExists = session.users()
                    .getUserByEmail(
                            internalRealm,
                            normalizedEmail
                    ) != null;

            if (employeeEmailExists) {
                reject(
                        inputHint,
                        context,
                        EMAIL_CONFLICT_MESSAGE
                );
            }

        } catch (RuntimeException exception) {
            reject(
                    inputHint,
                    context,
                    VALIDATION_UNAVAILABLE_MESSAGE
            );
        }
    }

    private void reject(
            String inputHint,
            ValidationContext context,
            String message
    ) {
        context.addError(
                new ValidationError(
                        ID,
                        inputHint,
                        message
                )
        );
    }
}