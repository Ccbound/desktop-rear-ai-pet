package com.mirearpet;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Simplified, jargon-free control center for Xiaomi Rear Screen AI Pet (Online Edition).
 * - Separates first-time 3-step onboarding Wizard from daily minimal Dashboard
 * - Unified main control card: Start / Stop Rear Screen Pet + 1-tap Pull Back to Rear
 * - 4-item Anti-Drop Checkup with safe 1-tap system/HyperOS settings navigation
 * - Prominent top OTA update banner + collapsed Advanced Settings & More Modes card
 */
public class MainActivity extends Activity
        implements ShizukuBridge.Listener, DiagLog.Listener, RearGuardService.StateListener {

    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_MIRROR_APK_URL =
            "https://raw.githubusercontent.com/nzz0991999-ai/xiaomi-rear-ai-pet/main/android/dist/Shizuku.apk";
    private static final String SHIZUKU_DOWNLOAD_URL = "https://github.com/RikkaApps/Shizuku/releases";

    static final String PREF_AUTO_KEEP_REAR = "auto_keep_rear";
    static final String PREF_ECO_FACEDOWN = "eco_facedown";
    static final String PREF_ONBOARDING_DONE = "onboarding_done";
    private static final String PREF_NOTIF_EXPLAINED_START = "notif_perm_explained_start";
    private static final String PREF_NOTIF_REQUESTED_ONCE = "notif_perm_requested_once";
    private static final String PREF_MIUI_PERM_CHECKED = "miui_perm_checked";

    private static final int REQ_NOTIF_FOR_LAUNCH = 201;
    private static final int REQ_NOTIF_FOR_GUARD_SWITCH = 202;
    private static final int REQ_NOTIF_FOR_CHECKUP = 203;

    private SharedPreferences prefs;

    // Prominent OTA update banner
    private Button updateBannerBtn;

    // Dashboard readiness capsule + Wizard card + shared 4-item checkup panel
    private LinearLayout readyCapsuleRow;
    private TextView readyCapsuleTitle;
    private TextView readyCapsuleRight;

    private LinearLayout wizardCard;
    private TextView wizardFoldBtn;
    private LinearLayout step1Box;
    private TextView step1Title;
    private LinearLayout step1Body;
    private TextView step1Desc;
    private Button step1InstallBtn;
    private LinearLayout step1RunBtnRow;
    private TextView step1GuideToggle;
    private TextView step1GuideBody;

    private LinearLayout step2Box;
    private TextView step2Title;
    private LinearLayout step2Body;
    private TextView step2Desc;
    private Button step2AuthBtn;
    private Button step2OpenShizukuBtn;
    private Button step2CheckupBtn;

    private LinearLayout step3Box;
    private TextView step3Title;
    private LinearLayout step3Body;
    private Button step3StartBtn;

    // 4-item Anti-Drop Checkup panel
    private LinearLayout checkupCard;
    private TextView checkupShizukuDot;
    private TextView checkupShizukuSub;
    private TextView checkupShizukuBadge;
    private TextView checkupNotifDot;
    private TextView checkupNotifSub;
    private TextView checkupNotifBadge;
    private TextView checkupBatteryDot;
    private TextView checkupBatterySub;
    private TextView checkupBatteryBadge;
    private TextView checkupMiuiDot;
    private TextView checkupMiuiSub;

    // PC Connection Bar (single-line green capsule when connected; expands when disconnected or toggled)
    private LinearLayout pcConnectedCapsule;
    private TextView pcConnectedText;
    private TextView pcSwitchToggle;
    private LinearLayout pcEditorCard;
    private TextView pcEditorHeaderAction;
    private TextView pcStatusHint;
    private LinearLayout discoveredBox;
    private EditText urlInput;
    private Button saveUrlBtn;
    private Button scanBtn;

    // Core Main Control Card
    private LinearLayout mainControlCard;
    private TextView mainStatusDot;
    private TextView mainStatusTitle;
    private TextView mainStatusSub;
    private Button mainPrimaryBtn;
    private Button mainRepinBtn;

    // Bottom Collapsed Advanced Settings & More Modes Card
    private TextView advancedToggle;
    private LinearLayout advancedBody;
    private Switch autoKeepRearSwitch;
    private Switch ecoFaceDownSwitch;
    private Button checkUpdateBtn;
    private Button reinstallShizukuBtn;
    private TextView diagToggle;
    private LinearLayout diagContentBox;
    private TextView diagLogView;

    // Runtime UI state
    private boolean syncingSwitches = false;
    private boolean pendingAutoKeepSwitchEnable = false;
    private boolean checkupExpanded = false;
    private boolean pcManualEditOpen = false;
    private boolean pcSearching = false;
    private boolean pcVerifiedConnected = false;
    private String activeServerUrl = "";
    private String pcConnectedDisplay = "";
    private int pcProbeSeq = 0;
    private int pcDiscoverySeq = 0;
    private boolean updatingUrlInputProgrammatically = false;
    private boolean urlDraftDirty = false;
    private int urlDraftEditGen = 0;

    private boolean stoppingInFlight = false;
    private boolean shizukuInstallingInFlight = false;
    private String shizukuInstallStatusText = "";

    private List<LanDiscovery.DiscoveredHost> lastHosts;
    private AppUpdater.UpdateInfo pendingUpdate;
    private long lastAutoUpdateCheckAt = -1L;
    private int updateCheckSequence;
    private int lastAppliedUpdateCheck;
    private boolean manualUpdateCheckInFlight;

    // Non-stacking, rate-limited Toast state
    private Toast activeToast;
    private String lastToastMsg = "";
    private long lastToastAt = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE);
        activeServerUrl = normalizeServerUrl(prefs.getString("url", ""));
        ShizukuBridge.initContext(getApplicationContext());
        ShizukuBridge.requestBinderFromManager(this);

        // Migrate existing authorized users smoothly into daily Dashboard mode
        if (!prefs.contains(PREF_ONBOARDING_DONE)
                && (ShizukuBridge.isPermissionGranted()
                || RearGuardService.isRunning
                || RearPetActivity.hasRearInstance())) {
            prefs.edit().putBoolean(PREF_ONBOARDING_DONE, true).apply();
        }

        ShizukuBridge.addListener(this);
        RearGuardService.addStateListener(this);
        DiagLog.addListener(this);

        getWindow().setStatusBarColor(Color.parseColor("#0B0E14"));
        getWindow().setNavigationBarColor(Color.parseColor("#0B0E14"));

        setContentView(buildUi());

        DiagLog.setServerUrl(activeServerUrl);
        DiagLog.log("App", "v" + AppUpdater.getLocalVersionName(this) + " | "
                + Build.MANUFACTURER + " " + Build.MODEL + " | Android " + Build.VERSION.RELEASE);

        ShizukuBridge.captureOfficialRearRotation(this, ShizukuBridge.detectRearDisplayId(this));
        refreshStatusUi();
        startDiscovery(false);
        checkForUpdate(false, false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppUpdater.onActivityResumed(this);
        ShizukuBridge.requestBinderFromManager(this);
        ShizukuBridge.captureOfficialRearRotation(this, ShizukuBridge.detectRearDisplayId(this));
        refreshStatusUi();
        if (!pcVerifiedConnected && !pcSearching && !activeServerUrl.isEmpty()) {
            probeCurrentPcAsync(activeServerUrl, false);
        }
        checkForUpdate(false, false);
    }

    @Override
    protected void onPause() {
        AppUpdater.onActivityPaused();
        super.onPause();
    }

    private Appearance appearance;

    @Override
    protected void onStart() {
        super.onStart();
        if (!isFinishing() && !isDestroyed() && appearance != null) appearance.startPreview();
    }

    @Override
    protected void onStop() {
        if (appearance != null) appearance.stopPreview();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (appearance != null) appearance.stopPreview();
        ShizukuBridge.removeListener(this);
        RearGuardService.removeStateListener(this);
        DiagLog.removeListener(this);
        if (activeToast != null) {
            try { activeToast.cancel(); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onShizukuStateChanged() {
        refreshStatusUi();
    }

    @Override
    public void onGuardStateChanged() {
        refreshStatusUi();
    }

    @Override
    public void onLogUpdated() {
        if (diagLogView != null) {
            diagLogView.setText(diagnosticSummary());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = isNotificationPermissionGranted();
        refreshStatusUi();
        if (requestCode == REQ_NOTIF_FOR_LAUNCH) {
            executeStartRearPet();
        } else if (requestCode == REQ_NOTIF_FOR_GUARD_SWITCH) {
            pendingAutoKeepSwitchEnable = false;
            if (!granted) {
                rollbackAutoKeepRear("未授予通知权限，暂未开启自动常驻（也可重新打开并选暂不开启通知）");
            } else {
                applyEnableAutoKeepRear();
            }
        } else if (requestCode == REQ_NOTIF_FOR_CHECKUP) {
            if (granted) {
                showToast("通知权限已开启");
            } else if (Build.VERSION.SDK_INT >= 33
                    && !shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS")) {
                openNotificationSettings();
            }
        }
    }

    private void showToast(String msg) {
        showToast(msg, false);
    }

    private void showToast(String msg, boolean longDuration) {
        if (msg == null || msg.trim().isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (msg.equals(lastToastMsg) && (now - lastToastAt) < 2000L) {
            return;
        }
        if (activeToast != null) {
            try { activeToast.cancel(); } catch (Throwable ignored) {}
        }
        lastToastMsg = msg;
        lastToastAt = now;
        activeToast = Toast.makeText(this, msg, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
        activeToast.show();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundedBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            gd.setStroke(dp(1), strokeColor);
        }
        return gd;
    }

    private LinearLayout makeCard(int fillColor, int strokeColor, int radiusDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBg(fillColor, strokeColor, radiusDp));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private Button makeButton(String text, int bgColor, int textColor, int strokeColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(14f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedBg(bgColor, strokeColor, 12));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        return b;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(Color.parseColor("#1D283A"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(12);
        v.setLayoutParams(lp);
        return v;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B0E14"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int padH = dp(18);
        final int padTopBase = dp(14);
        final int padBottomBase = dp(26);
        root.setPadding(padH, padTopBase, padH, padBottomBase);

        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setBackgroundColor(0xff0b0e14);
        frame.setClipToPadding(true);
        frame.setClipChildren(true);
        scroll.setClipChildren(true);
        scroll.setClipToPadding(true);
        frame.addView(scroll);
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        // 1. Clean Top Header
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hrLp.bottomMargin = dp(12);
        headerRow.setLayoutParams(hrLp);

        TextView title = new TextView(this);
        title.setText("背屏 AI 桌宠");
        title.setTextColor(Color.parseColor("#34E8FF"));
        title.setTextSize(22f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        headerRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView sub = new TextView(this);
        sub.setText("v" + AppUpdater.getLocalVersionName(this));
        sub.setTextColor(0xffaae8dd);
        sub.setTextSize(12);
        sub.setBackground(roundedBg(0xff14252b, 0xff27434a, 10));
        sub.setPadding(dp(10), dp(5), dp(10), dp(5));
        headerRow.addView(sub);
        root.addView(headerRow);

        // 2. Prominent Top OTA Update Banner (never buried inside collapsed menus)
        updateBannerBtn = makeButton("✨ 发现新版本 · 立即更新",
                Color.parseColor("#1E1545"), Color.parseColor("#EAD8FF"), Color.parseColor("#946BFF"));
        updateBannerBtn.setTextSize(13.5f);
        updateBannerBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams ubLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ubLp.bottomMargin = dp(12);
        updateBannerBtn.setLayoutParams(ubLp);
        updateBannerBtn.setVisibility(View.GONE);
        updateBannerBtn.setOnClickListener(v -> startPendingUpdate());
        root.addView(updateBannerBtn);

        // 3A. Daily Ready Mode: Single-Line Readiness & Anti-Drop Checkup Capsule
        readyCapsuleRow = new LinearLayout(this);
        readyCapsuleRow.setOrientation(LinearLayout.HORIZONTAL);
        readyCapsuleRow.setGravity(Gravity.CENTER_VERTICAL);
        readyCapsuleRow.setBackground(roundedBg(Color.parseColor("#0D211B"), Color.parseColor("#256B50"), 14));
        readyCapsuleRow.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rcLp.bottomMargin = dp(10);
        readyCapsuleRow.setLayoutParams(rcLp);

        readyCapsuleTitle = new TextView(this);
        readyCapsuleTitle.setText("● 背屏已就绪");
        readyCapsuleTitle.setTextColor(Color.parseColor("#7CFFBE"));
        readyCapsuleTitle.setTextSize(13f);
        readyCapsuleTitle.setTypeface(Typeface.DEFAULT_BOLD);
        readyCapsuleTitle.setSingleLine(true);
        readyCapsuleTitle.setEllipsize(TextUtils.TruncateAt.END);
        readyCapsuleTitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        readyCapsuleRow.addView(readyCapsuleTitle);

        readyCapsuleRight = new TextView(this);
        readyCapsuleRight.setText("查看 ▾");
        readyCapsuleRight.setTextColor(Color.parseColor("#9CD6C0"));
        readyCapsuleRight.setTextSize(12f);
        readyCapsuleRow.addView(readyCapsuleRight);

        readyCapsuleRow.setOnClickListener(v -> {
            checkupExpanded = !checkupExpanded;
            refreshStatusUi();
        });
        root.addView(readyCapsuleRow);

        // 3B. First-Time / Unready Mode: 3-Step Quick Onboarding Wizard Card
        root.addView(buildWizardCard());

        // 3C. Shared 4-Item Anti-Drop Checkup Panel (expands beneath capsule or wizard)
        root.addView(buildCheckupCard());

        root.addView(buildMainControlCard());
        appearance = new Appearance(this, prefs);
        root.addView(appearance);
        root.addView(buildPcConnectionSection());
        root.addView(buildAdvancedCard());

        scroll.addView(root);
        return frame;
    }

    private View buildWizardCard() {
        wizardCard = makeCard(Color.parseColor("#111824"), Color.parseColor("#2A3E59"), 16);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = dp(10);
        header.setLayoutParams(hLp);

        TextView wTitle = new TextView(this);
        wTitle.setText("3 步开通向导");
        wTitle.setTextColor(Color.parseColor("#EAF6FF"));
        wTitle.setTextSize(16f);
        wTitle.setTypeface(Typeface.DEFAULT_BOLD);
        wTitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(wTitle);

        wizardFoldBtn = new TextView(this);
        wizardFoldBtn.setText("进入极简首页 ▸");
        wizardFoldBtn.setTextColor(Color.parseColor("#7ADDF5"));
        wizardFoldBtn.setTextSize(12f);
        wizardFoldBtn.setPadding(dp(8), dp(4), dp(2), dp(4));
        wizardFoldBtn.setVisibility(View.GONE);
        wizardFoldBtn.setOnClickListener(v -> {
            prefs.edit().putBoolean(PREF_ONBOARDING_DONE, true).apply();
            refreshStatusUi();
        });
        header.addView(wizardFoldBtn);
        wizardCard.addView(header);

        // Step 1: Install & Start Shizuku
        step1Box = new LinearLayout(this);
        step1Box.setOrientation(LinearLayout.VERTICAL);
        step1Box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams s1Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s1Lp.bottomMargin = dp(8);
        step1Box.setLayoutParams(s1Lp);

        step1Title = new TextView(this);
        step1Title.setTextSize(14f);
        step1Title.setTypeface(Typeface.DEFAULT_BOLD);
        step1Box.addView(step1Title);

        step1Body = new LinearLayout(this);
        step1Body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams s1bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s1bLp.topMargin = dp(6);
        step1Body.setLayoutParams(s1bLp);

        step1Desc = new TextView(this);
        step1Desc.setTextColor(Color.parseColor("#A9BED4"));
        step1Desc.setTextSize(12f);
        step1Desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams s1dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s1dLp.bottomMargin = dp(8);
        step1Desc.setLayoutParams(s1dLp);
        step1Body.addView(step1Desc);

        step1InstallBtn = makeButton("一键安装 Shizuku",
                Color.parseColor("#2A2110"), Color.parseColor("#FFD470"), Color.parseColor("#8A6820"));
        step1InstallBtn.setOnClickListener(v -> installOrDownloadShizuku());
        step1Body.addView(step1InstallBtn);

        step1RunBtnRow = new LinearLayout(this);
        step1RunBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button openShzBtn = makeButton("打开 Shizuku",
                Color.parseColor("#0E3A4A"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        openShzBtn.setTextSize(13f);
        LinearLayout.LayoutParams osLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f);
        osLp.rightMargin = dp(8);
        openShzBtn.setLayoutParams(osLp);
        openShzBtn.setOnClickListener(v -> openShizukuManager());
        step1RunBtnRow.addView(openShzBtn);

        Button devOptBtn = makeButton("去开发者选项",
                Color.parseColor("#182436"), Color.parseColor("#D5E5F5"), Color.parseColor("#2E4868"));
        devOptBtn.setTextSize(13f);
        devOptBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        devOptBtn.setOnClickListener(v -> openDeveloperSettings());
        step1RunBtnRow.addView(devOptBtn);
        step1Body.addView(step1RunBtnRow);

        step1GuideToggle = new TextView(this);
        step1GuideToggle.setText("▸ 查看详细步骤");
        step1GuideToggle.setTextColor(Color.parseColor("#7ADDF5"));
        step1GuideToggle.setTextSize(12f);
        step1GuideToggle.setPadding(dp(2), dp(8), dp(2), dp(2));
        step1Body.addView(step1GuideToggle);

        step1GuideBody = new TextView(this);
        step1GuideBody.setText(
                "1.「设置 → 我的设备 → 全部参数」连点 OS 版本开启开发者选项；\n"
                + "2. 点「去开发者选项」打开：USB 调试、无线调试、USB 调试（安全设置）；\n"
                + "3. 打开 Shizuku 点「配对」填无线调试 6 位码 → 返回点「启动」。"
        );
        step1GuideBody.setTextColor(Color.parseColor("#9AB0C6"));
        step1GuideBody.setTextSize(11.5f);
        step1GuideBody.setLineSpacing(dp(3), 1f);
        step1GuideBody.setBackground(roundedBg(Color.parseColor("#0A0E16"), Color.parseColor("#1E2C40"), 10));
        step1GuideBody.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gbLp.topMargin = dp(6);
        step1GuideBody.setLayoutParams(gbLp);
        step1GuideBody.setVisibility(View.GONE);
        step1GuideToggle.setOnClickListener(v -> {
            boolean show = step1GuideBody.getVisibility() != View.VISIBLE;
            step1GuideBody.setVisibility(show ? View.VISIBLE : View.GONE);
            step1GuideToggle.setText(show ? "▾ 收起详细步骤" : "▸ 查看详细步骤");
        });
        step1Body.addView(step1GuideBody);
        step1Box.addView(step1Body);
        wizardCard.addView(step1Box);

        // Step 2: Authorize Shizuku & Check Anti-Drop Settings
        step2Box = new LinearLayout(this);
        step2Box.setOrientation(LinearLayout.VERTICAL);
        step2Box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams s2Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2Lp.bottomMargin = dp(8);
        step2Box.setLayoutParams(s2Lp);

        step2Title = new TextView(this);
        step2Title.setTextSize(14f);
        step2Title.setTypeface(Typeface.DEFAULT_BOLD);
        step2Box.addView(step2Title);

        step2Body = new LinearLayout(this);
        step2Body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams s2bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2bLp.topMargin = dp(6);
        step2Body.setLayoutParams(s2bLp);

        step2Desc = new TextView(this);
        step2Desc.setTextColor(Color.parseColor("#A9BED4"));
        step2Desc.setTextSize(12f);
        step2Desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams s2dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2dLp.bottomMargin = dp(8);
        step2Desc.setLayoutParams(s2dLp);
        step2Body.addView(step2Desc);

        step2AuthBtn = makeButton("一键授权 Shizuku",
                Color.parseColor("#0E3A4A"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        LinearLayout.LayoutParams s2aLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2aLp.bottomMargin = dp(6);
        step2AuthBtn.setLayoutParams(s2aLp);
        step2AuthBtn.setOnClickListener(v -> handleShizukuAction());
        step2Body.addView(step2AuthBtn);

        step2OpenShizukuBtn = makeButton("未弹出窗口？打开 Shizuku 手动授权",
                Color.parseColor("#141C2A"), Color.parseColor("#A5BACF"), Color.parseColor("#26354B"));
        step2OpenShizukuBtn.setTextSize(12f);
        step2OpenShizukuBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        step2OpenShizukuBtn.setOnClickListener(v -> openShizukuManager());
        step2Body.addView(step2OpenShizukuBtn);

        step2CheckupBtn = makeButton("权限体检",
                Color.parseColor("#152638"), Color.parseColor("#92EDFF"), Color.parseColor("#2D5678"));
        step2CheckupBtn.setTextSize(12.5f);
        step2CheckupBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        step2CheckupBtn.setOnClickListener(v -> {
            checkupExpanded = !checkupExpanded;
            refreshStatusUi();
        });
        step2Body.addView(step2CheckupBtn);
        step2Box.addView(step2Body);
        wizardCard.addView(step2Box);

        // Step 3: Start Rear Screen Pet
        step3Box = new LinearLayout(this);
        step3Box.setOrientation(LinearLayout.VERTICAL);
        step3Box.setPadding(dp(12), dp(10), dp(12), dp(10));

        step3Title = new TextView(this);
        step3Title.setTextSize(14f);
        step3Title.setTypeface(Typeface.DEFAULT_BOLD);
        step3Box.addView(step3Title);

        step3Body = new LinearLayout(this);
        step3Body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams s3bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s3bLp.topMargin = dp(8);
        step3Body.setLayoutParams(s3bLp);

        step3StartBtn = makeButton("开启背屏桌宠",
                Color.parseColor("#0E4256"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        step3StartBtn.setTextSize(16f);
        step3StartBtn.setPadding(dp(16), dp(13), dp(16), dp(13));
        step3StartBtn.setOnClickListener(v -> handleStartRearPetClick());
        step3Body.addView(step3StartBtn);
        step3Box.addView(step3Body);
        wizardCard.addView(step3Box);

        return wizardCard;
    }

    private View buildCheckupCard() {
        checkupCard = makeCard(Color.parseColor("#101723"), Color.parseColor("#273A54"), 15);
        checkupCard.setVisibility(View.GONE);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = dp(8);
        header.setLayoutParams(hLp);

        TextView title = new TextView(this);
        title.setText("权限体检（点击未绿项一键直达设置）");
        title.setTextColor(Color.parseColor("#EAF6FF"));
        title.setTextSize(13.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("收起 ▴");
        closeBtn.setTextColor(Color.parseColor("#84A0BC"));
        closeBtn.setTextSize(12f);
        closeBtn.setPadding(dp(8), dp(2), dp(2), dp(2));
        closeBtn.setOnClickListener(v -> {
            checkupExpanded = false;
            refreshStatusUi();
        });
        header.addView(closeBtn);
        checkupCard.addView(header);

        // Item 1: Shizuku Authorization
        TextView[] r1 = addCheckupItem(checkupCard, "Shizuku 授权", v -> handleCheckupShizukuClick(), true);
        checkupShizukuDot = r1[0];
        checkupShizukuSub = r1[1];
        checkupShizukuBadge = r1[2];

        // Item 2: Notification Permission
        TextView[] r2 = addCheckupItem(checkupCard, "通知权限", v -> handleCheckupNotificationClick(), true);
        checkupNotifDot = r2[0];
        checkupNotifSub = r2[1];
        checkupNotifBadge = r2[2];

        // Item 3: Unrestricted Battery Policy
        TextView[] r3 = addCheckupItem(checkupCard, "省电策略无限制", v -> openBatterySaverSettings(), true);
        checkupBatteryDot = r3[0];
        checkupBatterySub = r3[1];
        checkupBatteryBadge = r3[2];

        // Item 4: Xiaomi Auto-Start & Background Pop-up Permissions
        LinearLayout item4 = new LinearLayout(this);
        item4.setOrientation(LinearLayout.VERTICAL);
        item4.setBackground(roundedBg(Color.parseColor("#0B1019"), Color.parseColor("#1E2C40"), 11));
        item4.setPadding(dp(12), dp(10), dp(12), dp(10));
        item4.setOnClickListener(v -> openMiuiBackgroundPermSettings());

        LinearLayout item4Top = new LinearLayout(this);
        item4Top.setOrientation(LinearLayout.HORIZONTAL);
        item4Top.setGravity(Gravity.CENTER_VERTICAL);

        checkupMiuiDot = new TextView(this);
        checkupMiuiDot.setText("●");
        checkupMiuiDot.setTextSize(13f);
        LinearLayout.LayoutParams mdLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mdLp.rightMargin = dp(8);
        checkupMiuiDot.setLayoutParams(mdLp);
        item4Top.addView(checkupMiuiDot);

        LinearLayout item4TextCol = new LinearLayout(this);
        item4TextCol.setOrientation(LinearLayout.VERTICAL);
        item4TextCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView item4Name = new TextView(this);
        item4Name.setText("小米自启动与后台弹出权限");
        item4Name.setTextColor(Color.parseColor("#E3EFFB"));
        item4Name.setTextSize(13f);
        item4Name.setTypeface(Typeface.DEFAULT_BOLD);
        item4TextCol.addView(item4Name);

        checkupMiuiSub = new TextView(this);
        checkupMiuiSub.setText("开启「自启动」与「后台弹出界面」，切换背屏更稳");
        checkupMiuiSub.setTextColor(Color.parseColor("#8CA2B8"));
        checkupMiuiSub.setTextSize(11.5f);
        item4TextCol.addView(checkupMiuiSub);
        item4Top.addView(item4TextCol);
        item4.addView(item4Top);

        LinearLayout item4Btns = new LinearLayout(this);
        item4Btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ibLp.topMargin = dp(8);
        item4Btns.setLayoutParams(ibLp);

        Button autoStartBtn = makeButton("去开启自启动 ▸",
                Color.parseColor("#142234"), Color.parseColor("#92EDFF"), Color.parseColor("#2A4A6B"));
        autoStartBtn.setTextSize(11.5f);
        autoStartBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        asLp.rightMargin = dp(8);
        autoStartBtn.setLayoutParams(asLp);
        autoStartBtn.setOnClickListener(v -> openMiuiAutoStartSettings());
        item4Btns.addView(autoStartBtn);

        Button bgPopupBtn = makeButton("后台弹出权限 ▸",
                Color.parseColor("#142234"), Color.parseColor("#92EDFF"), Color.parseColor("#2A4A6B"));
        bgPopupBtn.setTextSize(11.5f);
        bgPopupBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        bgPopupBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bgPopupBtn.setOnClickListener(v -> openMiuiBackgroundPermSettings());
        item4Btns.addView(bgPopupBtn);

        item4.addView(item4Btns);
        checkupCard.addView(item4);

        return checkupCard;
    }

    private TextView[] addCheckupItem(LinearLayout parent, String titleText,
                                      View.OnClickListener onClick, boolean addBottomGap) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundedBg(Color.parseColor("#0B1019"), Color.parseColor("#1E2C40"), 11));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (addBottomGap) rLp.bottomMargin = dp(7);
        row.setLayoutParams(rLp);
        row.setOnClickListener(onClick);

        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextSize(13f);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dLp.rightMargin = dp(8);
        dot.setLayoutParams(dLp);
        row.addView(dot);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(titleText);
        name.setTextColor(Color.parseColor("#E3EFFB"));
        name.setTextSize(13f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(name);

        TextView sub = new TextView(this);
        sub.setTextColor(Color.parseColor("#8CA2B8"));
        sub.setTextSize(11.5f);
        textCol.addView(sub);
        row.addView(textCol);

        TextView badge = new TextView(this);
        badge.setTextSize(12f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(dp(8), dp(2), dp(2), dp(2));
        row.addView(badge);

        parent.addView(row);
        return new TextView[]{dot, sub, badge};
    }

    private View buildPcConnectionSection() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        // Compact single-line connected capsule
        pcConnectedCapsule = new LinearLayout(this);
        pcConnectedCapsule.setOrientation(LinearLayout.HORIZONTAL);
        pcConnectedCapsule.setGravity(Gravity.CENTER_VERTICAL);
        pcConnectedCapsule.setBackground(roundedBg(Color.parseColor("#0D241C"), Color.parseColor("#287054"), 14));
        pcConnectedCapsule.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        capLp.bottomMargin = dp(12);
        pcConnectedCapsule.setLayoutParams(capLp);

        pcConnectedText = new TextView(this);
        pcConnectedText.setTextColor(Color.parseColor("#7CFFBE"));
        pcConnectedText.setTextSize(13f);
        pcConnectedText.setTypeface(Typeface.DEFAULT_BOLD);
        pcConnectedText.setSingleLine(true);
        pcConnectedText.setEllipsize(TextUtils.TruncateAt.END);
        pcConnectedText.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pcConnectedCapsule.addView(pcConnectedText);

        pcSwitchToggle = new TextView(this);
        pcSwitchToggle.setText("切换");
        pcSwitchToggle.setTextColor(Color.parseColor("#92EDFF"));
        pcSwitchToggle.setTextSize(12f);
        pcSwitchToggle.setTypeface(Typeface.DEFAULT_BOLD);
        pcSwitchToggle.setPadding(dp(10), dp(2), dp(2), dp(2));
        pcConnectedCapsule.addView(pcSwitchToggle);

        pcConnectedCapsule.setOnClickListener(v -> {
            if (!urlDraftDirty) {
                setUrlInputProgrammatically(activeServerUrl);
            }
            pcManualEditOpen = true;
            refreshPcUi();
        });
        wrap.addView(pcConnectedCapsule);

        // Expanded PC Connection Card (only shown when disconnected or user tapped "切换")
        pcEditorCard = makeCard(Color.parseColor("#111722"), Color.parseColor("#243248"), 16);

        LinearLayout editorHeader = new LinearLayout(this);
        editorHeader.setOrientation(LinearLayout.HORIZONTAL);
        editorHeader.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ehLp.bottomMargin = dp(8);
        editorHeader.setLayoutParams(ehLp);

        TextView editorTitle = new TextView(this);
        editorTitle.setText("连接电脑服务");
        editorTitle.setTextColor(Color.parseColor("#EAF6FF"));
        editorTitle.setTextSize(14.5f);
        editorTitle.setTypeface(Typeface.DEFAULT_BOLD);
        editorTitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        editorHeader.addView(editorTitle);

        pcEditorHeaderAction = new TextView(this);
        pcEditorHeaderAction.setText("收起 ▴");
        pcEditorHeaderAction.setTextColor(Color.parseColor("#84A0BC"));
        pcEditorHeaderAction.setTextSize(12f);
        pcEditorHeaderAction.setPadding(dp(8), dp(2), dp(2), dp(2));
        pcEditorHeaderAction.setOnClickListener(v -> {
            setUrlInputProgrammatically(activeServerUrl);
            if (urlInput != null) {
                urlInput.clearFocus();
            }
            pcManualEditOpen = false;
            refreshPcUi();
        });
        editorHeader.addView(pcEditorHeaderAction);
        pcEditorCard.addView(editorHeader);

        pcStatusHint = new TextView(this);
        pcStatusHint.setTextColor(Color.parseColor("#90A7BF"));
        pcStatusHint.setTextSize(12f);
        pcStatusHint.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        shLp.bottomMargin = dp(8);
        pcStatusHint.setLayoutParams(shLp);
        pcEditorCard.addView(pcStatusHint);

        discoveredBox = new LinearLayout(this);
        discoveredBox.setOrientation(LinearLayout.VERTICAL);
        pcEditorCard.addView(discoveredBox);

        urlInput = new EditText(this);
        urlInput.setHint("手动输入电脑地址，如 http://192.168.1.8:8765/");
        urlInput.setHintTextColor(Color.parseColor("#5B6E82"));
        urlInput.setTextColor(Color.WHITE);
        urlInput.setTextSize(13f);
        urlInput.setSingleLine(true);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setBackground(roundedBg(Color.parseColor("#0A0E16"), Color.parseColor("#2B3B52"), 10));
        urlInput.setPadding(dp(12), dp(9), dp(12), dp(9));
        setUrlInputProgrammatically(activeServerUrl);
        urlInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus && pcEditorCard != null && pcEditorCard.getVisibility() == View.VISIBLE) {
                pcManualEditOpen = true;
            }
        });
        urlInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (updatingUrlInputProgrammatically) return;
                urlDraftEditGen++;
                String draftNorm = normalizeUrlForCompare(s != null ? s.toString() : "");
                String activeNorm = normalizeUrlForCompare(activeServerUrl);
                urlDraftDirty = !draftNorm.equals(activeNorm);
                if (urlDraftDirty || (pcEditorCard != null && pcEditorCard.getVisibility() == View.VISIBLE)) {
                    pcManualEditOpen = true;
                }
            }
        });
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        urlLp.topMargin = dp(6);
        urlLp.bottomMargin = dp(10);
        urlInput.setLayoutParams(urlLp);
        pcEditorCard.addView(urlInput);
        android.widget.HorizontalScrollView recent = new android.widget.HorizontalScrollView(this);
        addresses = new LinearLayout(this);
        recent.addView(addresses);
        pcEditorCard.addView(recent);
        renderAddresses(activeServerUrl);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        saveUrlBtn = makeButton("连接此地址",
                Color.parseColor("#0E3A4A"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        saveUrlBtn.setTextSize(12.5f);
        LinearLayout.LayoutParams suLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        suLp.rightMargin = dp(8);
        saveUrlBtn.setLayoutParams(suLp);
        saveUrlBtn.setOnClickListener(v -> handleManualUrlSave());
        btnRow.addView(saveUrlBtn);

        scanBtn = makeButton("重新搜索",
                Color.parseColor("#182436"), Color.parseColor("#D5E5F5"), Color.parseColor("#2B4866"));
        scanBtn.setTextSize(12.5f);
        scanBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        scanBtn.setOnClickListener(v -> startDiscovery(true));
        btnRow.addView(scanBtn);

        pcEditorCard.addView(btnRow);
        wrap.addView(pcEditorCard);
        return wrap;
    }

    private View buildMainControlCard() {
        mainControlCard = makeCard(Color.parseColor("#101926"), Color.parseColor("#283F5C"), 18);
        mainControlCard.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        mainStatusDot = new TextView(this);
        mainStatusDot.setText("●");
        mainStatusDot.setTextSize(14f);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dotLp.rightMargin = dp(8);
        mainStatusDot.setLayoutParams(dotLp);
        statusRow.addView(mainStatusDot);

        mainStatusTitle = new TextView(this);
        mainStatusTitle.setTextSize(15.5f);
        mainStatusTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mainStatusTitle.setTextColor(Color.parseColor("#EAF6FF"));
        statusRow.addView(mainStatusTitle);
        mainControlCard.addView(statusRow);

        mainStatusSub = new TextView(this);
        mainStatusSub.setTextSize(12f);
        mainStatusSub.setTextColor(Color.parseColor("#8FA6BD"));
        mainStatusSub.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(5);
        subLp.bottomMargin = dp(14);
        mainStatusSub.setLayoutParams(subLp);
        mainControlCard.addView(mainStatusSub);

        mainPrimaryBtn = makeButton("开启背屏桌宠",
                Color.parseColor("#0E4256"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        mainPrimaryBtn.setTextSize(16.5f);
        mainPrimaryBtn.setPadding(dp(16), dp(14), dp(16), dp(14));
        mainPrimaryBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        mainPrimaryBtn.setOnClickListener(v -> {
            if (isPetCurrentlyRunning()) {
                handleStopRearPetClick();
            } else {
                handleStartRearPetClick();
            }
        });
        mainControlCard.addView(mainPrimaryBtn);

        mainRepinBtn = makeButton("立即拉回背屏",
                Color.parseColor("#142738"), Color.parseColor("#92EDFF"), Color.parseColor("#2E5C7E"));
        mainRepinBtn.setTextSize(16f);
        mainRepinBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams rpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rpLp.topMargin = dp(10);
        mainRepinBtn.setLayoutParams(rpLp);
        mainRepinBtn.setVisibility(View.GONE);
        mainRepinBtn.setOnClickListener(v -> handleRepinRearPetClick());
        mainControlCard.addView(mainRepinBtn);

        return mainControlCard;
    }

    private View buildAdvancedCard() {
        LinearLayout advCard = makeCard(Color.parseColor("#0F1520"), Color.parseColor("#1F2B3D"), 16);

        advancedToggle = new TextView(this);
        advancedToggle.setText("▸ 更多与偏好");
        advancedToggle.setTextColor(Color.parseColor("#A4BACF"));
        advancedToggle.setTextSize(13.5f);
        advancedToggle.setTypeface(Typeface.DEFAULT_BOLD);
        advancedToggle.setGravity(android.view.Gravity.CENTER_VERTICAL);
        advancedToggle.setMinHeight(dp(44));
        advancedToggle.setPadding(dp(2), 0, dp(2), 0);
        advCard.addView(advancedToggle);

        advancedBody = new LinearLayout(this);
        advancedBody.setOrientation(LinearLayout.VERTICAL);
        advancedBody.setVisibility(View.GONE);
        LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        abLp.topMargin = dp(12);
        advancedBody.setLayoutParams(abLp);

        advancedToggle.setOnClickListener(v -> {
            boolean show = advancedBody.getVisibility() != View.VISIBLE;
            advancedBody.setVisibility(show ? View.VISIBLE : View.GONE);
            advancedToggle.setText((show ? "▾ " : "▸ ") + "更多与偏好");
        });

        // 1. Auto Keep Rear Resident Toggle (default ON, plain-language replacement for Guard Mode)
        LinearLayout keepRow = new LinearLayout(this);
        keepRow.setOrientation(LinearLayout.HORIZONTAL);
        keepRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout keepTextCol = new LinearLayout(this);
        keepTextCol.setOrientation(LinearLayout.VERTICAL);
        keepTextCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView keepTitle = new TextView(this);
        keepTitle.setText("锁屏自动常驻");
        keepTitle.setTextColor(Color.parseColor("#E3EFFB"));
        keepTitle.setTextSize(13.5f);
        keepTitle.setTypeface(Typeface.DEFAULT_BOLD);
        keepTextCol.addView(keepTitle);

        TextView keepSub = new TextView(this);
        keepSub.setText("锁屏后自动恢复显示");
        keepSub.setTextColor(Color.parseColor("#7F97AE"));
        keepSub.setTextSize(11.5f);
        keepTextCol.addView(keepSub);
        keepRow.addView(keepTextCol);

        autoKeepRearSwitch = new Switch(this);
        autoKeepRearSwitch.setChecked(prefs.getBoolean(PREF_AUTO_KEEP_REAR, true));
        autoKeepRearSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingSwitches) return;
            handleAutoKeepRearSwitchChanged(checked);
        });
        keepRow.addView(autoKeepRearSwitch);
        advancedBody.addView(keepRow);

        advancedBody.addView(makeDivider());

        // 2. Back-Face-Down Auto Black Screen Power Saving Toggle
        LinearLayout ecoRow = new LinearLayout(this);
        ecoRow.setOrientation(LinearLayout.HORIZONTAL);
        ecoRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout ecoTextCol = new LinearLayout(this);
        ecoTextCol.setOrientation(LinearLayout.VERTICAL);
        ecoTextCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView ecoTitle = new TextView(this);
        ecoTitle.setText("贴桌休眠省电");
        ecoTitle.setTextColor(Color.parseColor("#E3EFFB"));
        ecoTitle.setTextSize(13.5f);
        ecoTitle.setTypeface(Typeface.DEFAULT_BOLD);
        ecoTextCol.addView(ecoTitle);

        TextView ecoSub = new TextView(this);
        ecoSub.setText("平放 5 秒休眠，拿起唤醒");
        ecoSub.setTextColor(Color.parseColor("#7F97AE"));
        ecoSub.setTextSize(11.5f);
        ecoTextCol.addView(ecoSub);
        ecoRow.addView(ecoTextCol);

        ecoFaceDownSwitch = new Switch(this);
        ecoFaceDownSwitch.setChecked(prefs.getBoolean(PREF_ECO_FACEDOWN, true));
        ecoFaceDownSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingSwitches) return;
            prefs.edit().putBoolean(PREF_ECO_FACEDOWN, checked).apply();
            RearPetActivity.setEcoFaceDownEnabled(checked);
            if (RearGuardService.isRunning) {
                Intent cfgIntent = new Intent(this, RearGuardService.class);
                cfgIntent.setAction(RearGuardService.ACTION_UPDATE_CONFIG);
                cfgIntent.putExtra(PREF_ECO_FACEDOWN, checked);
                cfgIntent.putExtra("url", currentUrl());
                startService(cfgIntent);
            }
            showToast(checked ? "已开启贴桌休眠省电" : "已关闭背面贴桌省电（背屏保持常亮）");
        });
        ecoRow.addView(ecoFaceDownSwitch);
        advancedBody.addView(ecoRow);

        advancedBody.addView(makeDivider());

        // 3. Regular Phone / Tablet Fullscreen Experience Mode
        android.widget.Switch auto = new android.widget.Switch(this);
        auto.setText("自动检查更新");
        auto.setTextColor(0xffdde7f4);
        auto.setMinHeight(dp(48));
        auto.setChecked(prefs.getBoolean("auto_check_update", true));
        auto.setOnCheckedChangeListener((v, enabled) ->
                prefs.edit().putBoolean("auto_check_update", enabled).apply());
        advancedBody.addView(auto);
        TextView updateHint = new TextView(this);
        updateHint.setText("打开应用时检查新版本");
        updateHint.setTextColor(0xff92a6bc);
        updateHint.setTextSize(12);
        advancedBody.addView(updateHint);
        advancedBody.addView(makeDivider());

        Button fullBtn = makeButton("全屏预览体验",
                Color.parseColor("#0F2D22"), Color.parseColor("#7CFFBE"), Color.parseColor("#35B87D"));
        fullBtn.setTextSize(13f);
        fullBtn.setOnClickListener(v -> {
            if (activeServerUrl.isEmpty()) {
                pcManualEditOpen = true;
                refreshPcUi();
                showToast(!rawDraftInput().isEmpty()
                        ? "请先点击「连接此地址」确认电脑地址"
                        : "请先连接同一 Wi-Fi 下的电脑或输入电脑地址");
                return;
            }
            saveDisplayIdPref();
            Intent intent = new Intent(this, FullscreenPetActivity.class);
            intent.putExtra("url", currentUrl());
            intent.putExtra("rear_mode", false);
            startActivity(intent);
        });
        advancedBody.addView(fullBtn);

        LinearLayout maintRow = new LinearLayout(this);
        maintRow.setOrientation(LinearLayout.HORIZONTAL);

        checkUpdateBtn = makeButton("检查更新",
                Color.parseColor("#162336"), Color.parseColor("#92EDFF"), Color.parseColor("#2A4C6E"));
        checkUpdateBtn.setTextSize(12.5f);
        LinearLayout.LayoutParams cuLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        cuLp.rightMargin = dp(8);
        checkUpdateBtn.setLayoutParams(cuLp);
        checkUpdateBtn.setOnClickListener(v -> checkForUpdate(true, true));
        maintRow.addView(checkUpdateBtn);

        reinstallShizukuBtn = makeButton("安装 / 重装 Shizuku",
                Color.parseColor("#1B2230"), Color.parseColor("#D5E3F0"), Color.parseColor("#2D3D54"));
        reinstallShizukuBtn.setTextSize(12.5f);
        reinstallShizukuBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f));
        reinstallShizukuBtn.setOnClickListener(v -> installOrDownloadShizuku());
        Button health = makeButton("权限体检", 0xff162336, 0xff92edff, 0xff2a4c6e);
        health.setOnClickListener(v -> {
            checkupExpanded = true;
            refreshStatusUi();
            checkupCard.post(() -> checkupCard.requestRectangleOnScreen(
                    new android.graphics.Rect(0, 0, checkupCard.getWidth(), dp(80)), false));
        });
        maintRow.addView(health, new LinearLayout.LayoutParams(0, -2, 1));
        advancedBody.addView(maintRow);

        advancedBody.addView(makeDivider());

        // 5. Nested Collapsible Diagnostics & Logs
        diagToggle = new TextView(this);
        diagToggle.setText("高级调试 ▾");
        diagToggle.setTextColor(Color.parseColor("#8299B0"));
        diagToggle.setTextSize(12.5f);
        diagToggle.setTypeface(Typeface.DEFAULT_BOLD);

        diagContentBox = new LinearLayout(this);
        diagContentBox.setOrientation(LinearLayout.VERTICAL);
        diagContentBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dcLp.topMargin = dp(10);
        diagContentBox.setLayoutParams(dcLp);

        LinearLayout diagBtnRow = new LinearLayout(this);
        diagBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dbrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dbrLp.bottomMargin = dp(8);
        diagBtnRow.setLayoutParams(dbrLp);

        Button copyLogBtn = makeButton("复制完整日志",
                Color.parseColor("#0D3B4C"), Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        copyLogBtn.setTextSize(12f);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        clLp.rightMargin = dp(6);
        copyLogBtn.setLayoutParams(clLp);
        copyLogBtn.setOnClickListener(v -> collectReport(false));
        diagBtnRow.addView(copyLogBtn);

        Button clearLogBtn = makeButton("清空日志",
                Color.parseColor("#1B1F2A"), Color.parseColor("#8FA3B8"), Color.parseColor("#2B3B52"));
        clearLogBtn.setTextSize(12f);
        clearLogBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.65f));
        clearLogBtn.setOnClickListener(v -> {
            DiagLog.clear();
            showToast("诊断日志已清空");
        });
        diagBtnRow.addView(clearLogBtn);
        diagContentBox.addView(diagBtnRow);
        diagContentBox.addView(reinstallShizukuBtn, new LinearLayout.LayoutParams(-1, -2));

        diagLogView = new TextView(this);
        diagLogView.setText(diagnosticSummary());
        diagLogView.setTextColor(Color.parseColor("#9BC0D9"));
        diagLogView.setTextSize(13f);
        diagLogView.setTypeface(Typeface.MONOSPACE);
        diagLogView.setTextIsSelectable(true);
        diagLogView.setBackground(roundedBg(Color.parseColor("#070A10"), Color.parseColor("#1E2C3E"), 10));
        diagLogView.setPadding(dp(10), dp(8), dp(10), dp(8));
        diagContentBox.addView(diagLogView);

        diagToggle.setOnClickListener(v -> {
            boolean show = diagContentBox.getVisibility() != View.VISIBLE;
            if (show) diagLogView.setText(diagnosticSummary());
            diagContentBox.setVisibility(show ? View.VISIBLE : View.GONE);
            diagToggle.setText(show ? "高级调试 ▴" : "高级调试 ▾");
        });

        advCard.addView(advancedBody);
        Button feedback = makeButton("反馈问题", 0xff10352f, 0xff8ff5d8, 0xff357a69);
        feedback.setOnClickListener(v -> collectReport(true));
        advCard.addView(makeDivider());
        advCard.addView(feedback);
        diagToggle.setGravity(android.view.Gravity.END);
        diagToggle.setPadding(0, dp(14), 0, dp(6));
        advCard.addView(diagToggle);
        advCard.addView(diagContentBox);
        return advCard;
    }

    // =========================================================================
    // Core Start / Stop / Pull-Back Actions & State Sync
    // =========================================================================

    private boolean isPetCurrentlyRunning() {
        return RearGuardService.isRunning || RearPetActivity.hasRearInstance();
    }

    private void handleStartRearPetClick() {
        if (stoppingInFlight || ShizukuBridge.isProjectionInFlight()) {
            return;
        }
        if (activeServerUrl.isEmpty()) {
            pcManualEditOpen = true;
            refreshPcUi();
            showToast(!rawDraftInput().isEmpty()
                    ? "请先点击「连接此地址」确认电脑连接后再开启"
                    : "请先连接同一 Wi-Fi 下的电脑或输入电脑端地址");
            return;
        }
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            showToast("请先完成第 1 步：一键安装并启动 Shizuku");
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isBinderAlive()) {
            showToast("请先打开 Shizuku 点击「启动」，确认正在运行后再开启");
            return;
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            showToast("请先点击「一键授权 Shizuku」并选择始终允许");
            return;
        }

        boolean autoKeep = prefs.getBoolean(PREF_AUTO_KEEP_REAR, true);
        if (autoKeep && !isNotificationPermissionGranted()
                && !prefs.getBoolean(PREF_NOTIF_EXPLAINED_START, false)) {
            showNotificationExplainDialog(
                    "开启常驻通知",
                    "允许通知后，可从通知栏恢复背屏显示。",
                    "允许通知并开启",
                    "直接投屏",
                    () -> {
                        prefs.edit()
                                .putBoolean(PREF_NOTIF_EXPLAINED_START, true)
                                .putBoolean(PREF_NOTIF_REQUESTED_ONCE, true)
                                .apply();
                        if (Build.VERSION.SDK_INT >= 33
                                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                                != PackageManager.PERMISSION_GRANTED) {
                            try {
                                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                                        REQ_NOTIF_FOR_LAUNCH);
                                return;
                            } catch (Throwable ignored) {}
                        }
                        showToast("开启通知后返回本页，再点一次「开启背屏桌宠」即可");
                        openNotificationSettings();
                    },
                    () -> {
                        prefs.edit().putBoolean(PREF_NOTIF_EXPLAINED_START, true).apply();
                        executeStartRearPet();
                    },
                    null
            );
            return;
        }
        executeStartRearPet();
    }

    private void executeStartRearPet() {
        if (stoppingInFlight || ShizukuBridge.isProjectionInFlight()) {
            return;
        }
        saveDisplayIdPref();
        ShizukuBridge.launchOnRearDisplay(this, currentUrl(), ShizukuBridge.detectRearDisplayId(this),
                false, RearGuardService.currentGuardGen(), null);
        refreshStatusUi();
    }

    private void handleStopRearPetClick() {
        if (stoppingInFlight) {
            return;
        }
        ShizukuBridge.cancelProjection();
        stoppingInFlight = true;
        refreshStatusUi();

        if (RearGuardService.isRunning) {
            toggleGuard(false, false);
        }
        ShizukuBridge.withdrawFromRearDisplay(this, (ok, detail) -> {
            stoppingInFlight = false;
            refreshStatusUi();
            showToast(detail);
        });
    }

    private void handleRepinRearPetClick() {
        if (stoppingInFlight || ShizukuBridge.isProjectionInFlight()) {
            return;
        }
        if (activeServerUrl.isEmpty()) {
            pcManualEditOpen = true;
            refreshPcUi();
            showToast(!rawDraftInput().isEmpty()
                    ? "请先点击「连接此地址」确认电脑连接"
                    : "请先连接同一 Wi-Fi 下的电脑");
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isBinderAlive() || !ShizukuBridge.isPermissionGranted()) {
            refreshStatusUi();
            showToast("Shizuku 未在运行或未授权，请先恢复 Shizuku");
            return;
        }

        saveDisplayIdPref();
        ShizukuBridge.launchOnRearDisplay(this, currentUrl(), ShizukuBridge.detectRearDisplayId(this),
                true, RearGuardService.currentGuardGen(), null);
        refreshStatusUi();
    }

    private void rollbackAutoKeepRear(String toastMsg) {
        pendingAutoKeepSwitchEnable = false;
        prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, false).apply();
        refreshStatusUi();
        if (toastMsg != null && !toastMsg.isEmpty()) {
            showToast(toastMsg);
        }
    }

    private void applyEnableAutoKeepRear() {
        pendingAutoKeepSwitchEnable = false;
        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            rollbackAutoKeepRear("请先完成 Shizuku 启动与授权后再开启自动常驻");
            return;
        }
        if (isPetCurrentlyRunning()) {
            if (!RearGuardService.isRunning) {
                boolean started = toggleGuard(true, false);
                if (!started) {
                    rollbackAutoKeepRear("系统暂时限制了后台常驻，未能开启，请稍后重试");
                    return;
                }
            }
            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, true).apply();
            refreshStatusUi();
            showToast("已开启锁屏自动常驻");
        } else {
            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, true).apply();
            refreshStatusUi();
            showToast("已开启锁屏自动常驻（下次开启桌宠时自动生效）");
        }
    }

    private void handleAutoKeepRearSwitchChanged(boolean checked) {
        if (!checked) {
            pendingAutoKeepSwitchEnable = false;
            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, false).apply();
            if (RearGuardService.isRunning) {
                toggleGuard(false, false);
                showToast("已关闭后台自动常驻（当前背屏画面保持单次显示）");
            } else {
                showToast("已设为单次投屏模式（开启桌宠时不启用后台常驻）");
            }
            refreshStatusUi();
            return;
        }

        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            rollbackAutoKeepRear("请先完成 Shizuku 启动与授权后再开启自动常驻");
            return;
        }

        if (!isNotificationPermissionGranted() && !prefs.getBoolean(PREF_NOTIF_EXPLAINED_START, false)) {
            pendingAutoKeepSwitchEnable = true;
            refreshStatusUi();
            showNotificationExplainDialog(
                    "开启常驻通知",
                    "允许通知后，可从通知栏恢复背屏显示。",
                    "去允许通知",
                    "暂不开启通知",
                    () -> {
                        prefs.edit()
                                .putBoolean(PREF_NOTIF_EXPLAINED_START, true)
                                .putBoolean(PREF_NOTIF_REQUESTED_ONCE, true)
                                .apply();
                        if (Build.VERSION.SDK_INT >= 33
                                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                                != PackageManager.PERMISSION_GRANTED) {
                            try {
                                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                                        REQ_NOTIF_FOR_GUARD_SWITCH);
                                return;
                            } catch (Throwable ignored) {}
                        }
                        rollbackAutoKeepRear("请在系统设置中开启通知后，返回重新打开自动常驻开关");
                        openNotificationSettings();
                    },
                    () -> {
                        prefs.edit().putBoolean(PREF_NOTIF_EXPLAINED_START, true).apply();
                        applyEnableAutoKeepRear();
                    },
                    () -> rollbackAutoKeepRear("已取消开启锁屏自动常驻")
            );
            return;
        }

        applyEnableAutoKeepRear();
    }

    private boolean toggleGuard(boolean enable, boolean toastOnResult) {
        saveDisplayIdPref();
        Intent svc = new Intent(this, RearGuardService.class);
        if (enable) {
            if (!ShizukuBridge.isBinderAlive()) {
                ShizukuBridge.requestBinderFromManager(this);
            }
            if (!ShizukuBridge.isPermissionGranted()) {
                if (toastOnResult) showToast("请先完成 Shizuku 授权再开启自动常驻");
                refreshStatusUi();
                return false;
            }
            svc.setAction(RearGuardService.ACTION_START);
            svc.putExtra("url", currentUrl());
            svc.putExtra("display_id", ShizukuBridge.detectRearDisplayId(this));
            svc.putExtra(PREF_ECO_FACEDOWN, prefs.getBoolean(PREF_ECO_FACEDOWN, true));
            try {
                ComponentName started = startForegroundService(svc);
                if (started == null) {
                    DiagLog.log("Guard", "启动后台常驻返回空 ComponentName");
                    if (toastOnResult) showToast("系统未能启动后台常驻服务，请稍后重试");
                    refreshStatusUi();
                    return false;
                }
                if (toastOnResult) showToast("已开启锁屏自动常驻");
                return true;
            } catch (IllegalStateException | SecurityException e) {
                DiagLog.log("Guard", "启动后台常驻失败 " + e);
                if (toastOnResult) showToast("系统暂时限制了后台常驻，请重试一次");
                return false;
            }
        } else {
            ShizukuBridge.cancelProjection();
            svc.setAction(RearGuardService.ACTION_STOP);
            try {
                startService(svc);
            } catch (Throwable ignored) {}
            if (toastOnResult) showToast("已关闭锁屏自动常驻");
            return true;
        }
    }

    // =========================================================================
    // Anti-Drop Checkup & Safe External Settings Navigation
    // =========================================================================

    private boolean isNotificationPermissionGranted() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && !nm.areNotificationsEnabled()) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 33) {
                return checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        == PackageManager.PERMISSION_GRANTED;
            }
            return true;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isBatteryUnrestricted() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void showNotificationExplainDialog(String title, String message,
                                               String positiveText, String negativeText,
                                               Runnable onPositive, Runnable onNegative,
                                               Runnable onCancel) {
        if (isFinishing() || isDestroyed()) return;
        final boolean[] handled = {false};
        try {
            new DarkDialog(this)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton(positiveText, (d, w) -> {
                        handled[0] = true;
                        if (onPositive != null) onPositive.run();
                    })
                    .setNegativeButton(negativeText, (d, w) -> {
                        handled[0] = true;
                        if (onNegative != null) onNegative.run();
                    })
                    .setOnCancelListener(d -> {
                        if (!handled[0]) {
                            handled[0] = true;
                            if (onCancel != null) onCancel.run();
                        }
                    })
                    .setOnDismissListener(d -> {
                        if (!handled[0]) {
                            handled[0] = true;
                            if (onCancel != null) onCancel.run();
                        }
                    })
                    .show();
        } catch (Throwable t) {
            if (!handled[0]) {
                handled[0] = true;
                if (onCancel != null) onCancel.run();
                else if (onNegative != null) onNegative.run();
            }
        }
    }

    private boolean tryStartExternalIntent(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            DiagLog.log("Settings", "设置跳转降级(" + intent.getAction() + "): " + e.getClass().getSimpleName());
            return false;
        }
    }

    private void openAppDetailsSettings() {
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null));
        if (tryStartExternalIntent(details)) return;
        if (tryStartExternalIntent(new Intent(Settings.ACTION_SETTINGS))) return;
        showToast("无法自动打开系统设置，请手动前往手机「设置 → 应用设置」");
    }

    private void openDeveloperSettings() {
        showToast("请开启「USB 调试」「无线调试」和「USB 调试（安全设置）」", true);
        if (tryStartExternalIntent(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))) return;
        if (tryStartExternalIntent(new Intent(Settings.ACTION_SETTINGS))) return;
        openAppDetailsSettings();
    }

    private void handleCheckupShizukuClick() {
        if (ShizukuBridge.isPermissionGranted()) {
            showToast("Shizuku 已运行并授权正常");
            return;
        }
        handleShizukuAction();
    }

    private void handleCheckupNotificationClick() {
        if (isNotificationPermissionGranted()) {
            openNotificationSettings();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED
                && (!prefs.getBoolean(PREF_NOTIF_REQUESTED_ONCE, false)
                || shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS"))) {
            showNotificationExplainDialog(
                    "开启常驻通知",
                    "允许通知后，可从通知栏恢复背屏显示。",
                    "允许通知",
                    "取消",
                    () -> {
                        prefs.edit().putBoolean(PREF_NOTIF_REQUESTED_ONCE, true).apply();
                        try {
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                                    REQ_NOTIF_FOR_CHECKUP);
                        } catch (Throwable t) {
                            openNotificationSettings();
                        }
                    },
                    null,
                    null
            );
            return;
        }
        showToast("请打开「允许通知」，方便后台常驻与通知栏一键拉回");
        openNotificationSettings();
    }

    private void openNotificationSettings() {
        Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        intent.putExtra("app_package", getPackageName());
        intent.putExtra("app_uid", getApplicationInfo().uid);
        if (tryStartExternalIntent(intent)) return;
        openAppDetailsSettings();
    }

    private void openBatterySaverSettings() {
        showToast("在省电策略里选「无限制」，顺手把 Shizuku 也设为无限制", true);
        Intent miuiPower = new Intent();
        miuiPower.setComponent(new ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"));
        miuiPower.putExtra("package_name", getPackageName());
        miuiPower.putExtra("package_label", getString(R.string.app_name));
        if (tryStartExternalIntent(miuiPower)) return;

        if (tryStartExternalIntent(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return;
        openAppDetailsSettings();
    }

    private void openMiuiAutoStartSettings() {
        prefs.edit().putBoolean(PREF_MIUI_PERM_CHECKED, true).apply();
        refreshStatusUi();
        showToast("请在列表中找到「背屏 AI 桌宠」并开启自启动", true);

        Intent autoStart = new Intent("miui.intent.action.OP_AUTO_START");
        autoStart.addCategory(Intent.CATEGORY_DEFAULT);
        autoStart.putExtra("extra_pkgname", getPackageName());
        if (tryStartExternalIntent(autoStart)) return;

        Intent autoStartActivity = new Intent();
        autoStartActivity.setComponent(new ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"));
        if (tryStartExternalIntent(autoStartActivity)) return;

        openMiuiBackgroundPermSettings();
    }

    private void openMiuiBackgroundPermSettings() {
        prefs.edit().putBoolean(PREF_MIUI_PERM_CHECKED, true).apply();
        refreshStatusUi();
        showToast("请开启「自启动」与「后台弹出界面」权限", true);

        Intent permSpecific = new Intent("miui.intent.action.APP_PERM_EDITOR");
        permSpecific.setClassName("com.miui.securitycenter",
                "com.miui.permcenter.permissions.PermissionsEditorActivity");
        permSpecific.putExtra("extra_pkgname", getPackageName());
        if (tryStartExternalIntent(permSpecific)) return;

        Intent permGeneric = new Intent("miui.intent.action.APP_PERM_EDITOR");
        permGeneric.putExtra("extra_pkgname", getPackageName());
        if (tryStartExternalIntent(permGeneric)) return;

        Intent autoStart = new Intent("miui.intent.action.OP_AUTO_START");
        autoStart.addCategory(Intent.CATEGORY_DEFAULT);
        if (tryStartExternalIntent(autoStart)) return;

        openAppDetailsSettings();
    }

    // =========================================================================
    // UI State Refresh (Wizard <-> Dashboard + Checkup + Main Control)
    // =========================================================================

    private void refreshStatusUi() {
        boolean installed = ShizukuBridge.isShizukuInstalled(this);
        boolean running = installed && ShizukuBridge.isBinderAlive();
        boolean granted = running && ShizukuBridge.isPermissionGranted();
        boolean notifOk = isNotificationPermissionGranted();
        boolean batteryOk = isBatteryUnrestricted();
        boolean miuiChecked = prefs.getBoolean(PREF_MIUI_PERM_CHECKED, false);
        boolean allDetectableGreen = granted && notifOk && batteryOk;

        boolean petRunning = isPetCurrentlyRunning();
        if (petRunning && !prefs.getBoolean(PREF_ONBOARDING_DONE, false)) {
            prefs.edit().putBoolean(PREF_ONBOARDING_DONE, true).apply();
        }
        boolean onboardingDone = prefs.getBoolean(PREF_ONBOARDING_DONE, false);
        boolean showWizard = !granted || !onboardingDone;

        // Top Mode A (Wizard) vs Mode B (Compact Ready Capsule)
        if (showWizard) {
            readyCapsuleRow.setVisibility(View.GONE);
            wizardCard.setVisibility(View.VISIBLE);
            wizardFoldBtn.setVisibility(granted ? View.VISIBLE : View.GONE);
            renderWizardSteps(installed, running, granted, allDetectableGreen);
        } else {
            wizardCard.setVisibility(View.GONE);
            readyCapsuleRow.setVisibility(View.VISIBLE);
            if (allDetectableGreen) {
                readyCapsuleRow.setBackground(roundedBg(
                        Color.parseColor("#0D211B"), Color.parseColor("#256B50"), 14));
                readyCapsuleTitle.setText("● 背屏已就绪");
                readyCapsuleTitle.setTextColor(Color.parseColor("#7CFFBE"));
            } else {
                readyCapsuleRow.setBackground(roundedBg(
                        Color.parseColor("#181C14"), Color.parseColor("#6B5B24"), 14));
                readyCapsuleTitle.setText("● 背屏已就绪 · 权限待检查");
                readyCapsuleTitle.setTextColor(Color.parseColor("#FFE08A"));
            }
            readyCapsuleRight.setText(checkupExpanded ? "收起 ▴" : "查看 ▾");
        }

        // 4-item Anti-Drop Checkup Panel
        checkupCard.setVisibility(checkupExpanded ? View.VISIBLE : View.GONE);
        renderCheckupItems(installed, running, granted, notifOk, batteryOk, miuiChecked);

        // PC Connection Section
        refreshPcUi();

        // Core Main Control Card (hidden only when Wizard Step 3 is already acting as the initial start CTA)
        boolean hideMainBecauseWizardHasStart = showWizard && !petRunning;
        mainControlCard.setVisibility(hideMainBecauseWizardHasStart ? View.GONE : View.VISIBLE);
        renderMainControlCard(petRunning, granted);

        // Sync Advanced Settings switches & Shizuku reinstall button state
        syncingSwitches = true;
        if (autoKeepRearSwitch != null) {
            boolean switchState = pendingAutoKeepSwitchEnable
                    || (petRunning
                    ? RearGuardService.isRunning
                    : prefs.getBoolean(PREF_AUTO_KEEP_REAR, true));
            autoKeepRearSwitch.setChecked(switchState);
        }
        if (ecoFaceDownSwitch != null) {
            ecoFaceDownSwitch.setChecked(prefs.getBoolean(PREF_ECO_FACEDOWN, true));
        }
        syncingSwitches = false;

        boolean shzBusy = shizukuInstallingInFlight || AppUpdater.isInstalling(SHIZUKU_PKG);
        if (reinstallShizukuBtn != null) {
            reinstallShizukuBtn.setEnabled(!shzBusy);
            reinstallShizukuBtn.setText(shzBusy && !shizukuInstallStatusText.isEmpty()
                    ? shizukuInstallStatusText
                    : (installed ? "重装内置 Shizuku" : "一键安装 Shizuku"));
        }
    }

    private void renderWizardSteps(boolean installed, boolean running, boolean granted, boolean allGreen) {
        // Step 1
        if (running) {
            step1Box.setBackground(roundedBg(Color.parseColor("#0B1B17"), Color.parseColor("#1E523E"), 12));
            step1Title.setText("✓ 第 1 步 · Shizuku 已安装并正在运行");
            step1Title.setTextColor(Color.parseColor("#38F59A"));
            step1Body.setVisibility(View.GONE);
        } else {
            step1Box.setBackground(roundedBg(Color.parseColor("#141F30"), Color.parseColor("#34E8FF"), 12));
            step1Title.setTextColor(Color.parseColor("#EAF6FF"));
            step1Body.setVisibility(View.VISIBLE);
            if (!installed) {
                boolean shzBusy = shizukuInstallingInFlight || AppUpdater.isInstalling(SHIZUKU_PKG);
                step1Title.setText("● 第 1 步 · 安装并启动 Shizuku");
                step1Desc.setText("妙享背屏投屏需要免 Root 助手 Shizuku，点击下方一键安装。");
                step1InstallBtn.setVisibility(View.VISIBLE);
                step1RunBtnRow.setVisibility(View.GONE);
                step1InstallBtn.setEnabled(!shzBusy);
                step1InstallBtn.setText(shzBusy && !shizukuInstallStatusText.isEmpty()
                        ? shizukuInstallStatusText
                        : "一键安装 Shizuku");
            } else {
                step1Title.setText("● 第 1 步 · 启动 Shizuku 服务");
                step1Desc.setText("Shizuku 已安装，请打开它完成无线调试配对并点击「启动」。");
                step1InstallBtn.setVisibility(View.GONE);
                step1RunBtnRow.setVisibility(View.VISIBLE);
            }
        }

        // Step 2
        if (!running) {
            step2Box.setBackground(roundedBg(Color.parseColor("#0D121B"), Color.parseColor("#1A2434"), 12));
            step2Title.setText("○ 第 2 步 · 授权 Shizuku");
            step2Title.setTextColor(Color.parseColor("#6D8299"));
            step2Body.setVisibility(View.GONE);
        } else if (!granted) {
            step2Box.setBackground(roundedBg(Color.parseColor("#141F30"), Color.parseColor("#34E8FF"), 12));
            step2Title.setText("● 第 2 步 · 授权 Shizuku");
            step2Title.setTextColor(Color.parseColor("#EAF6FF"));
            step2Body.setVisibility(View.VISIBLE);
            step2Desc.setText("请点击下方按钮并在弹窗中选择「始终允许」。");
            step2AuthBtn.setVisibility(View.VISIBLE);
            step2OpenShizukuBtn.setVisibility(View.VISIBLE);
            step2CheckupBtn.setVisibility(View.GONE);
        } else {
            step2Box.setBackground(roundedBg(Color.parseColor("#0B1B17"), Color.parseColor("#1E523E"), 12));
            step2Title.setText("✓ 第 2 步 · Shizuku 已授权");
            step2Title.setTextColor(Color.parseColor("#38F59A"));
            step2Body.setVisibility(View.VISIBLE);
            step2AuthBtn.setVisibility(View.GONE);
            step2OpenShizukuBtn.setVisibility(View.GONE);
            step2CheckupBtn.setVisibility(View.VISIBLE);
            step2Desc.setText(allGreen
                    ? "防掉线核心权限已就绪，也可以随时展开复查。"
                    : "建议顺手检查省电策略与小米自启动，锁屏后台更稳不掉线。");
            step2CheckupBtn.setText(checkupExpanded ? "收起权限体检 ▴" : "权限体检 ▾");
        }

        // Step 3
        if (!granted) {
            step3Box.setBackground(roundedBg(Color.parseColor("#0D121B"), Color.parseColor("#1A2434"), 12));
            step3Title.setText("○ 第 3 步 · 开启背屏桌宠");
            step3Title.setTextColor(Color.parseColor("#6D8299"));
            step3Body.setVisibility(View.GONE);
        } else {
            step3Box.setBackground(roundedBg(Color.parseColor("#0F2433"), Color.parseColor("#34E8FF"), 12));
            step3Title.setText("● 第 3 步 · 开启背屏桌宠");
            step3Title.setTextColor(Color.parseColor("#8CF6FF"));
            step3Body.setVisibility(View.VISIBLE);
            boolean busy = ShizukuBridge.isProjectionInFlight();
            step3StartBtn.setEnabled(!busy);
            step3StartBtn.setAlpha(busy ? 0.65f : 1f);
            step3StartBtn.setText(busy ? "正在连接背屏…" : "开启背屏桌宠");
        }
    }

    private void renderCheckupItems(boolean installed, boolean running, boolean granted,
                                    boolean notifOk, boolean batteryOk, boolean miuiChecked) {
        // 1. Shizuku
        if (granted) {
            checkupShizukuDot.setText("●");
            checkupShizukuDot.setTextColor(Color.parseColor("#38F59A"));
            checkupShizukuSub.setText("Shizuku 正在运行且已授权");
            checkupShizukuBadge.setText("已就绪");
            checkupShizukuBadge.setTextColor(Color.parseColor("#38F59A"));
        } else {
            checkupShizukuDot.setText("●");
            checkupShizukuDot.setTextColor(Color.parseColor("#FF6B81"));
            if (!installed) {
                checkupShizukuSub.setText("尚未安装 Shizuku，点击一键安装");
                checkupShizukuBadge.setText("去安装 ▸");
            } else if (!running) {
                checkupShizukuSub.setText("Shizuku 未在运行，点击打开并启动");
                checkupShizukuBadge.setText("去启动 ▸");
            } else {
                checkupShizukuSub.setText("Shizuku 已运行，点击完成授权");
                checkupShizukuBadge.setText("去授权 ▸");
            }
            checkupShizukuBadge.setTextColor(Color.parseColor("#FF8C9A"));
        }

        // 2. Notification
        if (notifOk) {
            checkupNotifDot.setText("●");
            checkupNotifDot.setTextColor(Color.parseColor("#38F59A"));
            checkupNotifSub.setText("支持后台常驻与通知栏一键拉回背屏");
            checkupNotifBadge.setText("已开启");
            checkupNotifBadge.setTextColor(Color.parseColor("#38F59A"));
        } else {
            checkupNotifDot.setText("●");
            checkupNotifDot.setTextColor(Color.parseColor("#FF6B81"));
            checkupNotifSub.setText("未开启通知，后台常驻可能被系统清理");
            checkupNotifBadge.setText("去开启 ▸");
            checkupNotifBadge.setTextColor(Color.parseColor("#FF8C9A"));
        }

        // 3. Battery Unrestricted
        if (batteryOk) {
            checkupBatteryDot.setText("●");
            checkupBatteryDot.setTextColor(Color.parseColor("#38F59A"));
            checkupBatterySub.setText("已设为无限制（建议将 Shizuku 也设为无限制）");
            checkupBatteryBadge.setText("已就绪");
            checkupBatteryBadge.setTextColor(Color.parseColor("#38F59A"));
        } else {
            checkupBatteryDot.setText("●");
            checkupBatteryDot.setTextColor(Color.parseColor("#FF6B81"));
            checkupBatterySub.setText("建议改为「无限制」，顺手把 Shizuku 也设为无限制");
            checkupBatteryBadge.setText("去设置 ▸");
            checkupBatteryBadge.setTextColor(Color.parseColor("#FF8C9A"));
        }

        // 4. Xiaomi Auto-start & Background Pop-up Shortcut
        if (miuiChecked) {
            checkupMiuiDot.setText("●");
            checkupMiuiDot.setTextColor(Color.parseColor("#38F59A"));
            checkupMiuiSub.setText("已打开过快捷设置 · 可随时复查「自启动」与「后台弹出界面」");
        } else {
            checkupMiuiDot.setText("●");
            checkupMiuiDot.setTextColor(Color.parseColor("#FFB830"));
            checkupMiuiSub.setText("建议开启「自启动」与「后台弹出界面」，切换背屏更顺畅");
        }
    }

    private void renderMainControlCard(boolean petRunning, boolean shizukuGranted) {
        boolean busy = stoppingInFlight || ShizukuBridge.isProjectionInFlight();

        if (!petRunning) {
            mainStatusDot.setTextColor(shizukuGranted
                    ? Color.parseColor("#34E8FF") : Color.parseColor("#FFB830"));
            mainStatusTitle.setText(ShizukuBridge.isProjectionInFlight() ? "正在连接背屏…" : "背屏桌宠未开启");
            boolean autoKeep = prefs.getBoolean(PREF_AUTO_KEEP_REAR, true);
            mainStatusSub.setText(autoKeep
                    ? "开启后，锁屏时也会保持显示。"
                    : "本次仅显示到背屏被切走。");

            mainPrimaryBtn.setBackground(roundedBg(
                    Color.parseColor("#0E4256"), Color.parseColor("#34E8FF"), 14));
            mainPrimaryBtn.setTextColor(Color.parseColor("#8CF6FF"));
            mainPrimaryBtn.setText(ShizukuBridge.isProjectionInFlight()
                    ? "正在连接背屏…" : "开启背屏桌宠");
            mainPrimaryBtn.setEnabled(!busy);
            mainPrimaryBtn.setAlpha(busy ? 0.65f : 1f);

            mainRepinBtn.setVisibility(View.GONE);
        } else {
            boolean hasRearView = RearPetActivity.hasRearInstance();
            boolean guardActive = RearGuardService.isRunning;
            boolean guardPaused = RearGuardService.isGuardPaused();
            boolean unsafeLanding = RearGuardService.isUnsafeLanding();

            if (stoppingInFlight) {
                mainStatusDot.setTextColor(Color.parseColor("#FFB830"));
                mainStatusTitle.setText("正在停止背屏桌宠…");
                mainStatusSub.setText("正在关闭常驻服务并从背屏撤回画面，请稍候。");
            } else if (ShizukuBridge.isRepinning()) {
                mainStatusDot.setTextColor(Color.parseColor("#34E8FF"));
                mainStatusTitle.setText("正在拉回背屏…");
                mainStatusSub.setText("正在恢复妙享背屏画面，请稍候。");
            } else if (hasRearView && guardActive && !guardPaused) {
                mainStatusDot.setTextColor(Color.parseColor("#38F59A"));
                mainStatusTitle.setText("背屏桌宠运行中");
                mainStatusSub.setText("锁屏后会自动恢复显示。");
            } else if (hasRearView && !guardActive) {
                mainStatusDot.setTextColor(Color.parseColor("#38F59A"));
                mainStatusTitle.setText("背屏桌宠运行中（单次投屏）");
                mainStatusSub.setText("本次仅显示到背屏被切走。");
            } else if (!shizukuGranted) {
                mainStatusDot.setTextColor(Color.parseColor("#FFB830"));
                mainStatusTitle.setText("背屏画面暂未显示");
                mainStatusSub.setText("请先启动并授权 Shizuku。");
            } else if (unsafeLanding) {
                mainStatusDot.setTextColor(Color.parseColor("#FFB830"));
                mainStatusTitle.setText("背屏桌宠已暂停显示");
                mainStatusSub.setText("显示位置异常，点「一键恢复」重试。");
            } else {
                mainStatusDot.setTextColor(Color.parseColor("#FFB830"));
                mainStatusTitle.setText("背屏桌宠已暂停显示");
                mainStatusSub.setText("点「一键恢复」重新显示。");
            }

            mainPrimaryBtn.setBackground(roundedBg(
                    Color.parseColor("#2B1520"), Color.parseColor("#C94A6A"), 14));
            mainPrimaryBtn.setTextColor(Color.parseColor("#FFA6BA"));
            mainPrimaryBtn.setText(stoppingInFlight ? "正在停止背屏桌宠…" : "停止背屏桌宠");
            mainPrimaryBtn.setEnabled(!busy);

            boolean emphasizeRepin = !hasRearView || guardPaused || unsafeLanding;
            mainPrimaryBtn.setAlpha(emphasizeRepin || busy ? 0.65f : 1f);
            mainRepinBtn.setBackground(roundedBg(0xff55e6c5, 0xff55e6c5, 12));
            mainRepinBtn.setTextColor(0xff09211d);
            mainRepinBtn.setVisibility(emphasizeRepin ? View.VISIBLE : View.GONE);
            mainRepinBtn.setText(ShizukuBridge.isRepinning() ? "正在拉回背屏…" : "一键恢复");
            mainRepinBtn.setEnabled(!busy);
            mainRepinBtn.setAlpha(busy ? 0.65f : 1f);
        }
    }

    // =========================================================================
    // PC Auto-Discovery & Reachability Capsule
    // =========================================================================

    private String rawDraftInput() {
        return urlInput != null ? urlInput.getText().toString().trim() : "";
    }

    private String normalizeServerUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        return s;
    }

    private void setUrlInputProgrammatically(String text) {
        updatingUrlInputProgrammatically = true;
        try {
            if (urlInput != null) {
                String safe = text == null ? "" : text;
                urlInput.setText(safe);
                urlInput.setSelection(urlInput.getText().length());
            }
            urlDraftDirty = false;
        } finally {
            updatingUrlInputProgrammatically = false;
        }
    }

    private String currentUrl() {
        return activeServerUrl.isEmpty() ? "http://127.0.0.1:8765/" : activeServerUrl;
    }

    private String formatShortHost(String urlStr) {
        if (urlStr == null || urlStr.trim().isEmpty()) return "";
        String u = urlStr.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        try {
            URI uri = new URI(u);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host != null && !host.isEmpty()) {
                return port > 0 ? (host + ":" + port) : host;
            }
        } catch (Throwable ignored) {}
        return u.replaceFirst("^https?://", "").replaceAll("/+$", "");
    }

    private void saveDisplayIdPref() {
        prefs.edit()
                .putInt("display_id", ShizukuBridge.detectRearDisplayId(this))
                .apply();
    }

    private LinearLayout addresses;

    private boolean validAddress(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            return ("http".equals(u.getScheme()) || "https".equals(u.getScheme()))
                    && u.getHost() != null && u.getUserInfo() == null
                    && u.getPort() != 0 && u.getPort() <= 65535;
        } catch (Exception e) { return false; }
    }

    private void renderAddresses(String latest) {
        if (addresses == null) return;
        addresses.removeAllViews();
        org.json.JSONArray history;
        try { history = new org.json.JSONArray(prefs.getString("recent_urls", "[]")); }
        catch (org.json.JSONException e) { history = new org.json.JSONArray(); }
        org.json.JSONArray next = new org.json.JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = -1; i < history.length() && next.length() < 3; i++) {
            String url = i < 0 ? latest : history.optString(i);
            if (!validAddress(url) || !seen.add(normalizeUrlForCompare(url))) continue;
            next.put(url);
            Button chip = makeButton(formatShortHost(url), 0xff152530, 0xff90eddc, 0xff2a5056);
            chip.setTextSize(12);
            chip.setAllCaps(false);
            chip.setOnClickListener(v -> {
                setUrlInputProgrammatically(url);
                handleManualUrlSave();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(6);
            addresses.addView(chip, lp);
        }
        prefs.edit().putString("recent_urls", next.toString()).apply();
    }

    private void commitActiveServerUrl(String newUrl, boolean syncInputBox) {
        String norm = normalizeServerUrl(newUrl);
        activeServerUrl = norm;
        renderAddresses(norm);
        urlDraftEditGen++;
        pcDiscoverySeq++;
        pcProbeSeq++;
        DiagLog.setServerUrl(norm);
        prefs.edit()
                .putString("url", norm)
                .putInt("display_id", ShizukuBridge.detectRearDisplayId(this))
                .apply();
        if (syncInputBox) {
            setUrlInputProgrammatically(norm);
        } else {
            String draftNorm = normalizeUrlForCompare(rawDraftInput());
            urlDraftDirty = !draftNorm.equals(normalizeUrlForCompare(norm));
        }
        if (RearGuardService.isRunning && !norm.isEmpty()) {
            try {
                Intent cfgIntent = new Intent(this, RearGuardService.class);
                cfgIntent.setAction(RearGuardService.ACTION_UPDATE_CONFIG);
                cfgIntent.putExtra("url", norm);
                cfgIntent.putExtra(PREF_ECO_FACEDOWN, prefs.getBoolean(PREF_ECO_FACEDOWN, true));
                startService(cfgIntent);
            } catch (Throwable ignored) {}
        }
    }

    private void handleManualUrlSave() {
        String rawDraft = rawDraftInput();
        if (rawDraft.isEmpty()) {
            showToast("请输入电脑端显示的局域网地址");
            return;
        }
        String normalized = normalizeServerUrl(rawDraft);
        if (!validAddress(normalized)) {
            showToast("请检查电脑地址和端口");
            return;
        }
        commitActiveServerUrl(normalized, true);
        if (urlInput != null) {
            urlInput.clearFocus();
        }
        pcVerifiedConnected = false;
        pcConnectedDisplay = "";
        pcSearching = true;
        refreshPcUi();
        probeCurrentPcAsync(normalized, true);
    }

    private void startDiscovery(boolean userInitiated) {
        final int discoverySeq = ++pcDiscoverySeq;
        final int editGenAtStart = urlDraftEditGen;
        pcSearching = true;
        refreshPcUi();
        if (!activeServerUrl.isEmpty()) {
            probeCurrentPcAsync(activeServerUrl, false);
        }

        LanDiscovery.discoverAsync(hosts -> {
            if (isDestroyed() || isFinishing() || discoverySeq != pcDiscoverySeq) return;
            lastHosts = hosts;
            pcSearching = false;

            boolean editorFocused = pcEditorCard != null
                    && pcEditorCard.getVisibility() == View.VISIBLE
                    && urlInput != null && urlInput.hasFocus();
            boolean userEditing = (urlDraftEditGen != editGenAtStart)
                    || urlDraftDirty
                    || pcManualEditOpen
                    || editorFocused;

            LanDiscovery.DiscoveredHost matched = findMatchingHost(hosts, activeServerUrl);
            if (matched != null) {
                pcVerifiedConnected = true;
                pcConnectedDisplay = formatDiscoveredLabel(matched);
                if (urlDraftDirty || editorFocused) {
                    pcManualEditOpen = true;
                } else if (!userInitiated && !userEditing) {
                    pcManualEditOpen = false;
                }
            } else if (hosts != null && hosts.size() == 1
                    && (activeServerUrl.isEmpty() || !pcVerifiedConnected)
                    && !userEditing) {
                LanDiscovery.DiscoveredHost only = hosts.get(0);
                commitActiveServerUrl(only.url, true);
                pcVerifiedConnected = true;
                pcConnectedDisplay = formatDiscoveredLabel(only);
                pcManualEditOpen = false;
                checkForUpdate(false, true);
            }
            renderDiscoveredHosts();
            refreshPcUi();
            if (userInitiated) {
                if (hosts != null && !hosts.isEmpty()) {
                    showToast("已搜到 " + hosts.size() + " 台局域网电脑");
                } else if (!pcVerifiedConnected) {
                    showToast("未搜到电脑，请确认同连一个 Wi-Fi 且电脑端已启动");
                }
            }
        });
    }

    private LanDiscovery.DiscoveredHost findMatchingHost(List<LanDiscovery.DiscoveredHost> hosts, String urlStr) {
        if (hosts == null || urlStr == null || urlStr.trim().isEmpty()) return null;
        String norm = normalizeUrlForCompare(urlStr);
        for (LanDiscovery.DiscoveredHost h : hosts) {
            if (norm.equals(normalizeUrlForCompare(h.url))) {
                return h;
            }
        }
        return null;
    }

    private String normalizeUrlForCompare(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.toLowerCase();
    }

    private String formatDiscoveredLabel(LanDiscovery.DiscoveredHost h) {
        if (h.host != null && !h.host.isEmpty() && !h.host.equals(h.ip)) {
            return h.host + " (" + h.ip + ":" + h.port + ")";
        }
        return h.ip + ":" + h.port;
    }

    private void probeCurrentPcAsync(String targetUrl, boolean manualSave) {
        String normalized = normalizeServerUrl(targetUrl);
        if (normalized.isEmpty()) return;
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        final String base = normalized;
        final int seq = ++pcProbeSeq;

        new Thread(() -> {
            boolean ok = false;
            String label = formatShortHost(base);
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(base + "/api/info").openConnection();
                conn.setConnectTimeout(1800);
                conn.setReadTimeout(2000);
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 200) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (InputStream in = conn.getInputStream()) {
                        byte[] buf = new byte[2048];
                        int n;
                        while ((n = in.read(buf)) != -1 && bos.size() < 32768) {
                            bos.write(buf, 0, n);
                        }
                    }
                    JSONObject json = new JSONObject(bos.toString(StandardCharsets.UTF_8.name()));
                    String host = json.optString("hostname", "").trim();
                    String shortAddr = formatShortHost(base);
                    label = (!host.isEmpty() && !host.equals(shortAddr))
                            ? (host + " · " + shortAddr) : shortAddr;
                    ok = true;
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }

            final boolean finalOk = ok;
            final String finalLabel = label;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || seq != pcProbeSeq) return;
                if (!normalizeUrlForCompare(base).equals(normalizeUrlForCompare(activeServerUrl))) {
                    return;
                }
                pcSearching = false;
                if (finalOk) {
                    pcVerifiedConnected = true;
                    pcConnectedDisplay = finalLabel;
                    boolean editorFocused = !manualSave
                            && pcEditorCard != null
                            && pcEditorCard.getVisibility() == View.VISIBLE
                            && urlInput != null && urlInput.hasFocus();
                    if (urlDraftDirty || editorFocused) {
                        pcManualEditOpen = true;
                    } else if (manualSave || !pcManualEditOpen) {
                        pcManualEditOpen = false;
                    }
                    checkForUpdate(false, true);
                    if (manualSave) {
                        showToast("已连接电脑：" + finalLabel);
                    }
                } else if (manualSave) {
                    pcVerifiedConnected = false;
                    pcConnectedDisplay = "";
                    pcManualEditOpen = true;
                    showToast("已保存地址 " + finalLabel + "，但暂未连上电脑服务，请确认电脑端已启动后重试", true);
                } else {
                    LanDiscovery.DiscoveredHost matched = findMatchingHost(lastHosts, base);
                    if (matched == null) {
                        pcVerifiedConnected = false;
                        pcConnectedDisplay = "";
                    }
                }
                refreshPcUi();
            });
        }, "pc-probe").start();
    }

    private void refreshPcUi() {
        if (pcConnectedCapsule == null || pcEditorCard == null) return;
        boolean editorFocused = pcEditorCard.getVisibility() == View.VISIBLE
                && urlInput != null && urlInput.hasFocus();
        boolean showCompactCapsule = !pcManualEditOpen
                && !urlDraftDirty
                && !editorFocused;
        pcConnectedCapsule.setVisibility(showCompactCapsule ? View.VISIBLE : View.GONE);
        pcEditorCard.setVisibility(showCompactCapsule ? View.GONE : View.VISIBLE);

        if (showCompactCapsule) {
            String disp = pcConnectedDisplay.isEmpty() ? formatShortHost(activeServerUrl) : pcConnectedDisplay;
            pcConnectedText.setText(pcVerifiedConnected ? "● 已连接电脑 · " + disp : pcSearching ? "正在搜索电脑…" : "● 电脑未连接");
            return;
        }

        pcEditorHeaderAction.setVisibility(View.VISIBLE);
        if (pcSearching) {
            pcStatusHint.setText("正在连接并检测同一 Wi-Fi 下的电脑服务…");
            pcStatusHint.setTextColor(Color.parseColor("#7ADDF5"));
        } else if (pcVerifiedConnected) {
            pcStatusHint.setText("当前已连接：" + pcConnectedDisplay);
            pcStatusHint.setTextColor(Color.parseColor("#7CFFBE"));
        } else if (!activeServerUrl.isEmpty()) {
            pcStatusHint.setText("已保存地址 " + formatShortHost(activeServerUrl)
                    + "，请检查电脑服务和 Wi-Fi。");
            pcStatusHint.setTextColor(Color.parseColor("#FFB866"));
        } else {
            pcStatusHint.setText("请与电脑连接同一 Wi-Fi，或输入电脑地址。");
            pcStatusHint.setTextColor(Color.parseColor("#FFB866"));
        }
        renderDiscoveredHosts();
    }

    private void renderDiscoveredHosts() {
        if (discoveredBox == null) return;
        discoveredBox.removeAllViews();
        if (lastHosts == null || lastHosts.isEmpty()) {
            return;
        }
        String activeNorm = normalizeUrlForCompare(activeServerUrl);
        for (LanDiscovery.DiscoveredHost h : lastHosts) {
            boolean selected = activeNorm.equals(normalizeUrlForCompare(h.url)) && pcVerifiedConnected;
            String label = selected
                    ? ("✓ 当前连接：" + formatDiscoveredLabel(h))
                    : ("发现电脑：" + formatDiscoveredLabel(h) + " · 点击连接");
            Button chip = makeButton(
                    label,
                    selected ? Color.parseColor("#0D2B20") : Color.parseColor("#0D2836"),
                    selected ? Color.parseColor("#7CFFBE") : Color.parseColor("#8CF6FF"),
                    selected ? Color.parseColor("#2E8A63") : Color.parseColor("#2A738C")
            );
            chip.setTextSize(12.5f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                commitActiveServerUrl(h.url, true);
                if (urlInput != null) {
                    urlInput.clearFocus();
                }
                pcSearching = false;
                pcVerifiedConnected = true;
                pcConnectedDisplay = formatDiscoveredLabel(h);
                pcManualEditOpen = false;
                refreshPcUi();
                checkForUpdate(false, true);
                showToast("已连接电脑：" + h.host);
            });
            discoveredBox.addView(chip);
        }
    }

    // =========================================================================
    // Shizuku One-Tap Install / Launch / Authorize + OTA Updates + Diagnostics
    // =========================================================================

    private void installOrDownloadShizuku() {
        if (shizukuInstallingInFlight || AppUpdater.isInstalling(SHIZUKU_PKG)) {
            showToast("已有安装请求，请先处理系统安装提示。");
            return;
        }
        if (!activeServerUrl.isEmpty() && pcVerifiedConnected) {
            String base = activeServerUrl;
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            String lanShizukuUrl = base + "/download/Shizuku.apk";
            startShizukuApkInstall(lanShizukuUrl, true);
            return;
        }
        startShizukuApkInstall(SHIZUKU_MIRROR_APK_URL, false);
    }

    private void startShizukuApkInstall(String apkUrl, boolean allowMirrorFallback) {
        shizukuInstallingInFlight = true;
        shizukuInstallStatusText = "正在准备安装 Shizuku…";
        refreshStatusUi();

        AppUpdater.installExternalApkAsync(this, apkUrl, SHIZUKU_PKG,
                allowMirrorFallback ? SHIZUKU_MIRROR_APK_URL : null, new AppUpdater.InstallCallback() {
            @Override
            public void onProgress(String statusText) {
                shizukuInstallStatusText = statusText;
                refreshStatusUi();
            }

            @Override
            public void onDone(boolean ok, String detail) {
                shizukuInstallingInFlight = false;
                shizukuInstallStatusText = "";
                refreshStatusUi();
                showToast(detail);
            }
        });
    }

    private void openShizukuDownloadPage() {
        Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL));
        if (tryStartExternalIntent(browser)) {
            showToast("正在打开 Shizuku 官方下载页");
        } else {
            showToast("无法打开浏览器，请在应用商店或浏览器搜索安装 Shizuku");
        }
    }

    private void openShizukuManager() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(SHIZUKU_PKG);
        if (launch != null) {
            if (tryStartExternalIntent(launch)) {
                showToast("请在 Shizuku 中确认显示「正在运行」并允许本应用授权");
                return;
            }
        }
        installOrDownloadShizuku();
    }

    private void handleShizukuAction() {
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            installOrDownloadShizuku();
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            boolean pulled = ShizukuBridge.requestBinderFromManager(this);
            if (!pulled) {
                openShizukuManager();
                return;
            }
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            String res = ShizukuBridge.requestPermission(this);
            if ("granted".equals(res)) {
                showToast("Shizuku 授权已完成！");
            } else if ("requested".equals(res)) {
                showToast("请在弹出的授权窗口点击「始终允许」");
            } else {
                showToast(res);
            }
        }
        refreshStatusUi();
    }

    private void checkForUpdate(boolean manual, boolean bypassThrottle) {
        if (!manual && !prefs.getBoolean("auto_check_update", true)) return;
        long now = SystemClock.uptimeMillis();
        if (manual && manualUpdateCheckInFlight) return;
        if (!manual && !bypassThrottle && lastAutoUpdateCheckAt >= 0
                && now - lastAutoUpdateCheckAt < 600000L) return;
        if (manual) {
            manualUpdateCheckInFlight = true;
            if (checkUpdateBtn != null) {
                checkUpdateBtn.setEnabled(false);
                checkUpdateBtn.setText("正在检查…");
            }
            showToast("正在检查新版本…");
        } else {
            lastAutoUpdateCheckAt = now;
        }
        int sequence = ++updateCheckSequence;
        String baseUrl = activeServerUrl.isEmpty() ? "" : activeServerUrl;
        AppUpdater.checkUpdateAsync(this, baseUrl, manual, info -> {
            if (manual) {
                manualUpdateCheckInFlight = false;
                if (checkUpdateBtn != null) {
                    checkUpdateBtn.setEnabled(true);
                    checkUpdateBtn.setText("检查更新");
                }
            }
            if (isDestroyed() || isFinishing()) return;
            if (!info.error.isEmpty()) {
                if (manual) showToast("检查更新未完成：" + info.error);
                return;
            }
            if (sequence < lastAppliedUpdateCheck || AppUpdater.isInstalling(getPackageName())) return;
            lastAppliedUpdateCheck = sequence;
            if (info.hasUpdate) {
                pendingUpdate = info;
                updateBannerBtn.setText("✨ 发现新版本 v" + info.remoteVersionName + " · 立即更新");
                updateBannerBtn.setVisibility(View.VISIBLE);
                if (manual) showUpdateDialog();
            } else {
                pendingUpdate = null;
                updateBannerBtn.setVisibility(View.GONE);
                if (manual) showToast("当前已是最新版本 v" + info.localVersionName);
            }
        });
    }

    private void showUpdateDialog() {
        if (pendingUpdate == null || isFinishing() || isDestroyed()) return;
        new DarkDialog(this).setTitle("发现新版本 v" + pendingUpdate.remoteVersionName)
                .setMessage("现在下载并安装更新吗？")
                .setNegativeButton("稍后", null)
                .setPositiveButton("立即更新", (d, w) -> startPendingUpdate()).show();
    }

    private void startPendingUpdate() {
        AppUpdater.UpdateInfo info = pendingUpdate;
        if (info == null || !info.hasUpdate) {
            checkForUpdate(true, true);
            return;
        }
        updateBannerBtn.setEnabled(false);
        AppUpdater.downloadAndInstallAsync(this, info, new AppUpdater.InstallCallback() {
            @Override
            public void onProgress(String statusText) {
                updateBannerBtn.setText(statusText);
            }

            @Override
            public void onDone(boolean ok, String detail) {
                updateBannerBtn.setEnabled(true);
                updateBannerBtn.setText("✨ 发现新版本 v" + info.remoteVersionName + " · 立即更新");
                showToast(detail);
            }
        });
    }

    private String diagnosticSummary() {
        String auth = ShizukuBridge.isPermissionGranted() ? "已授权" : ShizukuBridge.isBinderAlive() ? "待授权" : "未连接";
        return "Shizuku：" + auth + "\n背屏桌宠：" + (RearPetActivity.isVisible ? "正在显示" : "未显示")
                + "\n自动常驻：" + (RearGuardService.isRunning ? "运行中" : "未开启");
    }

    private boolean diagBusy;

    private void copyReport(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("背屏诊断", text));
            showToast("已复制到剪贴板");
        } catch (Exception e) { showToast("复制失败，请检查剪贴板权限"); }
    }

    private void collectReport(boolean upload) {
        if (diagBusy) { showToast("正在处理诊断报告"); return; }
        diagBusy = true;
        showToast("正在整理日志…");
        ShizukuBridge.collectDiagnostics(this, (ok, detail) -> {
            diagBusy = false;
            if (isFinishing() || isDestroyed()) return;
            try {
                org.json.JSONObject report = DiagLog.buildStructuredJson(this, "");
                if (!upload) { copyReport(DiagLog.buildLocalReport(report)); return; }
                String endpoint = DiagUploader.endpoint(prefs);
                if (endpoint.isEmpty()) { fallback(report); return; }
                android.widget.EditText note = new android.widget.EditText(this);
                note.setSingleLine();
                note.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(180)});
                note.setHint("简单描述遇到的问题（选填）");
                new DarkDialog(this).setTitle("反馈问题")
                        .setMessage("将上传匿名运行日志协助排查，7 天后自动删除。\n（不含个人隐私，请勿在下方填写敏感信息）")
                        .setView(note).setNegativeButton("取消", null)
                        .setPositiveButton("上传获取编号", (dialog, which) -> sendReport(report, endpoint, note.getText().toString()))
                        .show();
            } catch (Exception e) { showToast("生成预览失败，请检查上传地址或复制完整日志"); }
        });
    }

    private void fallback(org.json.JSONObject report) {
        new DarkDialog(this).setTitle("反馈问题").setMessage("上传未成功，可直接复制日志发给作者")
                .setNegativeButton("取消", null)
                .setPositiveButton("复制日志", (d, w) -> copyReport(DiagLog.buildLocalReport(report))).show();
    }

    private void sendReport(org.json.JSONObject report, String endpoint, String note) {
        diagBusy = true;
        new Thread(() -> {
            try {
                report.put("user_note", DiagLog.redact(note));
                String code = DiagUploader.upload(endpoint, report);
                runOnUiThread(() -> {
                    diagBusy = false;
                    if (isFinishing() || isDestroyed()) return;
                    TextView label = new TextView(this);
                    label.setGravity(android.view.Gravity.CENTER);
                    label.setTextSize(30);
                    label.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    label.setText(code);
                    label.setTextColor(0xff55e6c5);
                    new DarkDialog(this).setTitle("上传成功").setView(label)
                            .setMessage("把编号发给作者即可排查")
                            .setPositiveButton("复制编号", (d, w) -> copyReport(code))
                            .setNegativeButton("关闭", null).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    diagBusy = false;
                    if (!isFinishing() && !isDestroyed()) fallback(report);
                });
            }
        }, "DiagUpload").start();
    }
}
