package org.infai.senergy.keycloak;

import java.util.List;

import org.jboss.logging.Logger;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.IdentityProviderModel;
import org.keycloak.models.IdentityProviderQuery;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

/**
 * Job logic: links a user to every grant IdP (alias prefix {@code jwt-grant-}) it is not yet linked to.
 * Runs inside a session whose transaction is already open.
 */
final class GrantLinker {

    static final String GRANT_PREFIX = "jwt-grant-";

    private static final Logger LOG = Logger.getLogger(GrantLinker.class);

    private GrantLinker() {
    }

    static boolean isGrantAlias(String alias) {
        return alias != null && alias.startsWith(GRANT_PREFIX);
    }

    /** Never throws; errors are logged and the user is left as is. */
    static void linkUser(KeycloakSession session, String realmId, String userId) {
        try {
            RealmModel realm = session.realms().getRealm(realmId);
            if (realm == null) {
                return;
            }
            session.getContext().setRealm(realm);
            UserModel user = session.users().getUserById(realm, userId);
            if (user == null) {
                return;
            }
            List<String> aliases = session.identityProviders()
                    .getAllStream(IdentityProviderQuery.any(), null, null)
                    .map(IdentityProviderModel::getAlias)
                    .filter(GrantLinker::isGrantAlias)
                    .toList();
            for (String alias : aliases) {
                if (session.users().getFederatedIdentity(realm, user, alias) == null) {
                    session.users().addFederatedIdentity(realm, user,
                            new FederatedIdentityModel(alias, user.getId(), user.getUsername()));
                }
            }
        } catch (Exception e) {
            LOG.errorf(e, "Could not link user %s in realm %s to the jwt-grant identity providers", userId, realmId);
        }
    }
}
