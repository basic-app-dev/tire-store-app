package com.tirestore.keycloak.validation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;

import org.keycloak.validate.ValidationContext;
import org.keycloak.validate.ValidationError;
import org.keycloak.validate.ValidatorConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class EmployeeEmailValidatorTest {

    private EmployeeEmailValidator validator;

    private KeycloakSession session;
    private RealmProvider realmProvider;
    private UserProvider userProvider;
    private RealmModel internalRealm;
    private ValidationContext context;
    private ValidatorConfig config;

    @BeforeEach
    void setUp() {
        validator = new EmployeeEmailValidator();

        session = mock(KeycloakSession.class);
        realmProvider = mock(RealmProvider.class);
        userProvider = mock(UserProvider.class);
        internalRealm = mock(RealmModel.class);
        context = mock(ValidationContext.class);
        config = mock(ValidatorConfig.class);

        when(context.getSession()).thenReturn(session);
        when(session.realms()).thenReturn(realmProvider);
        when(session.users()).thenReturn(userProvider);

        when(realmProvider.getRealmByName(
                "carzoneauto-internal"
        )).thenReturn(internalRealm);
    }

    @Test
    void returnsCorrectValidatorId() {
        assertEquals(
                "employee-email-guard",
                validator.getId()
        );
    }

    @Test
    void allowsUnusedEmail() {
        when(userProvider.getUserByEmail(
                internalRealm,
                "customer@example.com"
        )).thenReturn(null);

        validate("customer@example.com");

        verify(context, never())
                .addError(any(ValidationError.class));
    }

    @Test
    void rejectsExistingEmployeeEmail() {
        UserModel employee = mock(UserModel.class);

        when(userProvider.getUserByEmail(
                internalRealm,
                "employee@example.com"
        )).thenReturn(employee);

        validate("employee@example.com");

        verify(context)
                .addError(any(ValidationError.class));
    }

    @Test
    void normalizesEmailBeforeLookup() {
        UserModel employee = mock(UserModel.class);

        when(userProvider.getUserByEmail(
                internalRealm,
                "employee@example.com"
        )).thenReturn(employee);

        validate(" EMPLOYEE@EXAMPLE.COM ");

        verify(userProvider).getUserByEmail(
                internalRealm,
                "employee@example.com"
        );

        verify(context)
                .addError(any(ValidationError.class));
    }

    @Test
    void rejectsInactiveEmployeeEmail() {
        UserModel employee = mock(UserModel.class);

        when(employee.isEnabled()).thenReturn(false);

        when(userProvider.getUserByEmail(
                internalRealm,
                "inactive@example.com"
        )).thenReturn(employee);

        validate("inactive@example.com");

        verify(context)
                .addError(any(ValidationError.class));
    }

    @Test
    void rejectsWhenInternalRealmIsMissing() {
        when(realmProvider.getRealmByName(
                "carzoneauto-internal"
        )).thenReturn(null);

        validate("customer@example.com");

        verify(context)
                .addError(any(ValidationError.class));

        verifyNoInteractions(userProvider);
    }

    @Test
    void rejectsWhenUserLookupFails() {
        when(userProvider.getUserByEmail(
                internalRealm,
                "customer@example.com"
        )).thenThrow(
                new IllegalStateException("Lookup failed")
        );

        validate("customer@example.com");

        verify(context)
                .addError(any(ValidationError.class));
    }

    @Test
    void delegatesBlankEmailToNativeValidation() {
        validate(" ");

        verifyNoInteractions(userProvider);
        verifyNoInteractions(realmProvider);

        verify(context, never())
                .addError(any(ValidationError.class));
    }

    private void validate(String email) {
        validator.doValidate(
                email,
                "email",
                context,
                config
        );
    }
}
