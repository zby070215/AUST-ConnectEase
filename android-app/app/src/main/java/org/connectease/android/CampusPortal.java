package org.connectease.android;

import android.net.Network;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.net.ssl.SSLException;

final class CampusPortal {
    enum Outcome { ACCEPTED, ALREADY_ONLINE, RETRYABLE_FAILURE, REJECTED }

    record Result(Outcome outcome, String message) {}

    private CampusPortal() {}

    static Result authenticate(Network network, CredentialStore.AuthConfig config) {
        HttpURLConnection connection = null;
        try {
            URL url = buildUrl(config);
            // The portal is on this Wi-Fi, even if Android currently routes other apps over mobile data.
            connection = (HttpURLConnection) network.openConnection(url, Proxy.NO_PROXY);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(4_000);
            connection.setReadTimeout(4_000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Connection", "close");
            connection.setRequestProperty("Accept", "application/json, text/javascript, */*;q=0.1");

            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                boolean retryable = (code >= 300 && code < 400) || code == 408 || code >= 500;
                return failure("认证门户返回 HTTP " + code, retryable);
            }
            InputStream stream = connection.getInputStream();
            return parseResponse(stream == null ? "" : readLimited(stream, 32_768));
        } catch (MalformedURLException | IllegalArgumentException error) {
            return failure("认证门户地址无效，请检查设置", false);
        } catch (UnknownHostException error) {
            return failure("当前 Wi-Fi 无法解析认证门户地址", true);
        } catch (SocketTimeoutException error) {
            return failure("通过当前 Wi-Fi 访问认证门户超时", true);
        } catch (ConnectException | NoRouteToHostException error) {
            return failure("当前 Wi-Fi 无法到达认证门户", true);
        } catch (SSLException error) {
            return failure("认证门户的 HTTPS 连接未能建立，请检查地址和证书", false);
        } catch (Exception error) {
            // Do not surface exceptions or response bodies: they may contain the credential URL.
            return failure("认证请求中断，请检查当前 Wi-Fi 与门户地址", true);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Result failure(String message, boolean retryable) {
        return new Result(retryable ? Outcome.RETRYABLE_FAILURE : Outcome.REJECTED, message);
    }

    static URL buildUrl(CredentialStore.AuthConfig config) throws Exception {
        URL base = new URL(config.endpoint.trim());
        String protocol = base.getProtocol().toLowerCase(Locale.ROOT);
        if ((!"http".equals(protocol) && !"https".equals(protocol)) || TextUtils.isEmpty(base.getHost())
                || base.getUserInfo() != null) {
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

    private static String readLimited(InputStream stream, int maximumBytes) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int total = 0;
            int count;
            while (total < maximumBytes
                    && (count = input.read(buffer, 0, Math.min(buffer.length, maximumBytes - total))) != -1) {
                output.write(buffer, 0, count);
                total += count;
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static Result parseResponse(String body) {
        String json = body.trim();
        if (json.startsWith("\ufeff")) json = json.substring(1).trim();
        if (json.startsWith("dr1003")) {
            String wrapped = json.substring("dr1003".length()).trim();
            if (wrapped.endsWith(";")) wrapped = wrapped.substring(0, wrapped.length() - 1).trim();
            if (wrapped.startsWith("(") && wrapped.endsWith(")")) {
                json = wrapped.substring(1, wrapped.length() - 1).trim();
            }
        }
        try {
            // Only treat an explicit protocol response as success; captive HTML can contain the same words.
            if (json.startsWith("{") && json.endsWith("}")) {
                JSONObject packet = new JSONObject(json);
                String result = packet.optString("result", "");
                if ("1".equals(result)) return new Result(Outcome.ACCEPTED, "门户已接受认证");
                if ("0".equals(result)) {
                    String message = portalMessage(packet);
                    if (isCredentialRejection(message)) {
                        return failure("认证门户拒绝了账号或密码，请检查账号、密码与运营商入口", false);
                    }
                    if (isOtherSession(message)) {
                        return new Result(Outcome.ALREADY_ONLINE, "门户提示账号在其他位置在线，当前接入点尚未认证");
                    }
                    if (isAlreadyOnline(message)) {
                        return new Result(Outcome.ALREADY_ONLINE, "门户提示已在线，尚不能确认当前接入点已联网");
                    }
                    return failure("门户未接受本次认证，请检查账号与运营商入口", true);
                }
            }
        } catch (Exception ignored) {
            // A malformed, unexpected or non-Dr.COM response isn't an accepted login.
        }
        return failure("未收到可识别的 Dr.COM 认证结果", true);
    }

    private static String portalMessage(JSONObject packet) {
        StringBuilder message = new StringBuilder();
        for (String key : new String[]{"msga", "msg", "message", "error"}) {
            message.append(' ').append(packet.optString(key, ""));
        }
        return message.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean isCredentialRejection(String message) {
        return message.contains("密码错误") || message.contains("密码不正确") || message.contains("账号不存在")
                || message.contains("用户名不存在") || message.contains("wrong password")
                || message.contains("invalid password") || message.contains("password error")
                || message.contains("incorrect password") || message.contains("user not found")
                || message.contains("invalid credentials");
    }

    private static boolean isOtherSession(String message) {
        return message.contains("其他设备") || message.contains("其它设备") || message.contains("另一台")
                || message.contains("异地") || message.contains("another device")
                || message.contains("another ip") || message.contains("other device");
    }

    private static boolean isAlreadyOnline(String message) {
        return message.contains("already online") || message.contains("已在线") || message.contains("已经在线")
                || message.contains("已登录") || message.contains("已认证");
    }
}
