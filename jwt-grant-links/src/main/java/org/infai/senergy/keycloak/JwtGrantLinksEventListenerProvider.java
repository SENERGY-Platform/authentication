package org.infai.senergy.keycloak;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jboss.logging.Logger;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.KeycloakSessionTask;
import org.keycloak.models.utils.KeycloakModelUtils;

public class JwtGrantLinksEventListenerProvider implements EventListenerProvider {

    private static final Logger LOG = Logger.getLogger(JwtGrantLinksEventListenerProvider.class);

    private static final Pattern USER_CREATED = Pattern.compile("^users/([^/]+)$");
    private static final Pattern LINK_REMOVED = Pattern.compile("^users/([^/]+)/federated-identity/([^/]+)$");

    /** Runs a task in its own transaction; replaceable for tests. */
    interface JobRunner {
        void run(KeycloakSessionFactory factory, KeycloakSessionTask task);
    }

    private final KeycloakSession session;
    private final JobRunner runner;

    public JwtGrantLinksEventListenerProvider(KeycloakSession session) {
        this(session, KeycloakModelUtils::runJobInTransaction);
    }

    JwtGrantLinksEventListenerProvider(KeycloakSession session, JobRunner runner) {
        this.session = session;
        this.runner = runner;
    }

    @Override
    public void onEvent(Event event) {
        try {
            if (event.getType() == EventType.REGISTER) {
                schedule(event.getRealmId(), event.getUserId());
            } else if (event.getType() == EventType.REMOVE_FEDERATED_IDENTITY
                    && event.getDetails() != null
                    && GrantLinker.isGrantAlias(event.getDetails().get(Details.IDENTITY_PROVIDER))) {
                schedule(event.getRealmId(), event.getUserId());
            }
        } catch (Exception e) {
            LOG.error("jwt-grant-links: could not handle user event", e);
        }
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        try {
            if (event.getResourceType() != ResourceType.USER || event.getResourcePath() == null) {
                return;
            }
            String path = event.getResourcePath();
            if (event.getOperationType() == OperationType.CREATE) {
                Matcher m = USER_CREATED.matcher(path);
                if (m.matches()) {
                    schedule(event.getRealmId(), m.group(1));
                }
            } else if (event.getOperationType() == OperationType.DELETE) {
                Matcher m = LINK_REMOVED.matcher(path);
                if (m.matches() && GrantLinker.isGrantAlias(m.group(2))) {
                    schedule(event.getRealmId(), m.group(1));
                }
            }
        } catch (Exception e) {
            LOG.error("jwt-grant-links: could not handle admin event", e);
        }
    }

    /** Defers the linking until the triggering transaction has committed, then runs it in a new one. */
    private void schedule(String realmId, String userId) {
        if (realmId == null || userId == null) {
            return;
        }
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        session.getTransactionManager().enlistAfterCompletion(new AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                try {
                    runner.run(factory, s -> GrantLinker.linkUser(s, realmId, userId));
                } catch (Exception e) {
                    LOG.errorf(e, "jwt-grant-links: linking user %s in realm %s failed", userId, realmId);
                }
            }

            @Override
            protected void rollbackImpl() {
                // triggering transaction failed, nothing to link
            }
        });
    }

    @Override
    public void close() {
    }
}
