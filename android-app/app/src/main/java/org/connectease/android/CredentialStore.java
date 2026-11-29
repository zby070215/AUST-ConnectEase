package org.connectease.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class CredentialStore {
    private static final String PREFS = "connectease_private";
    private static final String KEY_ALIAS = "connectease_credentials_v1";
    private static final String SEALED_AUTH = "sealed_auth";
    private static final String TARGET_SSID = "target_ssid";
    private static final String MONITOR_ENABLED = "monitor_enabled";
    private static final String STATUS = "status";
    private static final int GCM_TAG_BITS = 128;

    static final class AuthConfig {
        final String account;
        final String password;
        final String suffix;
        final String endpoint;

        AuthConfig(String account, String password, String suffix, String endpoint) {
            this.account = account;
            this.password = password;
            this.suffix = suffix;
            this.endpoint = endpoint;
        }
    }

    private CredentialStore() {}

    static void saveAuth(Context context, AuthConfig config) throws Exception {
        JSONObject json = new JSONObject();
        json.put("account", config.account);
        json.put("password", config.password);
        json.put("suffix", config.suffix);
        json.put("endpoint", config.endpoint);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(json.toString().getBytes(StandardCharsets.UTF_8));
        String sealed = Base64.encodeToString(iv, Base64.NO_WRAP) + "."
                + Base64.encodeToString(encrypted, Base64.NO_WRAP);
        preferences(context).edit().putString(SEALED_AUTH, sealed).apply();
    }

    static AuthConfig loadAuth(Context context) {
        String sealed = preferences(context).getString(SEALED_AUTH, null);
        if (sealed == null) return null;

        try {
            String[] parts = sealed.split("\\.", 2);
            if (parts.length != 2) return null;
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            JSONObject json = new JSONObject(new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8));
            return new AuthConfig(
                    json.getString("account"),
                    json.getString("password"),
                    json.getString("suffix"),
                    json.getString("endpoint"));
        } catch (Exception ignored) {
            return null;
        }
    }

    static void saveTargetSsid(Context context, String ssid) {
        preferences(context).edit().putString(TARGET_SSID, ssid).apply();
    }

    static String getTargetSsid(Context context) {
        return preferences(context).getString(TARGET_SSID, "AUST_Student");
    }

    static void setMonitorEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(MONITOR_ENABLED, enabled).apply();
    }

    static boolean isMonitorEnabled(Context context) {
        return preferences(context).getBoolean(MONITOR_ENABLED, false);
    }

    static void setStatus(Context context, String status) {
        preferences(context).edit().putString(STATUS, status).apply();
    }

    static String getStatus(Context context) {
        return preferences(context).getString(STATUS, "尚未开启自动认证");
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
