package tpzuk.eodh.keycloak;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import org.keycloak.Config;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.authentication.RequiredActionFactory;
import org.keycloak.authentication.RequiredActionProvider;
import org.keycloak.authentication.requiredactions.WebAuthnPasswordlessRegisterFactory;
import org.keycloak.common.util.Time;
import org.keycloak.models.Constants;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RequiredActionConfigModel;
import org.keycloak.models.RequiredActionProviderModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.credential.WebAuthnCredentialModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.protocol.oidc.OIDCLoginProtocol;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.services.managers.AuthenticationManager;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.userprofile.ValidationException;
import org.keycloak.util.TokenUtil;
import org.keycloak.utils.RequiredActionHelper;
import org.keycloak.validate.ValidationError;

/// Asks users without a passkey to add one after an interactive sign-in.
///
/// The trigger adds the action to the authentication session only, so it never
/// reaches the user model and non-interactive sign-ins are not affected.
public class SetupPromptRequiredAction implements RequiredActionProvider {

    public static final String PROVIDER_ID = "eodh-setup-prompt";
    public static final String SNOOZED_UNTIL_ATTRIBUTE = "passkeyPromptSnoozedUntil";
    public static final String DECLINED_ATTRIBUTE = "passkeyPromptDeclined";

    static final String FORM = "eodh-setup-prompt.ftl";
    static final String CHOICE_PARAM = "choice";
    static final String CHOICE_ADD = "add";
    static final String CHOICE_NOT_NOW = "not-now";
    static final String CHOICE_DECLINE = "decline";

    static final String ROLE = "role";
    static final String SKIP_MODE = "skipMode";
    static final String SKIP_UNTIL = "skipUntil";
    static final String SNOOZE_DAYS = "snoozeDays";
    static final int DEFAULT_SNOOZE_DAYS = 30;

    // Triggers run again after every required action, including this one.
    static final String HANDLED_NOTE = "eodh-setup-prompt-handled";

    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    enum SkipMode {
        ALWAYS, UNTIL, NEVER;

        String value() {
            return name().toLowerCase(Locale.ROOT);
        }

        static SkipMode parse(String value) {
            for (SkipMode mode : values()) {
                if (mode.value().equals(value)) {
                    return mode;
                }
            }
            return null;
        }
    }

    record Settings(String role, SkipMode skipMode, LocalDate skipUntil, int snoozeDays) {

        static Settings from(RequiredActionConfigModel config) {
            String role = value(config, ROLE);
            SkipMode skipMode = SkipMode.parse(value(config, SKIP_MODE));
            return new Settings(
                    role,
                    skipMode == null ? SkipMode.ALWAYS : skipMode,
                    parseDate(value(config, SKIP_UNTIL)),
                    parseSnoozeDays(value(config, SNOOZE_DAYS)));
        }

        boolean notNowAllowed(long now) {
            return switch (skipMode) {
                case ALWAYS -> true;
                case UNTIL -> skipUntil != null && !today(now).isAfter(skipUntil);
                case NEVER -> false;
            };
        }

        boolean declineAllowed() {
            return skipMode == SkipMode.ALWAYS;
        }
    }

    @Override
    public void evaluateTriggers(RequiredActionContext context) {
        AuthenticationSessionModel authSession = context.getAuthenticationSession();
        if (authSession.getAuthNote(HANDLED_NOTE) != null) {
            return;
        }
        if (authSession.getClientNote(Constants.KC_ACTION) != null) {
            // Cancelling an app-initiated action removes kc_action before triggers run again.
            authSession.setAuthNote(HANDLED_NOTE, "true");
            return;
        }
        if (!isInteractiveSignIn(authSession)) {
            return;
        }

        RealmModel realm = context.getRealm();
        UserModel user = context.getUser();
        if (user == null || !passkeysAvailable(realm) || hasPasskey(user)) {
            return;
        }

        Settings settings = Settings.from(context.getConfig());
        if (!hasRole(realm, user, settings.role()) || isSkipped(user, settings, Time.currentTimeMillis())) {
            return;
        }

        authSession.setAuthNote(HANDLED_NOTE, "true");
        authSession.addRequiredAction(PROVIDER_ID);
    }

