package tpzuk.eodh.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.ws.rs.core.MultivaluedHashMap;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.authentication.requiredactions.WebAuthnPasswordlessRegisterFactory;
import org.keycloak.common.util.Time;
import org.keycloak.credential.CredentialModel;
import org.keycloak.forms.login.LoginFormsProvider;
import org.keycloak.http.HttpRequest;
import org.keycloak.models.ClientModel;
import org.keycloak.models.Constants;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RequiredActionConfigModel;
import org.keycloak.models.RequiredActionProviderModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.models.WebAuthnPolicy;
import org.keycloak.models.credential.WebAuthnCredentialModel;
import org.keycloak.protocol.oidc.OIDCLoginProtocol;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.services.managers.AuthenticationManager;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.userprofile.ValidationException;

class SetupPromptRequiredActionTest {

    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private final SetupPromptRequiredAction action = new SetupPromptRequiredAction();
    private final SetupPromptRequiredAction.Factory factory = new SetupPromptRequiredAction.Factory();

    private final RequiredActionContext context = mock(RequiredActionContext.class);
    private final AuthenticationSessionModel authSession = mock(AuthenticationSessionModel.class);
    private final RealmModel realm = mock(RealmModel.class);
    private final UserModel user = mock(UserModel.class);
    private final SubjectCredentialManager credentials = mock(SubjectCredentialManager.class);
    private final HttpRequest request = mock(HttpRequest.class);
    private final LoginFormsProvider form = mock(LoginFormsProvider.class, RETURNS_SELF);
    private final WebAuthnPolicy policy = new WebAuthnPolicy();
    private final RequiredActionProviderModel register = new RequiredActionProviderModel();
    private final Map<String, String> config = new HashMap<>();
    private final MultivaluedHashMap<String, String> formParams = new MultivaluedHashMap<>();

    @BeforeEach
    void setUp() {
        when(context.getAuthenticationSession()).thenReturn(authSession);
        when(context.getRealm()).thenReturn(realm);
        when(context.getUser()).thenReturn(user);
        when(context.getHttpRequest()).thenReturn(request);
        when(context.form()).thenReturn(form);
        when(request.getDecodedFormParameters()).thenReturn(formParams);

        RequiredActionConfigModel configModel = new RequiredActionConfigModel();
        configModel.setConfig(config);
        when(context.getConfig()).thenReturn(configModel);

        when(authSession.getRedirectUri()).thenReturn("https://app.example.com/callback");

        policy.setPasskeysEnabled(true);
        when(realm.getWebAuthnPolicyPasswordless()).thenReturn(policy);
        register.setProviderId(WebAuthnPasswordlessRegisterFactory.PROVIDER_ID);
        register.setAlias(WebAuthnPasswordlessRegisterFactory.PROVIDER_ID);
        register.setEnabled(true);
        when(realm.getRequiredActionProvidersStream()).thenAnswer(i -> Stream.of(register));

        when(user.credentialManager()).thenReturn(credentials);
        when(credentials.getStoredCredentialsByTypeStream(WebAuthnCredentialModel.TYPE_PASSWORDLESS))
                .thenAnswer(i -> Stream.empty());
    }

    private void assertPrompted() {
        action.evaluateTriggers(context);
        verify(authSession).addRequiredAction(SetupPromptRequiredAction.PROVIDER_ID);
        verify(authSession).setAuthNote(SetupPromptRequiredAction.HANDLED_NOTE, "true");
    }

    private void assertNotPrompted() {
        action.evaluateTriggers(context);
        verify(authSession, never()).addRequiredAction(anyString());
    }

    private static String today(int plusDays) {
        return LocalDate.now(ZoneOffset.UTC).plusDays(plusDays).toString();
    }

    // Triggers

    @Test
    void promptsAfterInteractiveSignIn() {
        assertPrompted();
    }

    @Test
    void skipsWhenAlreadyHandled() {
        when(authSession.getAuthNote(SetupPromptRequiredAction.HANDLED_NOTE)).thenReturn("true");
        assertNotPrompted();
    }

