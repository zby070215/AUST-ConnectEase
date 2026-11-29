package org.connectease.android;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 73;
    private static final int REQUEST_BACKGROUND_LOCATION = 74;
    private static final String PENDING_ACTION = "pending_action";
    private static final String RESUME_MONITOR_SETUP = "resume_monitor_setup";
    private static final int ACTION_NONE = 0;
    private static final int ACTION_START_MONITOR = 1;
    private static final int ACTION_MANUAL_LOGIN = 2;
    private static final String DEFAULT_ENDPOINT = "http://10.255.0.19";
    private static final String[] OPERATOR_LABELS = {
            "中国移动（@cmcc）", "中国电信（@aust）", "中国联通（@unicom）",
            "教职工（@jzg）", "不追加后缀", "自定义"
    };
    private static final String[] OPERATOR_SUFFIXES = {"@cmcc", "@aust", "@unicom", "@jzg", "", null};

    private final ExecutorService manualExecutor = Executors.newSingleThreadExecutor();
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshStatus();
        }
    };

    private TextInputEditText ssidInput;
    private TextInputEditText accountInput;
    private TextInputEditText passwordInput;
    private TextInputEditText endpointInput;
    private TextInputEditText customSuffixInput;
    private MaterialAutoCompleteTextView operatorInput;
    private TextInputLayout customSuffixLayout;
    private MaterialSwitch monitorSwitch;
    private TextView statusText;
    private MaterialButton manualButton;
    private MaterialButton closeSettingsButton;
    private boolean updatingSwitch;
    private boolean resumeMonitorSetup;
    private int pendingAction = ACTION_NONE;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            pendingAction = savedInstanceState.getInt(PENDING_ACTION, ACTION_NONE);
            resumeMonitorSetup = savedInstanceState.getBoolean(RESUME_MONITOR_SETUP);
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        View root = createContent();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets safeInsets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom);
            return windowInsets;
        });
        setContentView(root);
        ViewCompat.requestApplyInsets(root);
        loadSavedValues();
        refreshStatus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ContextCompat.registerReceiver(this, statusReceiver,
                new IntentFilter(MonitorService.ACTION_STATUS_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        if (resumeMonitorSetup) {
            resumeMonitorSetup = false;
            if (WifiIdentity.missingMonitorPermission(this) == null
                    && WifiIdentity.isLocationEnabled(this)) {
                startMonitoring();
                return;
            }
        }
        restoreMonitoringIfEnabled(false);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt(PENDING_ACTION, pendingAction);
        outState.putBoolean(RESUME_MONITOR_SETUP, resumeMonitorSetup);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onStop() {
        unregisterReceiver(statusReceiver);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        manualExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BACKGROUND_LOCATION) {
            if (WifiIdentity.hasBackgroundPermission(this)) startMonitoring();
            else refreshStatus();
            return;
        }
        if (requestCode != REQUEST_PERMISSIONS) return;
        int action = pendingAction;
        pendingAction = ACTION_NONE;
        if (action == ACTION_NONE) return;

        if (!WifiIdentity.hasForegroundPermissions(this)) {
            setMonitorChecked(false);
            Toast.makeText(this, "需要授予" + wifiIdentityPermissionHint()
                    + "才能读取并匹配 Wi-Fi 名称", Toast.LENGTH_LONG).show();
            return;
        }
        runPendingAction(action);
    }

    private View createContent() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle("安理易连");
        toolbar.setSubtitle("校园网自动认证");
        page.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(12), dp(20), dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        addSectionTitle(content, "连接状态");
        MaterialCardView statusCard = new MaterialCardView(this);
        statusCard.setRadius(dp(8));
        statusCard.setCardElevation(0);
        statusCard.setStrokeWidth(dp(1));
        statusCard.setUseCompatPadding(false);
        LinearLayout statusContent = new LinearLayout(this);
        statusContent.setOrientation(LinearLayout.VERTICAL);
        statusContent.setPadding(dp(16), dp(12), dp(16), dp(14));
        monitorSwitch = new MaterialSwitch(this);
        monitorSwitch.setText("自动监听并认证");
        statusContent.addView(monitorSwitch, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        statusText = new TextView(this);
        statusText.setTextSize(14);
        statusText.setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant));
        statusText.setPadding(0, dp(8), 0, 0);
        statusContent.addView(statusText);

        closeSettingsButton = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        closeSettingsButton.setText("退出界面，继续监听");
        closeSettingsButton.setEnabled(false);
        closeSettingsButton.setOnClickListener(view -> finishAndRemoveTask());
        statusContent.addView(closeSettingsButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        MaterialButton backgroundSettings = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        backgroundSettings.setText("后台权限设置");
        backgroundSettings.setOnClickListener(view -> showBackgroundSettings(false));
        statusContent.addView(backgroundSettings, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView backgroundNote = new TextView(this);
        backgroundNote.setText("部分手机从最近任务划掉会停止整个应用。可点「退出界面，继续监听」或直接按 Home 键。");
        backgroundNote.setTextSize(13);
        backgroundNote.setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant));
        statusContent.addView(backgroundNote);
        statusCard.addView(statusContent);
        content.addView(statusCard, bottomParams(dp(12)));

        monitorSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingSwitch) return;
            if (checked) {
                if (!saveForm(false)) {
                    setMonitorChecked(false);
                    Toast.makeText(this, "请先填写并保存账号、密码和门户地址", Toast.LENGTH_LONG).show();
                    return;
                }
                requestPermissionsFor(ACTION_START_MONITOR);
            } else {
                stopMonitoring();
            }
        });

        addSectionTitle(content, "网络设置");
        ssidInput = addTextField(content, "目标 Wi-Fi 名称", "例如 AUST_Student", InputType.TYPE_CLASS_TEXT);
        accountInput = addTextField(content, "校园网账号", "输入你的学号或账号", InputType.TYPE_CLASS_TEXT);
        passwordInput = addTextField(content, "校园网密码", "密码仅保存在本机", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordInput.setTypeface(android.graphics.Typeface.DEFAULT);

        TextInputLayout operatorLayout = new TextInputLayout(this);
        operatorLayout.setHint("运营商入口");
        operatorLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        operatorLayout.setEndIconMode(TextInputLayout.END_ICON_DROPDOWN_MENU);
        operatorInput = new MaterialAutoCompleteTextView(this);
        operatorInput.setInputType(InputType.TYPE_NULL);
        operatorInput.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, OPERATOR_LABELS));
        operatorLayout.addView(operatorInput, new TextInputLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(operatorLayout, bottomParams(dp(12)));
        customSuffixLayout = createTextFieldLayout("自定义运营商后缀", "例如 @cmcc");
        customSuffixInput = (TextInputEditText) customSuffixLayout.getEditText();
        customSuffixLayout.setVisibility(View.GONE);
        content.addView(customSuffixLayout, bottomParams(dp(12)));
        operatorInput.setOnItemClickListener((parent, view, position, id) -> {
            boolean custom = OPERATOR_SUFFIXES[position] == null;
            customSuffixLayout.setVisibility(custom ? View.VISIBLE : View.GONE);
        });

        endpointInput = addTextField(content, "认证门户地址", "如 http://10.255.0.19", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton saveButton = new MaterialButton(this);
        saveButton.setText("保存设置");
        saveButton.setOnClickListener(view -> {
            if (saveForm(true)) {
                restoreMonitoringIfEnabled(true);
                Toast.makeText(this, "设置已加密保存", Toast.LENGTH_SHORT).show();
            }
        });
        buttons.addView(saveButton, new LinearLayout.LayoutParams(0, dp(52), 1f));
        manualButton = new MaterialButton(this);
        manualButton.setText("立即登录");
        manualButton.setIconResource(android.R.drawable.ic_media_play);
        manualButton.setOnClickListener(view -> {
            if (!saveForm(false)) {
                Toast.makeText(this, "请先填写账号、密码和门户地址", Toast.LENGTH_LONG).show();
                return;
            }
            requestPermissionsFor(ACTION_MANUAL_LOGIN);
        });
        LinearLayout.LayoutParams manualParams = new LinearLayout.LayoutParams(0, dp(52), 1f);
        manualParams.setMarginStart(dp(10));
        buttons.addView(manualButton, manualParams);
        content.addView(buttons, bottomParams(dp(16)));

        TextView securityNote = new TextView(this);
        securityNote.setText("权限说明：系统要求精确位置权限和定位开关才能读取 Wi-Fi 名称；Android 10 及以上的后台自动认证还需「始终允许」位置权限，Android 13 及以上还需附近设备权限。应用只在本机匹配 Wi-Fi 名称，不读取坐标或上传该信息。安全提示：校园网门户使用 HTTP 时，账号和密码可能在网络中被明文传输。请核对门户地址，仅在可信校园网内使用。应用不会上传账号信息或运行日志。支持 Dr.COM GET 登录接口。");
        securityNote.setTextSize(13);
        securityNote.setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant));
        content.addView(securityNote);
        return page;
    }

    private void loadSavedValues() {
        CredentialStore.Settings settings = CredentialStore.loadSettings(this);
        ssidInput.setText(settings.ssid);
        endpointInput.setText(DEFAULT_ENDPOINT);
        operatorInput.setText(OPERATOR_LABELS[0], false);
        CredentialStore.AuthConfig config = settings.auth;
        if (config == null) return;
        accountInput.setText(config.account);
        passwordInput.setText(config.password);
        endpointInput.setText(config.endpoint);
        int selected = 5;
        for (int i = 0; i < OPERATOR_SUFFIXES.length; i++) {
            if (OPERATOR_SUFFIXES[i] != null && OPERATOR_SUFFIXES[i].equals(config.suffix)) {
                selected = i;
                break;
            }
        }
        operatorInput.setText(OPERATOR_LABELS[selected], false);
        if (selected == 5) {
            customSuffixInput.setText(config.suffix);
            customSuffixLayout.setVisibility(View.VISIBLE);
        }
    }

    private TextInputEditText addTextField(LinearLayout parent, String hint, String placeholder, int inputType) {
        TextInputLayout layout = createTextFieldLayout(hint, placeholder);
        TextInputEditText edit = (TextInputEditText) layout.getEditText();
        edit.setInputType(inputType);
        parent.addView(layout, bottomParams(dp(12)));
        return edit;
    }

    private TextInputLayout createTextFieldLayout(String hint, String placeholder) {
        TextInputLayout layout = new TextInputLayout(this);
        layout.setHint(hint);
        layout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        TextInputEditText edit = new TextInputEditText(layout.getContext());
        edit.setSingleLine(true);
        edit.setTextSize(16);
        edit.setHint(placeholder);
        layout.addView(edit, new TextInputLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return layout;
    }

    private void addSectionTitle(LinearLayout parent, String title) {
        TextView text = new TextView(this);
        text.setText(title);
        text.setTextSize(18);
        text.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        text.setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurface));
        text.setPadding(0, dp(8), 0, dp(10));
        parent.addView(text, bottomParams(dp(8)));
    }

    private LinearLayout.LayoutParams bottomParams(int bottomMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(bottomMarginDp);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int resolveThemeColor(int attribute) {
        android.util.TypedValue value = new android.util.TypedValue();
        if (getTheme().resolveAttribute(attribute, value, true)) {
            if (value.resourceId != 0) return getColor(value.resourceId);
            return value.data;
        }
        return 0xff202124;
    }

    private boolean saveForm(boolean showErrors) {
        String ssid = valueOf(ssidInput).trim();
        String account = valueOf(accountInput).trim();
        String password = valueOf(passwordInput);
        String endpoint = valueOf(endpointInput).trim();
        String suffix = selectedSuffix();
        if (ssid.isEmpty() || account.isEmpty() || password.isEmpty() || endpoint.isEmpty()) {
            if (showErrors) Toast.makeText(this, "网络名称、账号、密码和门户地址都不能为空", Toast.LENGTH_LONG).show();
            return false;
        }
        try {
            CredentialStore.saveSettings(this, ssid,
                    new CredentialStore.AuthConfig(account, password, suffix, endpoint));
            return true;
        } catch (Exception ignored) {
            if (showErrors) Toast.makeText(this, "凭据加密保存失败", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private String selectedSuffix() {
        int selected = -1;
        String value = operatorInput.getText() == null ? "" : operatorInput.getText().toString();
        for (int i = 0; i < OPERATOR_LABELS.length; i++) {
            if (OPERATOR_LABELS[i].equals(value)) {
                selected = i;
                break;
            }
        }
        if (selected < 0) return "@cmcc";
        if (OPERATOR_SUFFIXES[selected] != null) return OPERATOR_SUFFIXES[selected];
        return valueOf(customSuffixInput).trim();
    }

    private String valueOf(EditText editText) {
        return editText.getText() == null ? "" : editText.getText().toString();
    }

    private void requestPermissionsFor(int action) {
        List<String> required = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            required.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            required.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                required.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (action == ACTION_START_MONITOR
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                required.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }

        if (!required.isEmpty()) {
            pendingAction = action;
            requestPermissions(required.toArray(new String[0]), REQUEST_PERMISSIONS);
        } else {
            runPendingAction(action);
        }
    }


    private String wifiIdentityPermissionHint() {
        boolean missingFineLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED;
        boolean missingNearbyDevices = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED;
        if (missingFineLocation && missingNearbyDevices) return "精确位置权限和附近设备权限";
        if (missingFineLocation) return "精确位置权限";
        if (missingNearbyDevices) return "附近设备权限";
        return "所需权限";
    }

    private void runPendingAction(int action) {
        if (action == ACTION_START_MONITOR) startMonitoring();
        else if (action == ACTION_MANUAL_LOGIN) loginNow();
    }

    private void startMonitoring() {
        if (!WifiIdentity.hasBackgroundPermission(this)) {
            refreshStatus();
            showBackgroundSettings(true);
            return;
        }
        if (!WifiIdentity.isLocationEnabled(this)) {
            refreshStatus();
            resumeMonitorSetup = true;
            Toast.makeText(this, WifiIdentity.LOCATION_DISABLED, Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            return;
        }
        if (!CredentialStore.setMonitorEnabled(this, true, MonitorService.STARTING)) {
            Toast.makeText(this, "无法保存自动监听设置，请重试", Toast.LENGTH_LONG).show();
            refreshStatus();
            return;
        }
        restoreMonitoringIfEnabled(true);
    }

    private void restoreMonitoringIfEnabled(boolean refreshSettings) {
        CredentialStore.MonitorState state = CredentialStore.getMonitorState(this);
        if (!state.enabled || (!refreshSettings && state.listening)
                || WifiIdentity.missingMonitorPermission(this) != null || !WifiIdentity.isLocationEnabled(this)) {
            return;
        }
        if (MonitorService.requestStart(this) && !state.listening) {
            setMonitorChecked(true);
            statusText.setText(MonitorService.STARTING);
        } else {
            refreshStatus();
        }
    }

    private void showBackgroundSettings(boolean startAfterGrant) {
        CharSequence label = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? getPackageManager().getBackgroundPermissionOptionLabel() : "始终允许";
        String description = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? "后台服务只读取 Wi-Fi 名称来匹配目标网络，不读取 GPS 坐标。请在位置权限中选择「" + label
                        + "」并开启精确位置。部分手机还需要在应用电池设置里允许后台活动。"
                : "后台服务只读取 Wi-Fi 名称来匹配目标网络。若系统停止服务，请在应用电池设置里允许后台活动。";
        new MaterialAlertDialogBuilder(this)
                .setTitle("后台权限设置")
                .setMessage(description)
                .setNegativeButton("取消", null)
                .setPositiveButton("继续", (dialog, which) -> {
                    if (startAfterGrant && Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION},
                                REQUEST_BACKGROUND_LOCATION);
                    } else {
                        resumeMonitorSetup = startAfterGrant;
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", getPackageName(), null)));
                    }
                })
                .show();
    }

    private void stopMonitoring() {
        boolean saved = CredentialStore.setMonitorEnabled(this, false, MonitorService.STOPPED);
        stopService(new Intent(this, MonitorService.class));
        if (!saved) Toast.makeText(this, "无法保存关闭状态，请重试", Toast.LENGTH_LONG).show();
        refreshStatus();
    }

    private void loginNow() {
        CredentialStore.Settings settings = CredentialStore.loadSettings(this);
        CredentialStore.AuthConfig config = settings.auth;
        if (config == null || TextUtils.isEmpty(config.account)
                || TextUtils.isEmpty(config.password) || TextUtils.isEmpty(config.endpoint)) {
            Toast.makeText(this, "本地账号配置无法读取，请重新填写并保存设置", Toast.LENGTH_LONG).show();
            return;
        }
        if (!WifiIdentity.isLocationEnabled(this)) {
            Toast.makeText(this, "请开启系统定位服务后重试，Android 才能提供当前 Wi-Fi 名称", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            return;
        }

        String expectedSsid = settings.ssid;
        Network network = findTargetNetwork(expectedSsid);
        if (network == null) {
            Toast.makeText(this, "尚未匹配到目标 Wi-Fi。请确认已连接「" + expectedSsid
                    + "」，并允许" + wifiIdentityPermissionHint() + "及系统定位服务", Toast.LENGTH_LONG).show();
            return;
        }
        manualButton.setEnabled(false);
        boolean automatic = CredentialStore.getMonitorState(this).listening;
        if (!automatic) setStatus("正在手动认证…");
        manualExecutor.execute(() -> {
            CampusPortal.Result result = CampusPortal.authenticate(network, config);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                manualButton.setEnabled(true);
                if (!CredentialStore.getMonitorState(this).listening) {
                    setStatus(result.success ? "手动认证成功" : "手动认证未完成，请检查账号和门户设置");
                }
                Toast.makeText(this, result.success ? "认证成功" : result.message, Toast.LENGTH_LONG).show();
            });
        });
    }

    private Network findTargetNetwork(String expectedSsid) {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network soleWifi = null;
        int wifiCount = 0;
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            wifiCount++;
            soleWifi = network;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && capabilities.getTransportInfo() instanceof WifiInfo) {
                String ssid = WifiIdentity.cleanSsid(((WifiInfo) capabilities.getTransportInfo()).getSSID());
                if (expectedSsid.equals(ssid)) return network;
            }
        }
        // Legacy Wi-Fi identity is for the primary connection, not an arbitrary Network handle.
        if (wifiCount != 1) return null;
        try {
            WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
            if (wifi != null && expectedSsid.equals(WifiIdentity.cleanSsid(wifi.getConnectionInfo().getSSID()))) {
                return soleWifi;
            }
        } catch (SecurityException ignored) {
            // Permission can be revoked while the activity is open.
        }
        return null;
    }

    private void setMonitorChecked(boolean checked) {
        updatingSwitch = true;
        monitorSwitch.setChecked(checked);
        updatingSwitch = false;
    }

    private void refreshStatus() {
        CredentialStore.MonitorState state = CredentialStore.getMonitorState(this);
        String status = state.status;
        if (state.enabled) {
            String permissionProblem = WifiIdentity.missingMonitorPermission(this);
            if (permissionProblem != null) status = permissionProblem;
            else if (!WifiIdentity.isLocationEnabled(this)) status = WifiIdentity.LOCATION_DISABLED;
            else if (!state.listening) status = "自动认证已开启，但后台服务未运行。请检查系统后台限制。";
        }
        statusText.setText(status);
        setMonitorChecked(state.enabled);
        closeSettingsButton.setEnabled(state.enabled && state.listening);
    }

    private void setStatus(String status) {
        CredentialStore.setStatus(this, status, false);
        refreshStatus();
    }
}
