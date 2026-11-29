package org.connectease.android;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class CredentialStore {
    private static final String KEY_ALIAS = "connectease_credentials_v1";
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

    static final class Settings {
        final String ssid;
        final AuthConfig auth;

        Settings(String ssid, AuthConfig auth) {
            this.ssid = ssid;
            this.auth = auth;
        }
    }

    static final class MonitorState {
        final boolean enabled;
        final boolean listening;
        final String status;

        MonitorState(Bundle value) {
            enabled = value.getBoolean(MonitorStateProvider.ENABLED);
            listening = value.getBoolean(MonitorStateProvider.LISTENING);
            status = value.getString(MonitorStateProvider.STATUS);
        }
    }

    private CredentialStore() {}

    static void saveSettings(Context context, String ssid, AuthConfig config) throws Exception {
        JSONObject json = new JSONObject();
        json.put("account", config.account);
        json.put("password", config.password);
        json.put("suffix", config.suffix);
        json.put("endpoint", config.endpoint);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] encrypted = cipher.doFinal(json.toString().getBytes(StandardCharsets.UTF_8));
        String sealed = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + "."
                + Base64.encodeToString(encrypted, Base64.NO_WRAP);
        Bundle data = new Bundle();
        data.putString(MonitorStateProvider.TARGET_SSID, ssid);
        data.putString(MonitorStateProvider.SEALED_AUTH, sealed);
        if (!request(context, MonitorStateProvider.SAVE_SETTINGS, data).getBoolean(MonitorStateProvider.OK)) {
            throw new IOException("Could not persist encrypted settings");
        }
    }

    static Settings loadSettings(Context context) {
        Bundle data = request(context, MonitorStateProvider.READ_SETTINGS, null);
        return new Settings(data.getString(MonitorStateProvider.TARGET_SSID),
                decryptAuth(data.getString(MonitorStateProvider.SEALED_AUTH)));
    }

    private static AuthConfig decryptAuth(String sealed) {
        if (sealed == null) return null;
        try {
            String[] parts = sealed.split("\\.", 2);
            if (parts.length != 2) return null;
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(parts[1], Base64.NO_WRAP);
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
            if (key == null) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            JSONObject json = new JSONObject(new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8));
            return new AuthConfig(json.getString("account"), json.getString("password"),
                    json.getString("suffix"), json.getString("endpoint"));
        } catch (Exception ignored) {
            return null;
        }
    }

    static MonitorState getMonitorState(Context context) {
        return new MonitorState(request(context, MonitorStateProvider.READ_MONITOR, null));
    }

    static boolean setMonitorEnabled(Context context, boolean enabled, String status) {
        Bundle data = new Bundle();
        data.putBoolean(MonitorStateProvider.ENABLED, enabled);
        data.putString(MonitorStateProvider.STATUS, status);
        return request(context, MonitorStateProvider.SET_ENABLED, data).getBoolean(MonitorStateProvider.OK);
    }

    static void setStatus(Context context, String status, boolean onlyIfEnabled) {
        Bundle data = new Bundle();
        data.putString(MonitorStateProvider.STATUS, status);
        data.putBoolean(MonitorStateProvider.ENABLED, onlyIfEnabled);
        request(context, MonitorStateProvider.SET_STATUS, data);
    }

    private static Bundle request(Context context, String operation, Bundle data) {
        Uri uri = Uri.parse("content://" + context.getPackageName() + MonitorStateProvider.AUTHORITY_SUFFIX);
        Bundle result = context.getContentResolver().call(uri, operation, null, data);
        if (result == null) throw new IllegalStateException("Monitor state unavailable");
        return result;
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
