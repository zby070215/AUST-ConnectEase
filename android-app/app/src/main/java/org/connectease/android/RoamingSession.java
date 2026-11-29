package org.connectease.android;

import java.util.Objects;
import java.util.Set;

/** Authentication state for the target Wi-Fi, including roaming without a new Network handle. */
final class RoamingSession {
    enum Change { NONE, ROAMED, AUTH_REQUIRED, SYSTEM_ONLINE }

    // Only stable routing properties; signal strength, DNS and temporary IPv6 addresses can vary.
    record Link(String interfaceName, Set<String> ipv4Addresses, Set<String> ipv4Gateways) {}

    static final long NO_RETRY = -1;
    private static final long[] RETRY_DELAYS_MS = {3_000, 10_000, 30_000, 60_000, 120_000, 300_000};
    private static final int MAX_ATTEMPTS_WHILE_REPORTED_ONLINE = 3;

    private long generation;
    private String accessPoint;
    private Link link;
    private boolean observed;
    private boolean systemOnline;
    private boolean captive;
    private boolean freshLoginRequired;
    private boolean portalAccepted;
    private boolean waitingForChange;
    private int failures;

    void reset() {
        accessPoint = null;
        link = null;
        detach();
    }

    void detach() {
        // A replacement Network handle can still be part of a roam. Keep the last known link.
        observed = false;
        systemOnline = false;
        captive = false;
        invalidate(false);
    }

    Change observe(String newAccessPoint, Link newLink, boolean validated, boolean newCaptive) {
        boolean roamed = (accessPoint != null && newAccessPoint != null && !accessPoint.equals(newAccessPoint))
                || (link != null && newLink != null && !Objects.equals(link, newLink));
        // A redacted/missing observation is not itself a different AP or route.
        if (newAccessPoint != null) accessPoint = newAccessPoint;
        if (newLink != null) link = newLink;
        boolean nowOnline = validated && !newCaptive;
        boolean becameOnline = nowOnline && (!observed || !systemOnline);
        boolean lostAccess = observed && ((systemOnline && !nowOnline) || (!captive && newCaptive));
        observed = true;
        systemOnline = nowOnline;
        captive = newCaptive;

        if (roamed) {
            // Android's VALIDATED bit and a prior portal result can both belong to the last AP.
            invalidate(true);
            return Change.ROAMED;
        }
        if (lostAccess || becameOnline) {
            invalidate(false);
            return lostAccess ? Change.AUTH_REQUIRED : Change.SYSTEM_ONLINE;
        }
        return Change.NONE;
    }

    long generation() {
        return generation;
    }

    boolean isOnline() {
        return systemOnline && !freshLoginRequired;
    }

    boolean needsLogin() {
        return observed && !isOnline() && !portalAccepted && !waitingForChange;
    }

    void requestLoginNow() {
        invalidate(true);
    }

    void loginAccepted() {
        portalAccepted = true;
        // A fresh acceptance clears the roam flag, but does not set systemOnline.
        freshLoginRequired = false;
        failures = 0;
    }

    long loginFailed(boolean retryable, boolean ambiguousOnlineReply) {
        failures = Math.min(failures + 1, RETRY_DELAYS_MS.length);
        if (!retryable || ((systemOnline || ambiguousOnlineReply)
                && failures >= MAX_ATTEMPTS_WHILE_REPORTED_ONLINE)) {
            // An "already online" reply may be left over from the previous AP. Retry only briefly.
            waitingForChange = true;
            return NO_RETRY;
        }
        return RETRY_DELAYS_MS[failures - 1];
    }

    private void invalidate(boolean requireFreshLogin) {
        generation++;
        freshLoginRequired = requireFreshLogin;
        portalAccepted = false;
        waitingForChange = false;
        failures = 0;
    }
}
