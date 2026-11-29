package org.connectease.android;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.MacAddress;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.text.TextUtils;

import java.util.Locale;

final class WifiIdentity {
    static final String BACKGROUND_PERMISSION_NEEDED =
            "后台读取 Wi-Fi 名称需要「位置 → 始终允许」；可点下方「后台权限设置」";
    static final String LOCATION_DISABLED = "请开启系统定位服务，Android 才会提供 Wi-Fi 名称";

    private WifiIdentity() {}

    static boolean hasForegroundPermissions(Context context) {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                && (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED);
    }

    static boolean hasBackgroundPermission(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean isLocationEnabled(Context context) {
        LocationManager manager = context.getSystemService(LocationManager.class);
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return manager.isLocationEnabled();
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    static String missingMonitorPermission(Context context) {
        if (!hasForegroundPermissions(context)) return "请授予精确位置权限（Android 13 及以上还需附近设备权限）";
        if (!hasBackgroundPermission(context)) return BACKGROUND_PERMISSION_NEEDED;
        return null;
    }

    static WifiInfo infoFrom(NetworkCapabilities capabilities) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && capabilities.getTransportInfo() instanceof WifiInfo) {
            return (WifiInfo) capabilities.getTransportInfo();
        }
        return null;
    }

    @SuppressWarnings("deprecation") // Only used where there is exactly one Wi-Fi Network handle.
    static WifiInfo readPrimaryInfo(Context context) {
        try {
            WifiManager wifi = context.getApplicationContext().getSystemService(WifiManager.class);
            return wifi == null ? null : wifi.getConnectionInfo();
        } catch (SecurityException ignored) {
            return null;
        }
    }

    static String ssidOf(WifiInfo info) {
        return info == null ? null : cleanSsid(info.getSSID());
    }

    static String accessPointOf(WifiInfo info) {
        if (info == null) return null;
        // A link switch within a Wi-Fi 7 multi-link AP is not an AP change.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            MacAddress mld = info.getApMldMacAddress();
            if (mld != null) {
                String address = cleanApAddress(mld.toString());
                if (address != null) return address;
            }
        }
        return cleanApAddress(info.getBSSID());
    }

    private static String cleanApAddress(String address) {
        if (TextUtils.isEmpty(address) || "02:00:00:00:00:00".equals(address)
                || "00:00:00:00:00:00".equals(address) || "ff:ff:ff:ff:ff:ff".equalsIgnoreCase(address)) {
            return null;
        }
        return address.toLowerCase(Locale.ROOT);
    }

    private static String cleanSsid(String ssid) {
        if (TextUtils.isEmpty(ssid) || WifiManager.UNKNOWN_SSID.equalsIgnoreCase(ssid)) return null;
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            return ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }
}
