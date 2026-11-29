package org.connectease.android;

import android.net.Network;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class CampusPortal {
    static final class Result {
        final boolean success;
        final String message;

        Result(boolean success, String message) {
            this.success = success;
            this.message = message;
        }
    }

    private CampusPortal() {}

    static Result authenticate(Network network, CredentialStore.AuthConfig config) {
        HttpURLConnection connection = null;
        try {
            URL url = buildUrl(config);
            connection = (HttpURLConnection) network.openConnection(url);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json, text/javascript, */*;q=0.1");

            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = stream == null ? "" : readLimited(stream, 32768);
            if (code < 200 || code >= 300) {
                return new Result(false, "认证服务器返回 HTTP " + code);
            }
            return parseResponse(body);
        } catch (Exception ignored) {
            return new Result(false, "认证请求失败，请检查门户地址和网络后重试");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static URL buildUrl(CredentialStore.AuthConfig config) throws Exception {
        URL base = new URL(config.endpoint.trim());
        String protocol = base.getProtocol().toLowerCase(Locale.ROOT);
        if ((!"http".equals(protocol) && !"https".equals(protocol)) || TextUtils.isEmpty(base.getHost())) {
            throw new IllegalArgumentException("只支持有效的 HTTP/HTTPS 门户地址");
        }

        String account = config.account.trim() + normalizeSuffix(config.suffix);
        String query = "callback=dr1003"
                + "&DDDDD=" + encode(account)
                + "&upass=" + encode(config.password)
                + "&0MKKey=" + encode("123456");
        String path = base.getPath();
        if (TextUtils.isEmpty(path) || "/".equals(path)) path = "/drcom/login";
        StringBuilder requestUrl = new StringBuilder()
                .append(base.getProtocol()).append("://").append(base.getAuthority()).append(path);
        String existingQuery = base.getQuery();
        requestUrl.append(TextUtils.isEmpty(existingQuery) ? "?" : "?" + existingQuery + "&");
        return new URL(requestUrl.append(query).toString());
    }

    private static String normalizeSuffix(String suffix) {
        if (TextUtils.isEmpty(suffix)) return "";
        String value = suffix.trim();
        return value.startsWith("@") ? value : "@" + value;
    }

    private static String encode(String value) throws Exception {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    private static String readLimited(InputStream stream, int maximumBytes) throws Exception {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) != -1 && total < maximumBytes) {
                int accepted = Math.min(count, maximumBytes - total);
                output.write(buffer, 0, accepted);
                total += accepted;
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static Result parseResponse(String body) {
        int start = body.indexOf('{');
        int end = body.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                JSONObject json = new JSONObject(body.substring(start, end + 1));
                String result = json.optString("result", "");
                String message = firstMessage(json);
                if (isAlreadyOnline(message)) return new Result(true, message);
                if ("1".equals(result)) return new Result(true, nonEmpty(message, "认证成功"));
                if ("0".equals(result)) return new Result(false, nonEmpty(message, "认证未成功，请检查账号、密码和运营商"));
            } catch (Exception ignored) {
                // Some portal versions return JSONP that is not valid JSON.
            }
        }

        String lower = body.toLowerCase(Locale.ROOT);
        if (lower.contains("already online") || body.contains("已在线")
                || body.contains("认证成功") || body.contains("登录成功")) {
            return new Result(true, "校园网已认证");
        }
        return new Result(false, "门户响应无法识别，请确认该网络使用兼容的 Dr.COM 登录接口");
    }

    private static String firstMessage(JSONObject json) {
        String[] keys = {"msga", "msg", "message", "error"};
        for (String key : keys) {
            String value = json.optString(key, "").trim();
            if (!value.isEmpty() && !"null".equalsIgnoreCase(value)) return value;
        }
        return "";
    }

    private static boolean isAlreadyOnline(String message) {
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("already online") || message.contains("已在线")
                || message.contains("已登录") || message.contains("已认证");
    }

    private static String nonEmpty(String value, String fallback) {
        return TextUtils.isEmpty(value) ? fallback : value;
    }
}
