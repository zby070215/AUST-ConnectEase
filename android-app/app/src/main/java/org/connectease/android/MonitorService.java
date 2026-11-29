package org.connectease.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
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
    static final String ACTION_START = "org.connectease.android.action.START";
    static final String ACTION_REFRESH = "org.connectease.android.action.REFRESH";
    static final String ACTION_STOP = "org.connectease.android.action.STOP";
    static final String ACTION_STATUS_CHANGED = "org.connectease.android.action.STATUS_CHANGED";

    private static final String CHANNEL_ID = "connection_monitor";
    private static final int NOTIFICATION_ID = 41;
    private static final long[] RETRY_DELAYS_MS = {10_000, 30_000, 60_000, 120_000, 300_000};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ConnectivityManager connectivityManager;
    private NotificationManager notificationManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private CredentialStore.AuthConfig config;
    private Network targetNetwork;
    private Network authenticatedNetwork;
    private Runnable retryRunnable;
    private boolean callbackRegistered;
    private boolean requestInFlight;
    private int retryIndex;

    @Override
    public void onCreate() {
        super.onCreate();
        connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createNotificationChannel();
        startForegroundCompat("正在启动监听");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            CredentialStore.setMonitorEnabled(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!CredentialStore.isMonitorEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        config = CredentialStore.loadAuth(this);
        if (!hasUsableConfig(config)) {
            CredentialStore.setMonitorEnabled(this, false);
            publishStatus("请先填写并保存校园网账号、密码和门户地址");
            stopSelf();
            return START_NOT_STICKY;
        }

        registerWifiCallback();
        publishStatus("自动监听已开启，等待目标 Wi-Fi");
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (callbackRegistered && connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
        }
        if (retryRunnable != null) handler.removeCallbacks(retryRunnable);
        executor.shutdownNow();
        if (!CredentialStore.isMonitorEnabled(this)) {
            publishStatus("自动监听已停止");
        }
        notificationManager.cancel(NOTIFICATION_ID);
        super.onDestroy();
    }

    private void registerWifiCallback() {
        if (callbackRegistered) return;
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        networkCallback = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new WifiNetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
                : new WifiNetworkCallback();

        try {
            connectivityManager.registerNetworkCallback(request, networkCallback);
            callbackRegistered = true;
        } catch (Exception ignored) {
            publishStatus("无法监听 Wi-Fi 状态，请重新开启自动监听");
        }
    }

    private final class WifiNetworkCallback extends ConnectivityManager.NetworkCallback {
        WifiNetworkCallback() {
            super();
        }

        @android.annotation.TargetApi(Build.VERSION_CODES.S)
        WifiNetworkCallback(int flags) {
            super(flags);
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            handler.post(() -> inspectNetwork(network, capabilities));
        }

        @Override
        public void onLost(Network network) {
            handler.post(() -> {
                if (network.equals(targetNetwork)) {
                    targetNetwork = null;
                    authenticatedNetwork = null;
                    cancelRetry();
                    retryIndex = 0;
                    if (CredentialStore.isMonitorEnabled(MonitorService.this)) {
                        publishStatus("Wi-Fi 已断开，等待重新连接");
                    }
                }
            });
        }
    }

    private void inspectNetwork(Network network, NetworkCapabilities capabilities) {
        if (!CredentialStore.isMonitorEnabled(this) || config == null) return;
        if (capabilities == null) return;
        String ssid = readSsid(network, capabilities);
        if (ssid == null) {
            publishStatus("无法读取 Wi-Fi 名称，请检查" + wifiIdentityFailureReason());
            return;
        }

        String expected = CredentialStore.getTargetSsid(this).trim();
        if (!ssid.equals(expected)) {
            if (network.equals(targetNetwork)) {
                targetNetwork = null;
                authenticatedNetwork = null;
                cancelRetry();
                retryIndex = 0;
            }
            publishStatus("已监听，当前 Wi-Fi「" + ssid + "」不是目标网络");
            return;
        }

        targetNetwork = network;
        if (capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            cancelRetry();
            retryIndex = 0;
            publishStatus("目标 Wi-Fi 已联网，无需认证");
            return;
        }
        if (network.equals(authenticatedNetwork) || requestInFlight || retryRunnable != null) return;
        attemptAuthentication(network);
    }

    private void attemptAuthentication(Network network) {
        if (network == null || config == null || requestInFlight) return;
        cancelRetry();
        requestInFlight = true;
        publishStatus("发现目标 Wi-Fi，正在认证…");
        CredentialStore.AuthConfig snapshot = config;
        executor.execute(() -> {
            CampusPortal.Result result = CampusPortal.authenticate(network, snapshot);
            handler.post(() -> {
                requestInFlight = false;
                if (!CredentialStore.isMonitorEnabled(this) || !network.equals(targetNetwork)) return;
                if (result.success) {
                    authenticatedNetwork = network;
                    retryIndex = 0;
                    cancelRetry();
                    publishStatus("认证成功：" + result.message);
                } else {
                    publishStatus(result.message);
                    scheduleRetry(network);
                }
            });
        });
    }

    private void scheduleRetry(Network network) {
        cancelRetry();
        int delayIndex = Math.min(retryIndex, RETRY_DELAYS_MS.length - 1);
        long delay = RETRY_DELAYS_MS[delayIndex];
        retryIndex = Math.min(retryIndex + 1, RETRY_DELAYS_MS.length - 1);
        retryRunnable = () -> {
            retryRunnable = null;
            if (!network.equals(targetNetwork) || !CredentialStore.isMonitorEnabled(this)) return;
            attemptAuthentication(network);
        };
        handler.postDelayed(retryRunnable, delay);
        publishStatus("认证未完成，将在 " + (delay / 1000) + " 秒后重试");
    }

    private void cancelRetry() {
        if (retryRunnable != null) {
            handler.removeCallbacks(retryRunnable);
            retryRunnable = null;
        }
    }

    private String readSsid(Network network, NetworkCapabilities capabilities) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && capabilities != null) {
                Object transportInfo = capabilities.getTransportInfo();
                if (transportInfo instanceof WifiInfo) {
                    String ssid = cleanSsid(((WifiInfo) transportInfo).getSSID());
                    if (ssid != null) return ssid;
                }
            }
            WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifiManager != null) return cleanSsid(wifiManager.getConnectionInfo().getSSID());
        } catch (SecurityException ignored) {
        }
        return null;
    }

    private String cleanSsid(String ssid) {
        if (TextUtils.isEmpty(ssid) || WifiManager.UNKNOWN_SSID.equalsIgnoreCase(ssid)
                || "<unknown ssid>".equalsIgnoreCase(ssid)) return null;
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            return ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }

    private String wifiIdentityFailureReason() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "应用的精确位置权限";
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
            return "应用的附近设备权限";
        }
        LocationManager locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        boolean locationEnabled = locationManager != null && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? locationManager.isLocationEnabled()
                : locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        if (!locationEnabled) {
            return "系统定位服务（请开启定位开关）";
        }
        return "系统权限设置；请重新连接 Wi-Fi 后重试";
    }

    private boolean hasUsableConfig(CredentialStore.AuthConfig value) {
        return value != null && !TextUtils.isEmpty(value.account)
                && !TextUtils.isEmpty(value.password) && !TextUtils.isEmpty(value.endpoint);
    }

    private void publishStatus(String status) {
        CredentialStore.setStatus(this, status);
        notificationManager.notify(NOTIFICATION_ID, buildNotification(status));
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
                .setContentTitle("安理易连")
                .setContentText(status)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止", stopIntent).build())
                .build();
    }
}