    static boolean isInteractiveSignIn(AuthenticationSessionModel authSession) {
        // The password grant and other back-channel grants have no redirect URI.
        // Email action links and standalone password resets set one of the last two notes.
        return authSession.getRedirectUri() != null
                && !TokenUtil.hasPrompt(authSession.getClientNote(OIDCLoginProtocol.PROMPT_PARAM),
                        OIDCLoginProtocol.PROMPT_VALUE_NONE)
                && authSession.getAuthNote(AuthenticationManager.SSO_AUTH) == null
                && authSession.getAuthNote(AuthenticationManager.END_AFTER_REQUIRED_ACTIONS) == null
                && authSession.getAuthNote(AuthenticationManager.SET_REDIRECT_URI_AFTER_REQUIRED_ACTIONS) == null;
    }

    static boolean passkeysAvailable(RealmModel realm) {
        if (!Boolean.TRUE.equals(realm.getWebAuthnPolicyPasswordless().isPasskeysEnabled())) {
            return false;
        }
        RequiredActionProviderModel register = RequiredActionHelper.getRequiredActionByProviderId(
                realm, WebAuthnPasswordlessRegisterFactory.PROVIDER_ID);
        return register != null && register.isEnabled();
    }

    static boolean hasPasskey(UserModel user) {
        return user.credentialManager()
                .getStoredCredentialsByTypeStream(WebAuthnCredentialModel.TYPE_PASSWORDLESS)
                .findAny()
                .isPresent();
    }

    static boolean hasRole(RealmModel realm, UserModel user, String roleName) {
        if (roleName == null) {
            return true;
        }
        RoleModel role = KeycloakModelUtils.getRoleFromString(realm, roleName);
        return role != null && user.hasRole(role);
    }

    static boolean isSkipped(UserModel user, Settings settings, long now) {
        if (settings.declineAllowed() && "true".equals(user.getFirstAttribute(DECLINED_ATTRIBUTE))) {
            return true;
        }
        return settings.notNowAllowed(now) && parseLong(user.getFirstAttribute(SNOOZED_UNTIL_ATTRIBUTE)) > now;
    }

    @Override
    public void requiredActionChallenge(RequiredActionContext context) {
        challenge(context, Settings.from(context.getConfig()));
    }

    private static void challenge(RequiredActionContext context, Settings settings) {
        context.challenge(context.form()
                .setAttribute("skipMode", settings.skipMode().value())
                .setAttribute("skipUntil", settings.skipMode() == SkipMode.UNTIL && settings.skipUntil() != null
                        ? settings.skipUntil().toString()
                        : null)
                .setAttribute("notNowAllowed", settings.notNowAllowed(Time.currentTimeMillis()))
                .setAttribute("declineAllowed", settings.declineAllowed())
                .createForm(FORM));
    }

    @Override
    public void processAction(RequiredActionContext context) {
        Settings settings = Settings.from(context.getConfig());
        String choice = context.getHttpRequest().getDecodedFormParameters().getFirst(CHOICE_PARAM);
        UserModel user = context.getUser();
        long now = Time.currentTimeMillis();

        if (CHOICE_ADD.equals(choice)) {
            // Keycloak fails on a kc_action that is not enabled in the realm.
            if (passkeysAvailable(context.getRealm())) {
                context.getAuthenticationSession().setClientNote(
                        Constants.KC_ACTION, WebAuthnPasswordlessRegisterFactory.PROVIDER_ID);
            }
            context.success();
        } else if (CHOICE_NOT_NOW.equals(choice) && settings.notNowAllowed(now)) {
            user.setSingleAttribute(SNOOZED_UNTIL_ATTRIBUTE,
                    Long.toString(now + settings.snoozeDays() * DAY_MS));
            context.success();
        } else if (CHOICE_DECLINE.equals(choice) && settings.declineAllowed()) {
            user.setSingleAttribute(DECLINED_ATTRIBUTE, "true");
            context.success();
        } else {
            challenge(context, settings);
        }
    }

