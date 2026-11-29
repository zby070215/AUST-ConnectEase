package org.connectease.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MonitorService extends Service {
    private static final String ACTION_STOP = "org.connectease.android.action.STOP";
    static final String ACTION_STATUS_CHANGED = "org.connectease.android.action.STATUS_CHANGED";
    static final String STOPPED = "自动监听已停止";
    static final String STARTING = "正在启动后台监听…";

    private static final String CHANNEL_ID = "connection_monitor";
    private static final int NOTIFICATION_ID = 41;
    private static final long[] RETRY_DELAYS_MS = {10_000, 30_000, 60_000, 120_000, 300_000};
    // The provider reads this in the same :monitor process; it is not persisted across a kill.
    private static volatile boolean listening;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ConnectivityManager connectivityManager;
    private NotificationManager notificationManager;
    private WifiNetworkCallback networkCallback;
    private CredentialStore.Settings settings;
    private Network targetNetwork;
    private Runnable retryRunnable;
    private String lastStatus;
    private boolean foreground;
    private boolean requestInFlight;
    private boolean validated;
    private boolean captive;
    private boolean authenticated;
    private int retryIndex;
    private long networkGeneration;

    static boolean isListening() {
        return listening;
    }

    static boolean requestStart(Context context) {
        try {
            context.startForegroundService(new Intent(context, MonitorService.class));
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
        if (listening && sameSettings(settings, current)) return START_STICKY;

        // Re-register after a config change so Android delivers a fresh, permission-filtered snapshot.
        unregisterWifiCallback();
        resetTarget(null);
        settings = current;
        if (!registerWifiCallback()) {
            publishStatus("无法监听 Wi-Fi，请重新打开应用或检查系统后台限制");
            stopSelf();
            return START_NOT_STICKY;
        }
        listening = true;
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
        unregisterWifiCallback();
        resetTarget(null);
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

    private final class WifiNetworkCallback extends ConnectivityManager.NetworkCallback {
        WifiNetworkCallback() {
            super();
        }

        @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
        WifiNetworkCallback(int flags) {
            super(flags);
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            if (networkCallback == this && listening) inspectNetwork(network, capabilities);
        }

        @Override
        public void onLost(Network network) {
            if (networkCallback != this || !network.equals(targetNetwork)) return;
            resetTarget(null);
            publishStatus("目标 Wi-Fi 已断开，等待重新连接");
        }
    }

    private void inspectNetwork(Network network, NetworkCapabilities capabilities) {
        String ssid = readSsid(capabilities);
        if (!settings.ssid.equals(ssid)) {
            if (network.equals(targetNetwork)) resetTarget(null);
            if (targetNetwork != null) return;
            if (ssid == null) {
                String reason = WifiIdentity.missingMonitorPermission(this);
                if (reason == null) {
                    reason = WifiIdentity.isLocationEnabled(this) ? "暂无法读取 Wi-Fi 名称，请重新连接 Wi-Fi"
                            : WifiIdentity.LOCATION_DISABLED;
                }
                publishStatus(reason);
            } else {
                publishStatus("后台监听中，当前不是目标 Wi-Fi");
            }
            return;
        }

        if (!network.equals(targetNetwork)) resetTarget(network);
        boolean nowValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean nowCaptive = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        if (nowValidated || validated || (authenticated && nowCaptive && !captive)) {
            // Don't keep a cached successful login after Android detects a lost/expired session.
            networkGeneration++;
            cancelRetry();
            retryIndex = 0;
            authenticated = false;
        }
        validated = nowValidated;
        captive = nowCaptive;
        if (validated) {
            publishStatus("后台监听中，目标 Wi-Fi 已联网");
        } else {
            attemptIfNeeded();
        }
    }

    private void attemptIfNeeded() {
        if (!listening || targetNetwork == null || settings == null || validated || authenticated
                || requestInFlight || retryRunnable != null || !CredentialStore.getMonitorState(this).enabled) {
            return;
        }
        Network network = targetNetwork;
        long generation = networkGeneration;
        CredentialStore.AuthConfig auth = settings.auth;
        requestInFlight = true;
        publishStatus("发现目标 Wi-Fi，正在后台认证…");
        executor.execute(() -> {
            CampusPortal.Result result = CampusPortal.authenticate(network, auth);
            handler.post(() -> {
                requestInFlight = false;
                if (!listening || generation != networkGeneration) {
                    attemptIfNeeded();
                    return;
                }
                if (!CredentialStore.getMonitorState(this).enabled) return;
                if (result.success) {
                    authenticated = true;
                    retryIndex = 0;
                    publishStatus("后台认证成功");
                } else {
                    scheduleRetry(network);
                }
            });
        });
    }

    private void scheduleRetry(Network network) {
        cancelRetry();
        long delay = RETRY_DELAYS_MS[retryIndex];
        retryIndex = Math.min(retryIndex + 1, RETRY_DELAYS_MS.length - 1);
        retryRunnable = () -> {
            retryRunnable = null;
            if (network.equals(targetNetwork)) attemptIfNeeded();
        };
        handler.postDelayed(retryRunnable, delay);
        publishStatus("认证未完成，将在 " + (delay / 1000) + " 秒后重试；可检查账号和门户设置");
    }

    private void resetTarget(Network network) {
        targetNetwork = network;
        networkGeneration++;
        validated = false;
        captive = false;
        authenticated = false;
        cancelRetry();
        retryIndex = 0;
    }

    private void cancelRetry() {
        if (retryRunnable != null) {
            handler.removeCallbacks(retryRunnable);
            retryRunnable = null;
        }
    }

    private String readSsid(NetworkCapabilities capabilities) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && capabilities.getTransportInfo() instanceof WifiInfo) {
                String ssid = WifiIdentity.cleanSsid(((WifiInfo) capabilities.getTransportInfo()).getSSID());
                if (ssid != null) return ssid;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                // Older Android versions only expose the primary Wi-Fi identity through WifiManager.
                WifiManager wifiManager = getApplicationContext().getSystemService(WifiManager.class);
                if (wifiManager != null) return WifiIdentity.cleanSsid(wifiManager.getConnectionInfo().getSSID());
            }
        } catch (SecurityException ignored) {
            // Android can redact SSID if permissions or the device location toggle change.
        }
        return null;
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