    @Test
    void skipsWithoutRedirectUri() {
        // The password grant creates its authentication session without one.
        when(authSession.getRedirectUri()).thenReturn(null);
        assertNotPrompted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "none consent"})
    void skipsPromptNone(String prompt) {
        when(authSession.getClientNote(OIDCLoginProtocol.PROMPT_PARAM)).thenReturn(prompt);
        assertNotPrompted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"login", "consent"})
    void promptsWithOtherPromptValues(String prompt) {
        when(authSession.getClientNote(OIDCLoginProtocol.PROMPT_PARAM)).thenReturn(prompt);
        assertPrompted();
    }

    @Test
    void skipsSsoCookieReuse() {
        when(authSession.getAuthNote(AuthenticationManager.SSO_AUTH)).thenReturn("user-id");
        assertNotPrompted();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        AuthenticationManager.END_AFTER_REQUIRED_ACTIONS,
        AuthenticationManager.SET_REDIRECT_URI_AFTER_REQUIRED_ACTIONS
    })
    void skipsActionTokenSessions(String note) {
        when(authSession.getAuthNote(note)).thenReturn("true");
        assertNotPrompted();
    }

    @Test
    void skipsAppInitiatedActionForTheWholeSession() {
        // Cancelling the action removes kc_action, so the decision has to outlive it.
        when(authSession.getClientNote(Constants.KC_ACTION)).thenReturn("webauthn-register-passwordless");
        assertNotPrompted();
        verify(authSession).setAuthNote(SetupPromptRequiredAction.HANDLED_NOTE, "true");
    }

    @Test
    void skipsWhenPasskeysOff() {
        policy.setPasskeysEnabled(false);
        assertNotPrompted();
    }

    @Test
    void skipsWhenPasskeysUnset() {
        policy.setPasskeysEnabled(null);
        assertNotPrompted();
    }

    @Test
    void skipsWhenPasskeyRegistrationDisabled() {
        register.setEnabled(false);
        assertNotPrompted();
    }

    @Test
    void skipsWhenPasskeyRegistrationMissing() {
        when(realm.getRequiredActionProvidersStream()).thenAnswer(i -> Stream.empty());
        assertNotPrompted();
    }

    @Test
    void skipsUserWithPasskey() {
        when(credentials.getStoredCredentialsByTypeStream(WebAuthnCredentialModel.TYPE_PASSWORDLESS))
                .thenAnswer(i -> Stream.of(new CredentialModel()));
        assertNotPrompted();
    }

    @Test
    void skipsWithoutUser() {
        when(context.getUser()).thenReturn(null);
        assertNotPrompted();
    }

    @Test
    void promptsUserWithConfiguredRole() {
        RoleModel role = mock(RoleModel.class);
        when(realm.getRole("hub-user")).thenReturn(role);
        when(user.hasRole(role)).thenReturn(true);
        config.put(SetupPromptRequiredAction.ROLE, "hub-user");
        assertPrompted();
    }

    @Test
    void skipsUserWithoutConfiguredRole() {
        when(realm.getRole("hub-user")).thenReturn(mock(RoleModel.class));
        config.put(SetupPromptRequiredAction.ROLE, "hub-user");
        assertNotPrompted();
    }

    @Test
    void skipsEveryoneWhenConfiguredRoleIsMissing() {
        config.put(SetupPromptRequiredAction.ROLE, "deleted-role");
        assertNotPrompted();
    }

    @Test
    void skipsSnoozedUser() {
        when(user.getFirstAttribute(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE))
                .thenReturn(Long.toString(Time.currentTimeMillis() + DAY_MS));
        assertNotPrompted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "", "soon"})
    void promptsWhenSnoozeIsOverOrInvalid(String snoozedUntil) {
        when(user.getFirstAttribute(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE)).thenReturn(snoozedUntil);
        assertPrompted();
    }

    @Test
    void skipsDeclinedUser() {
        when(user.getFirstAttribute(SetupPromptRequiredAction.DECLINED_ATTRIBUTE)).thenReturn("true");
        assertNotPrompted();
    }

    @Test
    void untilModeHonoursSnoozeBeforeTheDate() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(0));
        when(user.getFirstAttribute(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE))
                .thenReturn(Long.toString(Time.currentTimeMillis() + DAY_MS));
        assertNotPrompted();
    }

    @Test
    void untilModeIgnoresSnoozeAfterTheDate() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(-1));
        when(user.getFirstAttribute(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE))
                .thenReturn(Long.toString(Time.currentTimeMillis() + DAY_MS));
        assertPrompted();
    }

    @Test
    void untilModeIgnoresDecline() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(10));
        when(user.getFirstAttribute(SetupPromptRequiredAction.DECLINED_ATTRIBUTE)).thenReturn("true");
        assertPrompted();
    }

    @Test
    void neverModeIgnoresSnoozeAndDecline() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "never");
        when(user.getFirstAttribute(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE))
                .thenReturn(Long.toString(Time.currentTimeMillis() + DAY_MS));
        when(user.getFirstAttribute(SetupPromptRequiredAction.DECLINED_ATTRIBUTE)).thenReturn("true");
        assertPrompted();
    }

    @Test
    void worksWithoutConfig() {
        when(context.getConfig()).thenReturn(null);
        assertPrompted();
    }

    // Page

    @Test
    void alwaysModeOffersEveryChoice() {
        action.requiredActionChallenge(context);

        verify(form).setAttribute("skipMode", "always");
        verify(form).setAttribute("skipUntil", null);
        verify(form).setAttribute("notNowAllowed", true);
        verify(form).setAttribute("declineAllowed", true);
        verify(form).createForm(SetupPromptRequiredAction.FORM);
    }

    @Test
    void untilModeOffersNotNowUntilTheDate() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(0));

        action.requiredActionChallenge(context);

        verify(form).setAttribute("skipMode", "until");
        verify(form).setAttribute("skipUntil", today(0));
        verify(form).setAttribute("notNowAllowed", true);
        verify(form).setAttribute("declineAllowed", false);
    }

    @Test
    void untilModeHidesNotNowAfterTheDate() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(-1));

        action.requiredActionChallenge(context);

        verify(form).setAttribute("notNowAllowed", false);
        verify(form).setAttribute("declineAllowed", false);
    }

    @Test
    void neverModeOffersOnlyAdd() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "never");

        action.requiredActionChallenge(context);

        verify(form).setAttribute("skipMode", "never");
        verify(form).setAttribute("notNowAllowed", false);
        verify(form).setAttribute("declineAllowed", false);
    }

    // Choices

    @Test
    void addStartsPasskeyRegistrationAsAppInitiatedAction() {
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "add");

        action.processAction(context);

        verify(authSession).setClientNote(Constants.KC_ACTION, WebAuthnPasswordlessRegisterFactory.PROVIDER_ID);
        verify(context).success();
        verify(user, never()).setSingleAttribute(anyString(), anyString());
    }

    @Test
    void addWithoutPasskeyRegistrationOnlyFinishes() {
        register.setEnabled(false);
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "add");

        action.processAction(context);

        verify(authSession, never()).setClientNote(anyString(), anyString());
        verify(context).success();
    }

    @Test
    void notNowSnoozesForConfiguredDays() {
        config.put(SetupPromptRequiredAction.SNOOZE_DAYS, "7");
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "not-now");
        long before = Time.currentTimeMillis();

        action.processAction(context);

        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(user).setSingleAttribute(eq(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE), value.capture());
        long snoozedUntil = Long.parseLong(value.getValue());
        assertTrue(snoozedUntil >= before + 7 * DAY_MS);
        assertTrue(snoozedUntil <= Time.currentTimeMillis() + 7 * DAY_MS);
        verify(context).success();
    }

    @Test
    void notNowDefaultsToThirtyDays() {
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "not-now");
        long before = Time.currentTimeMillis();

        action.processAction(context);

        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(user).setSingleAttribute(eq(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE), value.capture());
        long snoozedUntil = Long.parseLong(value.getValue());
        assertTrue(snoozedUntil >= before + 30 * DAY_MS);
        assertTrue(snoozedUntil <= Time.currentTimeMillis() + 30 * DAY_MS);
    }

    @Test
    void declineStopsThePrompt() {
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "decline");

        action.processAction(context);

        verify(user).setSingleAttribute(SetupPromptRequiredAction.DECLINED_ATTRIBUTE, "true");
        verify(context).success();
    }

    @Test
    void untilModeAcceptsNotNowBeforeTheDate() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(0));
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "not-now");

        action.processAction(context);

        verify(user).setSingleAttribute(eq(SetupPromptRequiredAction.SNOOZED_UNTIL_ATTRIBUTE), anyString());
        verify(context).success();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-now", "decline"})
    void untilModeRejectsSkippingAfterTheDate(String choice) {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(-1));
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, choice);

        action.processAction(context);

        assertRendered();
    }

    @Test
    void untilModeRejectsDecline() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "until");
        config.put(SetupPromptRequiredAction.SKIP_UNTIL, today(10));
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "decline");

        action.processAction(context);

        assertRendered();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-now", "decline"})
    void neverModeRejectsSkipping(String choice) {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "never");
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, choice);

        action.processAction(context);

        assertRendered();
    }

    @Test
    void neverModeAcceptsAdd() {
        config.put(SetupPromptRequiredAction.SKIP_MODE, "never");
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "add");

        action.processAction(context);

        verify(context).success();
    }

    @Test
    void unknownChoiceRendersThePageAgain() {
        formParams.putSingle(SetupPromptRequiredAction.CHOICE_PARAM, "later");

        action.processAction(context);

        assertRendered();
    }

    private void assertRendered() {
        verify(form).createForm(SetupPromptRequiredAction.FORM);
        verify(context).challenge(any());
        verify(context, never()).success();
        verify(user, never()).setSingleAttribute(anyString(), anyString());
    }

    // Config

    private RequiredActionConfigModel configModel(Map<String, String> values) {
        RequiredActionConfigModel model = new RequiredActionConfigModel();
        model.setConfig(new HashMap<>(values));
        return model;
    }

    @Test
    void acceptsValidConfig() {
        when(realm.getRole("hub-user")).thenReturn(mock(RoleModel.class));
        factory.validateConfig(null, realm, configModel(Map.of(
                "role", "hub-user", "skipMode", "until", "skipUntil", "2027-01-31", "snoozeDays", "14")));
        factory.validateConfig(null, realm, configModel(Map.of()));
    }

    @Test
    void acceptsClientRole() {
        ClientModel client = mock(ClientModel.class);
        when(realm.getClientByClientId("app")).thenReturn(client);
        when(client.getRole("member")).thenReturn(mock(RoleModel.class));
        factory.validateConfig(null, realm, configModel(Map.of("role", "app.member")));
    }

    @Test
    void rejectsUnknownRole() {
        assertThrows(ValidationException.class,
                () -> factory.validateConfig(null, realm, configModel(Map.of("role", "nobody"))));
    }

    @Test
    void rejectsUnknownSkipMode() {
        assertThrows(ValidationException.class,
                () -> factory.validateConfig(null, realm, configModel(Map.of("skipMode", "sometimes"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "31/01/2027", "2027-02-30"})
    void untilModeNeedsAValidDate(String skipUntil) {
        assertThrows(ValidationException.class, () -> factory.validateConfig(null, realm,
                configModel(Map.of("skipMode", "until", "skipUntil", skipUntil))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "a week"})
    void rejectsInvalidSnoozeDays(String snoozeDays) {
        assertThrows(ValidationException.class,
                () -> factory.validateConfig(null, realm, configModel(Map.of("snoozeDays", snoozeDays))));
    }

    @Test
    void configHasNoMaxAuthAge() {
        assertEquals(
                List.of("role", "skipMode", "skipUntil", "snoozeDays"),
                factory.getConfigMetadata().stream().map(ProviderConfigProperty::getName).toList());
    }
}
