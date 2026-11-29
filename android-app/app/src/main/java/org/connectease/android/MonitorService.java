package org.connectease.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.core.content.ContextCompat;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MonitorService extends Service {
    private static final String ACTION_STOP = "org.connectease.android.action.STOP";
    private static final String ACTION_LOGIN_NOW = "org.connectease.android.action.LOGIN_NOW";
    static final String ACTION_STATUS_CHANGED = "org.connectease.android.action.STATUS_CHANGED";
    static final String STOPPED = "自动监听已停止";
    static final String STARTING = "正在启动后台监听…";

    private static final String CHANNEL_ID = "connection_monitor";
    private static final int NOTIFICATION_ID = 41;
    private static final long LINK_SETTLE_MS = 2_000;
    private static final long MIN_LOGIN_INTERVAL_MS = 5_000;
    private static final long LINK_SNAPSHOT_INTERVAL_MS = 60_000;
    private static final long EVALUATION_COALESCE_MS = 250;
    private static final long HANDOFF_MEMORY_MS = 20_000;
    private static final long MANUAL_REQUEST_WINDOW_MS = 15_000;
    // The provider reads this in the same :monitor process; it is not persisted across a kill.
    private static volatile boolean listening;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<Network, ObservedWifi> wifiNetworks = new LinkedHashMap<>();
    private final RoamingSession session = new RoamingSession();
    private final Runnable evaluate = this::evaluatePendingEvents;
    private final Runnable takeLinkSnapshot = this::refreshLocalLink;
    private final Runnable runAttempt = this::authenticateWhenReady;
    private final BroadcastReceiver linkEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            // A hint, not a source of network identity. Never trust extras from a broadcast.
            snapshotRequested = true;
            enqueueEvaluation();
        }
    };
    private ConnectivityManager connectivityManager;
    private NotificationManager notificationManager;
    private WifiNetworkCallback networkCallback;
    private CredentialStore.Settings settings;
    private Network targetNetwork;
    private String lastStatus;
    private boolean foreground;
    private boolean linkEventsRegistered;
    private boolean linkSnapshotQueued;
    private boolean attemptQueued;
    private boolean linkReady;
    private boolean requestInFlight;
    private boolean evaluationQueued;
    private boolean snapshotRequested;
    private long handoffMemoryUntil;
    private long manualRequestUntil;
    private long requestGeneration;
    private long linkSettledAt;
    private long retryAt;
    private long lastAttemptAt = -MIN_LOGIN_INTERVAL_MS;

    static boolean isListening() {
        return listening;
    }

    static boolean requestStart(Context context) {
        return requestStart(context, null);
    }

    static boolean requestLogin(Context context) {
        return requestStart(context, ACTION_LOGIN_NOW);
    }

    private static boolean requestStart(Context context, String action) {
        try {
            context.startForegroundService(new Intent(context, MonitorService.class).setAction(action));
            return true;
        } catch (IllegalStateException | SecurityException error) {
            // Boot/restoration can be restricted by the system even if preferences are enabled.
            CredentialStore.setStatus(context, "系统未启动后台监听，请重新打开应用或检查系统后台限制", true);
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        connectivityManager = getSystemService(ConnectivityManager.class);
        notificationManager = getSystemService(NotificationManager.class);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            CredentialStore.setMonitorEnabled(this, false, STOPPED);
            stopSelf();
            return START_NOT_STICKY;
        }

        // Promote promptly even on a sticky restart (the start Intent can be null).
        try {
            if (!foreground) {
                startForegroundCompat(STARTING);
                foreground = true;
            }
        } catch (IllegalStateException | SecurityException error) {
            CredentialStore.setStatus(this, "系统未允许后台监听，请重新打开应用后重试", true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!CredentialStore.getMonitorState(this).enabled) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String permissionProblem = WifiIdentity.missingMonitorPermission(this);
        if (permissionProblem != null) {
            publishStatus(permissionProblem);
            stopSelf();
            return START_NOT_STICKY;
        }

        CredentialStore.Settings current = CredentialStore.loadSettings(this);
        if (current.auth == null || TextUtils.isEmpty(current.ssid)
                || TextUtils.isEmpty(current.auth.account) || TextUtils.isEmpty(current.auth.password)
                || TextUtils.isEmpty(current.auth.endpoint)) {
            CredentialStore.setMonitorEnabled(this, false, "请先填写并保存校园网账号、密码和门户地址");
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean loginNow = ACTION_LOGIN_NOW.equals(action);
        if (listening && sameSettings(settings, current)) {
            if (loginNow) {
                manualRequestUntil = SystemClock.uptimeMillis() + MANUAL_REQUEST_WINDOW_MS;
                refreshLocalLink();
            }
            return START_STICKY;
        }

        // Re-register after a config change so Android delivers fresh, permission-filtered snapshots.
        unregisterWifiCallback();
        wifiNetworks.clear();
        clearTarget();
        settings = current;
        manualRequestUntil = loginNow ? SystemClock.uptimeMillis() + MANUAL_REQUEST_WINDOW_MS : 0;
        if (!registerWifiCallback()) {
            publishStatus("无法监听 Wi-Fi，请重新打开应用或检查系统后台限制");
            stopSelf();
            return START_NOT_STICKY;
        }
        listening = true;
        registerLinkEvents();
        publishStatus(WifiIdentity.isLocationEnabled(this) ? "后台监听已启动，等待目标 Wi-Fi"
                : WifiIdentity.LOCATION_DISABLED);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        listening = false;
        handler.removeCallbacks(evaluate);
        if (linkEventsRegistered) unregisterReceiver(linkEvents);
        unregisterWifiCallback();
        wifiNetworks.clear();
        clearTarget();
        settings = null;
        executor.shutdownNow();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        sendStatusChanged();
        super.onDestroy();
    }

    private boolean registerWifiCallback() {
        if (connectivityManager == null) return false;
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        WifiNetworkCallback callback = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new WifiNetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
                : new WifiNetworkCallback();
        try {
            connectivityManager.registerNetworkCallback(request, callback, handler);
            networkCallback = callback;
            return true;
        } catch (RuntimeException error) {
            return false;
        }
    }

    private void unregisterWifiCallback() {
        WifiNetworkCallback callback = networkCallback;
        networkCallback = null;
        if (callback == null) return;
        try {
            connectivityManager.unregisterNetworkCallback(callback);
        } catch (IllegalArgumentException ignored) {
            // The callback was already removed by the system.
        }
    }

    private void registerLinkEvents() {
        if (linkEventsRegistered) return;
        IntentFilter filter = new IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        ContextCompat.registerReceiver(this, linkEvents, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        linkEventsRegistered = true;
    }

    private static final class ObservedWifi {
        NetworkCapabilities capabilities;
        LinkProperties properties;
        boolean validated;
        boolean captive;

        void updateValidation(NetworkCapabilities snapshot) {
            validated = snapshot.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            captive = snapshot.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        }
    }

    private final class WifiNetworkCallback extends ConnectivityManager.NetworkCallback {
        WifiNetworkCallback() {
            super();
        }

        @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
        WifiNetworkCallback(int flags) {
            super(flags);
        }

        @Override public void onAvailable(Network network) {
            if (networkCallback == this) wifiNetworks.putIfAbsent(network, new ObservedWifi());
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            if (networkCallback != this || !listening) return;
            ObservedWifi wifi = wifiNetworks.get(network);
            if (wifi == null) return;
            wifi.capabilities = capabilities;
            wifi.updateValidation(capabilities);
            enqueueEvaluation();
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            if (networkCallback != this || !listening) return;
            ObservedWifi wifi = wifiNetworks.get(network);
            if (wifi == null) return;
            wifi.properties = properties;
            enqueueEvaluation();
        }

        @Override public void onLost(Network network) {
            if (networkCallback != this || !listening) return;
            wifiNetworks.remove(network);
            if (network.equals(targetNetwork)) selectTarget(null);
            enqueueEvaluation();
        }
    }

    private void enqueueEvaluation() {
        if (!listening || evaluationQueued) return;
        evaluationQueued = true;
        handler.postDelayed(evaluate, EVALUATION_COALESCE_MS);
    }

    private void evaluatePendingEvents() {
        evaluationQueued = false;
        if (snapshotRequested) {
            snapshotRequested = false;
            refreshLocalLink();
        } else {
            evaluateWifi();
        }
    }

    private void evaluateWifi() {
        inspectWifi();
        scheduleAttempt();
    }

    private void inspectWifi() {
        if (!listening || settings == null) return;
        String permissionProblem = WifiIdentity.missingMonitorPermission(this);
        if (permissionProblem != null || !WifiIdentity.isLocationEnabled(this)) {
            clearTarget();
            publishStatus(permissionProblem != null ? permissionProblem : WifiIdentity.LOCATION_DISABLED);
            return;
        }

        // WifiManager reports the primary Wi-Fi only. Never pair it with an arbitrary handle.
        WifiInfo primary = wifiNetworks.size() == 1 ? WifiIdentity.readPrimaryInfo(this) : null;
        String primarySsid = WifiIdentity.ssidOf(primary);
        Network matchedNetwork = null;
        ObservedWifi matched = null;
        String matchedAp = null;
        boolean redacted = false;
        for (Map.Entry<Network, ObservedWifi> entry : wifiNetworks.entrySet()) {
            ObservedWifi wifi = entry.getValue();
            if (wifi.capabilities == null) {
                redacted = true;
                continue;
            }
            WifiInfo info = WifiIdentity.infoFrom(wifi.capabilities);
            String callbackSsid = WifiIdentity.ssidOf(info);
            if (primarySsid != null && callbackSsid != null && !primarySsid.equals(callbackSsid)) {
                // Two views disagree momentarily during a switch; wait instead of sending credentials.
                redacted = true;
                continue;
            }
            String ssid = callbackSsid != null ? callbackSsid : primarySsid;
            if (ssid == null) redacted = true;
            if (!settings.ssid.equals(ssid)) continue;
            matchedNetwork = entry.getKey();
            matched = wifi;
            // The local snapshot can see a new AP even when the callback wasn't delivered.
            String primaryAp = primarySsid != null ? WifiIdentity.accessPointOf(primary) : null;
            matchedAp = primaryAp != null ? primaryAp : WifiIdentity.accessPointOf(info);
            if (matchedNetwork.equals(targetNetwork)) break;
        }
        if (matched == null) {
            if (redacted) {
                // The SSID can briefly disappear during a roam. Stop sending, but keep our baseline.
                linkReady = false;
                cancelAttempt();
                queueLocalSnapshot();
                publishStatus("暂无法确认当前 Wi-Fi，等待系统更新网络信息");
            } else if (!wifiNetworks.isEmpty()) {
                clearTarget();
                publishStatus("后台监听中，未匹配到目标 Wi-Fi");
            } else {
                selectTarget(null);
                cancelLocalSnapshot();
                publishStatus("后台监听中，等待目标 Wi-Fi");
            }
            return;
        }

        long now = SystemClock.uptimeMillis();
        selectTarget(matchedNetwork);
        RoamingSession.Link link = linkIdentity(matched.properties);
        if (!linkReady && link != null) linkSettledAt = now + LINK_SETTLE_MS;
        linkReady = link != null;
        RoamingSession.Change change = session.observe(matchedAp, link, matched.validated, matched.captive);
        if (change != RoamingSession.Change.NONE) {
            cancelAttempt();
            retryAt = 0;
            if (change != RoamingSession.Change.SYSTEM_ONLINE) linkSettledAt = now + LINK_SETTLE_MS;
        }
        if (manualRequestUntil > now) {
            manualRequestUntil = 0;
            // Join a current request; otherwise override a stale success or a pending backoff.
            if (!requestInFlight || requestGeneration != session.generation()) {
                session.requestLoginNow();
                cancelAttempt();
                retryAt = 0;
                publishStatus("已请求重新认证，等待当前 Wi-Fi 就绪…");
            }
        }
        if (change == RoamingSession.Change.ROAMED) {
            publishStatus("检测到校园 Wi-Fi 漫游，正在等待链路稳定…");
        } else if (!linkReady) {
            publishStatus("已连接目标 Wi-Fi，等待网络地址…");
        } else if (session.isOnline()) {
            publishStatus("后台监听中，Android 已验证目标 Wi-Fi 联网");
        }
        queueLocalSnapshot();
    }

    private void queueLocalSnapshot() {
        if (linkSnapshotQueued) return;
        linkSnapshotQueued = true;
        // Handler uptime excludes deep sleep. This doesn't scan, send HTTP, set an alarm or hold a wake lock.
        handler.postDelayed(takeLinkSnapshot, LINK_SNAPSHOT_INTERVAL_MS);
    }

    private void cancelLocalSnapshot() {
        handler.removeCallbacks(takeLinkSnapshot);
        linkSnapshotQueued = false;
    }

    private void refreshLocalLink() {
        cancelLocalSnapshot();
        if (!listening) return;
        readTargetSnapshot();
        evaluateWifi();
    }

    private void readTargetSnapshot() {
        ObservedWifi wifi = wifiNetworks.get(targetNetwork);
        if (wifi == null) return;
        NetworkCapabilities current = connectivityManager.getNetworkCapabilities(targetNetwork);
        if (current == null || !current.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            wifi.properties = null;
            return;
        }
        // Keep the callback's permission-filtered WifiInfo; this lookup is for link and validation only.
        wifi.updateValidation(current);
        wifi.properties = connectivityManager.getLinkProperties(targetNetwork);
    }

    private void scheduleAttempt() {
        if (attemptQueued || !canAttempt()) return;
        attemptQueued = true;
        handler.postAtTime(runAttempt, nextAttemptAt());
    }

    private long nextAttemptAt() {
        return Math.max(Math.max(linkSettledAt, retryAt), lastAttemptAt + MIN_LOGIN_INTERVAL_MS);
    }

    private boolean canAttempt() {
        return listening && targetNetwork != null && linkReady && !requestInFlight && session.needsLogin();
    }

    private void authenticateWhenReady() {
        attemptQueued = false;
        // Re-read the bound link and local identity after the settle/backoff window.
        readTargetSnapshot();
        inspectWifi();
        if (!canAttempt() || !CredentialStore.getMonitorState(this).enabled) return;
        long now = SystemClock.uptimeMillis();
        if (now < nextAttemptAt()) {
            scheduleAttempt();
            return;
        }
        Network network = targetNetwork;
        CredentialStore.AuthConfig auth = settings.auth;
        long generation = session.generation();
        requestGeneration = generation;
        requestInFlight = true;
        lastAttemptAt = now;
        publishStatus("正在通过目标 Wi-Fi 认证…");
        executor.execute(() -> {
            CampusPortal.Result result = CampusPortal.authenticate(network, auth);
            handler.post(() -> finishAttempt(generation, result));
        });
    }

    private void finishAttempt(long generation, CampusPortal.Result result) {
        if (!listening || !CredentialStore.getMonitorState(this).enabled) {
            requestInFlight = false;
            return;
        }
        readTargetSnapshot();
        inspectWifi();
        requestInFlight = false;
        if (generation != session.generation() || !linkReady) {
            scheduleAttempt();
            return;
        }
        if (result.outcome() == CampusPortal.Outcome.ACCEPTED) {
            session.loginAccepted();
            publishStatus(session.isOnline() ? "后台认证成功，Android 报告目标 Wi-Fi 已联网"
                    : "门户已接受认证，Android 尚未验证联网");
            return;
        }
        long delay = session.loginFailed(result.outcome() != CampusPortal.Outcome.REJECTED,
                result.outcome() == CampusPortal.Outcome.ALREADY_ONLINE);
        if (delay == RoamingSession.NO_RETRY) {
            publishStatus(result.message() + "；已暂停自动重试，可点「立即登录」");
            return;
        }
        retryAt = SystemClock.uptimeMillis() + delay;
        long waitSeconds = (nextAttemptAt() - SystemClock.uptimeMillis() + 999) / 1000;
        publishStatus(result.message() + "；约 " + waitSeconds + " 秒后重试");
        scheduleAttempt();
    }

    private void selectTarget(Network network) {
        if (Objects.equals(targetNetwork, network)) return;
        long now = SystemClock.elapsedRealtime();
        if (targetNetwork != null) handoffMemoryUntil = now + HANDOFF_MEMORY_MS;
        if (now < handoffMemoryUntil) session.detach();
        else session.reset();
        targetNetwork = network;
        linkReady = false;
        linkSettledAt = 0;
        retryAt = 0;
        cancelAttempt();
        cancelLocalSnapshot();
    }

    private void clearTarget() {
        selectTarget(null);
        handoffMemoryUntil = 0;
        session.reset();
        cancelLocalSnapshot();
    }

    private void cancelAttempt() {
        handler.removeCallbacks(runAttempt);
        attemptQueued = false;
    }

    private static RoamingSession.Link linkIdentity(LinkProperties properties) {
        if (properties == null) return null;
        boolean hasAddress = false;
        Set<String> ipv4 = new HashSet<>();
        Set<String> gateways = new HashSet<>();
        for (LinkAddress linkAddress : properties.getLinkAddresses()) {
            InetAddress address = linkAddress.getAddress();
            if (address.isLinkLocalAddress() || address.isLoopbackAddress()) continue;
            hasAddress = true;
            if (address instanceof Inet4Address) ipv4.add(linkAddress.toString());
        }
        if (!hasAddress) return null;
        for (RouteInfo route : properties.getRoutes()) {
            if (route.isDefaultRoute() && route.getDestination().getAddress() instanceof Inet4Address) {
                InetAddress gateway = route.getGateway();
                gateways.add(gateway == null ? "" : gateway.getHostAddress());
            }
        }
        return new RoamingSession.Link(properties.getInterfaceName(), ipv4, gateways);
    }

    private static boolean sameSettings(CredentialStore.Settings a, CredentialStore.Settings b) {
        return a != null && a.ssid.equals(b.ssid) && a.auth.account.equals(b.auth.account)
                && a.auth.password.equals(b.auth.password) && a.auth.suffix.equals(b.auth.suffix)
                && a.auth.endpoint.equals(b.auth.endpoint);
    }

    private void publishStatus(String status) {
        if (status.equals(lastStatus)) return;
        lastStatus = status;
        CredentialStore.setStatus(this, status, true);
        if (foreground) notificationManager.notify(NOTIFICATION_ID, buildNotification(status));
        sendStatusChanged();
    }

    private void sendStatusChanged() {
        sendBroadcast(new Intent(ACTION_STATUS_CHANGED).setPackage(getPackageName()));
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "校园网连接监测", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("显示自动校园网认证的运行状态");
        notificationManager.createNotificationChannel(channel);
    }

    private void startForegroundCompat(String status) {
        Notification notification = buildNotification(status);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification(String status) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, MonitorService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_wifi)
                .setContentTitle("安理易连 · 后台认证")
                .setContentText(status)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止监听", stopIntent).build())
                .build();
    }
}
