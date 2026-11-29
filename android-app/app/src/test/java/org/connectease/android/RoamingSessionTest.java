package org.connectease.android;

import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public final class RoamingSessionTest {
    private static final String AP_A = "10:00:00:00:00:01";
    private static final String AP_B = "10:00:00:00:00:02";
    private static final RoamingSession.Link LINK_A = link("192.0.2.11/24", "192.0.2.1");

    @Test public void alreadyValidatedNetworkDoesNotLoginUntilApChanges() {
        RoamingSession session = new RoamingSession();
        assertEquals(RoamingSession.Change.SYSTEM_ONLINE, session.observe(AP_A, LINK_A, true, false));
        assertFalse(session.needsLogin());
        long previousGeneration = session.generation();

        assertEquals(RoamingSession.Change.ROAMED, session.observe(AP_B, LINK_A, true, false));
        assertTrue(session.needsLogin());
        assertFalse(session.isOnline());
        assertNotEquals(previousGeneration, session.generation());
        assertEquals(RoamingSession.Change.NONE, session.observe(AP_B, LINK_A, true, false));
        assertTrue(session.needsLogin());
    }

    @Test public void dhcpOrGatewayChangeAlsoInvalidatesTheOldLogin() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, false, false);
        session.loginAccepted();
        assertFalse(session.needsLogin());

        RoamingSession.Link newIp = link("192.0.2.12/24", "192.0.2.1");
        assertEquals(RoamingSession.Change.ROAMED, session.observe(AP_A, newIp, false, false));
        assertTrue(session.needsLogin());
        session.loginAccepted();
        assertEquals(RoamingSession.Change.ROAMED,
                session.observe(AP_A, link("192.0.2.12/24", "192.0.2.2"), false, false));
        assertTrue(session.needsLogin());
    }

    @Test public void initialOrRedactedLinkObservationsDoNotCreateFalseRoams() {
        RoamingSession session = new RoamingSession();
        session.observe(null, null, true, false);
        long generation = session.generation();
        assertEquals(RoamingSession.Change.NONE, session.observe(AP_A, LINK_A, true, false));
        assertEquals(RoamingSession.Change.NONE, session.observe(null, null, true, false));
        assertEquals(RoamingSession.Change.NONE, session.observe(AP_A, LINK_A, true, false));
        assertEquals(generation, session.generation());
        assertFalse(session.needsLogin());
    }

    @Test public void captivePortalOverridesValidationAndRecoveryCancelsTheOldAttempt() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, true, false);
        long onlineGeneration = session.generation();
        assertEquals(RoamingSession.Change.AUTH_REQUIRED, session.observe(AP_A, LINK_A, true, true));
        long captiveGeneration = session.generation();
        assertNotEquals(onlineGeneration, captiveGeneration);
        assertTrue(session.needsLogin());
        assertEquals(RoamingSession.Change.SYSTEM_ONLINE, session.observe(AP_A, LINK_A, true, false));
        assertNotEquals(captiveGeneration, session.generation());
        assertFalse(session.needsLogin());
    }

    @Test public void staleValidatedBitCannotSuppressTheFirstRoamRetries() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, true, false);
        session.observe(AP_B, LINK_A, true, false);
        assertEquals(3_000, session.loginFailed(true, false));
        assertEquals(10_000, session.loginFailed(true, false));
        assertEquals(RoamingSession.NO_RETRY, session.loginFailed(true, false));
        assertFalse(session.needsLogin());
        assertFalse(session.isOnline());
        assertEquals(RoamingSession.Change.AUTH_REQUIRED, session.observe(AP_B, LINK_A, false, false));
        assertTrue(session.needsLogin());
    }

    @Test public void stableUnvalidatedNetworkUsesCappedBackoff() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, false, false);
        assertTrue(session.needsLogin());
        for (long expected : new long[]{3_000, 10_000, 30_000, 60_000, 120_000, 300_000, 300_000}) {
            assertEquals(expected, session.loginFailed(true, false));
            assertTrue(session.needsLogin());
        }
        session.loginAccepted();
        assertFalse(session.needsLogin());
        assertFalse(session.isOnline()); // A successful portal reply is not the OS verification.
    }

    @Test public void badCredentialsPauseAutomaticRetriesButManualLoginCanUnblock() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, false, false);
        assertEquals(RoamingSession.NO_RETRY, session.loginFailed(false, false));
        assertFalse(session.needsLogin());
        session.requestLoginNow();
        assertTrue(session.needsLogin());
        assertEquals(3_000, session.loginFailed(true, false));
    }

    @Test public void networkReplacementDoesNotInheritTheOldApOrResult() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, false, false);
        session.loginAccepted();
        long previousGeneration = session.generation();
        session.reset();
        assertNotEquals(previousGeneration, session.generation());
        assertEquals(RoamingSession.Change.NONE, session.observe(AP_B, LINK_A, false, false));
        assertTrue(session.needsLogin());
    }

    @Test public void newNetworkHandlePreservesThePreviousApDuringHandoff() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, true, false);
        long oldGeneration = session.generation();
        session.detach();
        assertNotEquals(oldGeneration, session.generation());
        assertFalse(session.needsLogin());
        assertEquals(RoamingSession.Change.ROAMED, session.observe(AP_B, LINK_A, true, false));
        assertTrue(session.needsLogin());
        assertFalse(session.isOnline());
    }

    @Test public void replacingAHandleOnTheSameHealthyApDoesNotForceLogin() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, true, false);
        session.detach();
        assertEquals(RoamingSession.Change.SYSTEM_ONLINE, session.observe(AP_A, LINK_A, true, false));
        assertFalse(session.needsLogin());
    }

    @Test public void portalAlreadyOnlineIsNotConfirmationOfTheNewAp() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, false, false);
        assertEquals(3_000, session.loginFailed(true, true));
        assertEquals(10_000, session.loginFailed(true, true));
        assertEquals(RoamingSession.NO_RETRY, session.loginFailed(true, true));
        assertFalse(session.isOnline());
        assertFalse(session.needsLogin());
        assertEquals(RoamingSession.Change.ROAMED, session.observe(AP_B, LINK_A, false, false));
        assertTrue(session.needsLogin());
    }

    @Test public void freshPortalAcceptanceEndsRoamEvenIfAndroidNeverChangedItsOnlineBit() {
        RoamingSession session = new RoamingSession();
        session.observe(AP_A, LINK_A, true, false);
        session.observe(AP_B, LINK_A, true, false);
        session.loginAccepted();
        assertTrue(session.isOnline());
        assertFalse(session.needsLogin());
        assertEquals(RoamingSession.Change.AUTH_REQUIRED, session.observe(AP_B, LINK_A, false, false));
        assertTrue(session.needsLogin());
    }

    private static RoamingSession.Link link(String ipv4, String gateway) {
        return new RoamingSession.Link("wlan0", Set.of(ipv4), Set.of(gateway));
    }
}
