package org.infai.senergy.keycloak;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.*;

class JwtGrantLinksTest {

    KeycloakSession session = mock(KeycloakSession.class);
    KeycloakSessionFactory factory = mock(KeycloakSessionFactory.class);
    KeycloakTransactionManager tm = mock(KeycloakTransactionManager.class);
    KeycloakContext context = mock(KeycloakContext.class);
    RealmProvider realms = mock(RealmProvider.class);
    UserProvider users = mock(UserProvider.class);
    IdentityProviderStorageProvider idps = mock(IdentityProviderStorageProvider.class);
    RealmModel realm = mock(RealmModel.class);
    UserModel user = mock(UserModel.class);
    JwtGrantLinksEventListenerProvider provider;

    @BeforeEach
    void setUp() {
        when(session.getKeycloakSessionFactory()).thenReturn(factory);
        when(session.getTransactionManager()).thenReturn(tm);
        when(session.getContext()).thenReturn(context);
        when(session.realms()).thenReturn(realms);
        when(session.users()).thenReturn(users);
        when(session.identityProviders()).thenReturn(idps);
        when(realms.getRealm("r1")).thenReturn(realm);
        when(users.getUserById(realm, "u1")).thenReturn(user);
        when(user.getId()).thenReturn("u1");
        when(user.getUsername()).thenReturn("alice");
        when(idps.getAllStream(any(IdentityProviderQuery.class), any(), any()))
                .thenAnswer(i -> Stream.of(idp("jwt-grant-a"), idp("jwt-grant-b"), idp("google")));
        // the job runs synchronously against the same mocked session
        provider = new JwtGrantLinksEventListenerProvider(session, (f, task) -> task.run(session));
    }

    static IdentityProviderModel idp(String alias) {
        IdentityProviderModel m = new IdentityProviderModel();
        m.setAlias(alias);
        return m;
    }

    /** Fires the after-completion transaction as the transaction manager would after a commit. */
    void commitDeferred() {
        var captor = org.mockito.ArgumentCaptor.forClass(KeycloakTransaction.class);
        verify(tm).enlistAfterCompletion(captor.capture());
        KeycloakTransaction tx = captor.getValue();
        tx.begin();
        tx.commit();
    }

    Event event(EventType type, Map<String, String> details) {
        Event e = new Event();
        e.setType(type);
        e.setRealmId("r1");
        e.setUserId("u1");
        e.setDetails(details);
        return e;
    }

    AdminEvent admin(ResourceType rt, OperationType op, String path) {
        AdminEvent e = new AdminEvent();
        e.setRealmId("r1");
        e.setResourceType(rt);
        e.setOperationType(op);
        e.setResourcePath(path);
        return e;
    }

    void assertLinked(String alias) {
        verify(users).addFederatedIdentity(eq(realm), eq(user), argThat(m ->
                m.getIdentityProvider().equals(alias) && m.getUserId().equals("u1") && m.getUserName().equals("alice")));
    }

    @Test
    void registerLinksAllGrantIdpsOnlyAfterCommit() {
        provider.onEvent(event(EventType.REGISTER, null));
        verify(users, never()).addFederatedIdentity(any(), any(), any());
        commitDeferred();
        assertLinked("jwt-grant-a");
        assertLinked("jwt-grant-b");
        verify(users, times(2)).addFederatedIdentity(any(), any(), any());
        verify(context).setRealm(realm);
    }

    @Test
    void existingLinkIsNotDuplicated() {
        when(users.getFederatedIdentity(realm, user, "jwt-grant-a"))
                .thenReturn(new FederatedIdentityModel("jwt-grant-a", "u1", "alice"));
        provider.onEvent(event(EventType.REGISTER, null));
        commitDeferred();
        assertLinked("jwt-grant-b");
        verify(users, times(1)).addFederatedIdentity(any(), any(), any());
    }

    @Test
    void removedGrantLinkIsRestored() {
        provider.onEvent(event(EventType.REMOVE_FEDERATED_IDENTITY, Map.of(Details.IDENTITY_PROVIDER, "jwt-grant-a")));
        commitDeferred();
        assertLinked("jwt-grant-a");
    }

    @Test
    void removedOtherLinkIsIgnored() {
        provider.onEvent(event(EventType.REMOVE_FEDERATED_IDENTITY, Map.of(Details.IDENTITY_PROVIDER, "google")));
        provider.onEvent(event(EventType.REMOVE_FEDERATED_IDENTITY, null));
        provider.onEvent(event(EventType.LOGIN, Map.of()));
        verify(tm, never()).enlistAfterCompletion(any());
    }

    @Test
    void adminCreateUserLinks() {
        provider.onEvent(admin(ResourceType.USER, OperationType.CREATE, "users/u1"), false);
        commitDeferred();
        assertLinked("jwt-grant-a");
        assertLinked("jwt-grant-b");
    }

    @Test
    void adminCreateOfOtherResourceIsIgnored() {
        provider.onEvent(admin(ResourceType.CLIENT, OperationType.CREATE, "clients/u1"), false);
        provider.onEvent(admin(ResourceType.USER, OperationType.CREATE, "users/u1/role-mappings"), false);
        verify(tm, never()).enlistAfterCompletion(any());
    }

    @Test
    void adminDeleteGrantLinkRestores() {
        provider.onEvent(admin(ResourceType.USER, OperationType.DELETE, "users/u1/federated-identity/jwt-grant-a"), false);
        commitDeferred();
        assertLinked("jwt-grant-a");
    }

    @Test
    void adminDeleteOtherIsIgnored() {
        provider.onEvent(admin(ResourceType.USER, OperationType.DELETE, "users/u1/federated-identity/google"), false);
        provider.onEvent(admin(ResourceType.USER, OperationType.DELETE, "users/u1"), false);
        verify(tm, never()).enlistAfterCompletion(any());
    }

    @Test
    void missingUserDoesNothing() {
        when(users.getUserById(realm, "u1")).thenReturn(null);
        provider.onEvent(event(EventType.REGISTER, null));
        commitDeferred();
        verify(users, never()).addFederatedIdentity(any(), any(), any());
    }

    @Test
    void jobFailureIsSwallowed() {
        doThrow(new ModelException("boom")).when(users).addFederatedIdentity(any(), any(), any());
        provider.onEvent(event(EventType.REGISTER, null));
        assertDoesNotThrow(this::commitDeferred);
    }

    @Test
    void runnerFailureIsSwallowed() {
        provider = new JwtGrantLinksEventListenerProvider(session, (f, task) -> {
            throw new RuntimeException("tx failed");
        });
        provider.onEvent(event(EventType.REGISTER, null));
        assertDoesNotThrow(this::commitDeferred);
    }

    @Test
    void enlistFailureIsSwallowed() {
        doThrow(new IllegalStateException("x")).when(tm).enlistAfterCompletion(any());
        assertDoesNotThrow(() -> provider.onEvent(event(EventType.REGISTER, null)));
    }
}