    @Override
    public void close() {
    }

    private static String value(RequiredActionConfigModel config, String key) {
        String value = config == null ? null : config.getConfigValue(key);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static LocalDate today(long now) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC);
    }

    private static LocalDate parseDate(String value) {
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static int parseSnoozeDays(String value) {
        try {
            int days = value == null ? DEFAULT_SNOOZE_DAYS : Integer.parseInt(value);
            return days > 0 ? days : DEFAULT_SNOOZE_DAYS;
        } catch (NumberFormatException e) {
            return DEFAULT_SNOOZE_DAYS;
        }
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static class Factory implements RequiredActionFactory {

        private static final SetupPromptRequiredAction INSTANCE = new SetupPromptRequiredAction();

        private static final List<ProviderConfigProperty> CONFIG = ProviderConfigurationBuilder.create()
                .property()
                .name(ROLE)
                .label("Role")
                .helpText("Only prompt users with this role. Leave empty to prompt everyone.")
                .type(ProviderConfigProperty.ROLE_TYPE)
                .add()
                .property()
                .name(SKIP_MODE)
                .label("Skip mode")
                .helpText("always: users can choose Not now or Don't ask again. "
                        + "until: users can choose Not now until the skip until date. "
                        + "never: users must add a passkey.")
                .type(ProviderConfigProperty.LIST_TYPE)
                .options(SkipMode.ALWAYS.value(), SkipMode.UNTIL.value(), SkipMode.NEVER.value())
                .defaultValue(SkipMode.ALWAYS.value())
                .add()
                .property()
                .name(SKIP_UNTIL)
                .label("Skip until")
                .helpText("Last day, as YYYY-MM-DD in UTC, on which users can choose Not now. "
                        + "Required in until mode.")
                .type(ProviderConfigProperty.STRING_TYPE)
                .add()
                .property()
                .name(SNOOZE_DAYS)
                .label("Snooze days")
                .helpText("Days before a user who chose Not now is asked again.")
                .type(ProviderConfigProperty.STRING_TYPE)
                .defaultValue(Integer.toString(DEFAULT_SNOOZE_DAYS))
                .add()
                .build();

        @Override
        public RequiredActionProvider create(KeycloakSession session) {
            return INSTANCE;
        }

        @Override
        public String getId() {
            return PROVIDER_ID;
        }

        @Override
        public String getDisplayText() {
            return "EODH setup prompt";
        }

        @Override
        public List<ProviderConfigProperty> getConfigMetadata() {
            return CONFIG;
        }

        @Override
        public void validateConfig(KeycloakSession session, RealmModel realm, RequiredActionConfigModel model) {
            String role = value(model, ROLE);
            if (role != null && KeycloakModelUtils.getRoleFromString(realm, role) == null) {
                throw invalid(ROLE);
            }

            String skipModeValue = value(model, SKIP_MODE);
            SkipMode skipMode = SkipMode.parse(skipModeValue);
            if (skipModeValue != null && skipMode == null) {
                throw invalid(SKIP_MODE);
            }

            String skipUntil = value(model, SKIP_UNTIL);
            if ((skipMode == SkipMode.UNTIL || skipUntil != null) && parseDate(skipUntil) == null) {
                throw invalid(SKIP_UNTIL);
            }

            String snoozeDays = value(model, SNOOZE_DAYS);
            if (snoozeDays != null) {
                try {
                    if (Integer.parseInt(snoozeDays) < 1) {
                        throw invalid(SNOOZE_DAYS);
                    }
                } catch (NumberFormatException e) {
                    throw invalid(SNOOZE_DAYS);
                }
            }
        }

        private ValidationException invalid(String key) {
            return new ValidationException(new ValidationError(PROVIDER_ID, key, "error-invalid-value"));
        }

        @Override
        public void init(Config.Scope config) {
        }

        @Override
        public void postInit(KeycloakSessionFactory factory) {
        }

        @Override
        public void close() {
        }
    }
}
