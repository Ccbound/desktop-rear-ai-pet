package com.mirearpet;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.view.Display;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.List;
import java.util.Set;

/**
 * Runs Display-1 recovery from display, camera and sensor events with a low-frequency watchdog.
 */
public class RearGuardService extends Service implements ShizukuBridge.Listener {
    public interface StateListener {
        void onGuardStateChanged();
    }

    public static final String ACTION_START = "com.mirearpet.GUARD_START";
    public static final String ACTION_STOP = "com.mirearpet.GUARD_STOP";
    public static final String ACTION_REPIN_NOW = "com.mirearpet.GUARD_REPIN_NOW";
    public static final String ACTION_UPDATE_CONFIG = "com.mirearpet.GUARD_UPDATE_CONFIG";
    public static final String EXTRA_DISABLE_AUTO_PREF = "disable_auto_keep_rear";
    public static final String PREF_AUTO_KEEP_REAR = "auto_keep_rear";
    public static volatile boolean isRunning = false;
    private static volatile RearGuardService activeInstance = null;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final List<StateListener> STATE_LISTENERS = new CopyOnWriteArrayList<>();

    public static void addStateListener(StateListener l) {
        if (l != null && !STATE_LISTENERS.contains(l)) {
            STATE_LISTENERS.add(l);
        }
    }

    public static void removeStateListener(StateListener l) {
        STATE_LISTENERS.remove(l);
    }

    private static void notifyStateListeners() {
        MAIN_HANDLER.post(() -> {
            for (StateListener l : STATE_LISTENERS) {
                try {
                    l.onGuardStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }

    static long currentGuardGen() {
        RearGuardService svc = activeInstance;
        return svc != null ? svc.guardGen : -1L;
    }

    public static boolean isGuardPaused() {
        RearGuardService svc = activeInstance;
        return svc != null && isRunning && (svc.rearPaused || svc.unsafeLanding);
    }

    public static boolean isUnsafeLanding() {
        RearGuardService svc = activeInstance;
        return svc != null && isRunning && svc.unsafeLanding;
    }

    private static final String CHANNEL_ID = "mi_rear_pet_guard";
    private static final int NOTIF_ID = 8765;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;
    private CameraManager cameraManager;
    private static final AtomicLong GUARD_GENERATION = new AtomicLong();
    private volatile long guardGen = GUARD_GENERATION.incrementAndGet();
    private long notificationEpoch;
    private final Object quickRefrontToken = new Object();
    private final Set<String> activeCameraIds = ConcurrentHashMap.newKeySet();
    private volatile boolean cameraGuardPaused = false;
    private volatile boolean ecoFaceDownEnabled = true;
    private volatile boolean ecoSleeping = false;
    private volatile boolean keepAliveLockPaused = false;
    private volatile boolean repinInFlight = false;
    private String guardUrl = "http://127.0.0.1:8765/";
    private volatile int guardDisplayId = 1;
    private static final long RECONNECT_MS = 5000L;
    private static final long RECOVERY_MS = 30000L;
    private final Runnable watchdog = this::watchdogTick;
    private final Runnable reconnect = this::ensureShizuku;
    private boolean reconnecting;
    private boolean shizukuReady;
    private boolean wakeLockUnavailable;
    private long lastReconnectAt = -RECONNECT_MS;
    private long lastRepinAt = -3500L;
    private long nextRecoveryAt;
    private int directAttempts;
    private int refrontAttempts;
    private boolean rebuildAttempted;
    private volatile boolean unsafeLanding;
    private boolean rearPaused;
    private SensorManager sensors;
    private AudioManager audioManager;
    private Sensor orientationSensor;
    private boolean sensorRegistered;
    private long lastSensorAt;
    private long faceDownSince;
    private int frontDisplayState = Display.STATE_UNKNOWN;
    private int rearDisplayState = Display.STATE_UNKNOWN;

    public static boolean ownsEcoSensor() {
        RearGuardService service = activeInstance;
        return isRunning && service != null && service.sensorRegistered;
    }

    public static void notifyUnsafeLanding() {
        RearGuardService service = activeInstance;
        if (service != null && isRunning) {
            service.unsafeLanding = true;
            service.rearPaused = true;
            service.updateNotification();
        }
    }

    static void reportWakeLock(boolean available) {
        RearGuardService service = activeInstance;
        if (service != null && isRunning) service.handler.post(() -> {
            if (activeInstance != service || !isRunning) return;
            service.wakeLockUnavailable = !available;
            service.updateNotification();
        });
    }

    public static boolean isCameraBusy() {
        RearGuardService svc = activeInstance;
        return svc != null && (svc.cameraGuardPaused || !svc.activeCameraIds.isEmpty());
    }

    public static void notifyRearPetLostTop() {
        RearGuardService svc = activeInstance;
        if (svc != null && isRunning) svc.scheduleAutoAction(() -> svc.maybeRepin(false), 220);
    }

    public static void notifyEcoSleepState(boolean sleeping) {
        RearGuardService svc = activeInstance;
        if (svc != null && isRunning) {
            if (Looper.myLooper() == Looper.getMainLooper()) svc.handleEcoSleepStateChanged(sleeping);
            else svc.handler.post(() -> svc.handleEcoSleepStateChanged(sleeping));
        }
    }

    public static void notifyFreshProjection() {
        RearGuardService svc = activeInstance;
        if (svc != null && isRunning) {
            svc.handler.post(() -> {
                svc.resetRecovery();
                svc.handleEcoSleepStateChanged(false);
                svc.updateNotification();
                svc.scheduleCheck(2500);
            });
        }
    }

    public static int getGuardDisplayId() {
        RearGuardService svc = activeInstance;
        return svc != null ? svc.guardDisplayId : 1;
    }

    public static boolean canAutoGuardRun(long expectedGen) {
        return canGuardRun(expectedGen, false);
    }

    static boolean canGuardRun(long expectedGen, boolean force) {
        RearGuardService svc = activeInstance;
        return svc != null && isRunning && svc.guardGen == expectedGen
                && !svc.cameraGuardPaused && svc.activeCameraIds.isEmpty()
                && !svc.isCallActive()
                && (force || (!svc.ecoSleeping && !svc.unsafeLanding))
                && svc.guardGen == expectedGen && activeInstance == svc;
    }

    private boolean isCallActive() {
        if (audioManager == null) return false;
        int mode = audioManager.getMode();
        return mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION
                || (Build.VERSION.SDK_INT >= 31 && (mode == AudioManager.MODE_CALL_SCREENING
                || mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT));
    }

    private void invalidateAutoRepin() {
        guardGen = GUARD_GENERATION.incrementAndGet();
        handler.removeCallbacksAndMessages(quickRefrontToken);
        handler.removeCallbacks(check);
    }

    private void scheduleAutoAction(Runnable action, long delayMs) {
        long expectedGen = guardGen;
        if (!isRunning) return;
        handler.postDelayed(() -> {
            if (isRunning && guardGen == expectedGen) action.run();
        }, quickRefrontToken, delayMs);
    }


    private volatile long lockUntil;
    private long nextLockWindow;
    private int lockStep;
    private boolean checkingLock;
    private final Runnable lockCheck = new Runnable() {
        public void run() {
            if (!isRunning || !inLockWindow() || blocked()) return;
            if (rearVisible()) {
                DiagLog.count("skip_already_vis");
                lockUntil = 0;
                return;
            }
            checkingLock = true;
            try { maybeRepin(false); }
            finally { checkingLock = false; }
            if (++lockStep < 3) handler.postDelayed(this, lockStep == 1 ? 450 : 850);
        }
    };

    private void stopLockChecks() {
        lockUntil = 0;
        handler.removeCallbacks(lockCheck);
    }

    private boolean rearVisible() {
        return RearPetActivity.isVisible && RearPetActivity.activeDisplayId == 1
                && ShizukuBridge.getDisplayState(this, 1) == Display.STATE_ON;
    }

    boolean inLockWindow() {
        return SystemClock.elapsedRealtime() < lockUntil;
    }

    private boolean blocked() {
        String reason = ecoSleeping ? "skip_eco" : (cameraGuardPaused || !activeCameraIds.isEmpty()) ? "skip_camera" : isCallActive() ? "skip_call" : null;
        if (reason != null) DiagLog.count(reason);
        return reason != null;
    }

    private void screenEvent(String action) {
        boolean off = Intent.ACTION_SCREEN_OFF.equals(action);
        if (off || Intent.ACTION_SCREEN_ON.equals(action)) {
            DiagLog.count(off ? "screen_off" : "screen_on");
            DiagLog.log("Screen", action + " " + DiagLog.screens(this) + " ecoSleeping=" + ecoSleeping
                    + " cameraPaused=" + (cameraGuardPaused || !activeCameraIds.isEmpty()) + " callActive=" + isCallActive()
                    + " petVisible=" + RearPetActivity.isVisible);
        }
        long now = SystemClock.elapsedRealtime();
        if (!off) {
            lockUntil = 0;
            handler.removeCallbacks(lockCheck);
        } else if (isRunning && now >= nextLockWindow && !blocked()) {
            lockUntil = now + 2000;
            nextLockWindow = now + 6000;
            lockStep = 0;
            refrontAttempts = 0;
            handler.postDelayed(lockCheck, 200);
        }
    }


    static boolean lockTransition() {
        RearGuardService svc = activeInstance;
        return svc != null && svc.inLockWindow();
    }

    private final Runnable check = () -> maybeRepin(false);

    private void scheduleCheck(long delayMs) {
        handler.removeCallbacks(check);
        if (isRunning) handler.postDelayed(check, delayMs);
    }

    private void watchdogTick() {
        if (!isRunning) return;
        reconcileEcoSensor();
        maybeRepin(false);
        handler.postDelayed(watchdog, 45000L);
    }

    private boolean ensureShizuku() {
        boolean ready = ShizukuBridge.isBinderAlive() && ShizukuBridge.isPermissionGranted();
        if (shizukuReady != ready) {
            shizukuReady = ready;
            wakeLockUnavailable = false;
            if (isRunning) {
                if (ready) {
                    ShizukuBridge.startRearKeepAlive(this, guardDisplayId);
                    scheduleCheck(180);
                } else {
                    invalidateAutoRepin();
                    ShizukuBridge.stopRearKeepAlive();
                }
                updateNotification();
            }
        }
        if (ready) {
            handler.removeCallbacks(reconnect);
            return true;
        }
        if (reconnecting) return false;
        long now = SystemClock.elapsedRealtime();
        if (now - lastReconnectAt < RECONNECT_MS) {
            handler.removeCallbacks(reconnect);
            if (isRunning && ShizukuBridge.isShizukuInstalled(this)) {
                handler.postDelayed(reconnect, Math.max(15000L, RECONNECT_MS - (now - lastReconnectAt)));
            }
            return false;
        }
        lastReconnectAt = now;
        reconnecting = true;
        ShizukuBridge.requestGuardBinder(this, () -> {
            reconnecting = false;
            if (activeInstance != this || !isRunning) return;
            ensureShizuku();
        });
        return false;
    }

    @Override
    public void onShizukuStateChanged() {
        if (isRunning && activeInstance == this) ensureShizuku();
    }

    private void handleEcoSleepStateChanged(boolean sleeping) {
        if (!isRunning || ecoSleeping == sleeping) return;
        ecoSleeping = sleeping;
        if (sleeping) invalidateAutoRepin();
        RearPetActivity.setEcoBlackIfRunning(sleeping);
        ensureShizuku();
        if (!sleeping) scheduleCheck(180);
    }

    private void syncKeepAliveLock() {
        boolean shouldPause = cameraGuardPaused || !activeCameraIds.isEmpty();
        if (shouldPause == keepAliveLockPaused) return;
        keepAliveLockPaused = shouldPause;
        ShizukuBridge.sendKeepAliveCommand(shouldPause ? "pause_lock" : "resume_lock");
    }

    private final Runnable cameraResumeRunnable = () -> {
        if (!isRunning || !activeCameraIds.isEmpty()) return;
        cameraGuardPaused = false;
        DiagLog.log("Guard", "相机已关闭，恢复背屏守护");
        syncKeepAliveLock();
        updateEcoSensor();
        scheduleCheck(350);
    };

    private final SensorEventListener ecoSensor = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (!sensorRegistered || !isRunning) return;
            long now = SystemClock.elapsedRealtime();
            lastSensorAt = now;
            float x = Math.abs(event.values[0]);
            float y = Math.abs(event.values[1]);
            float z = event.values[2];
            if (ecoSleeping) {
                if (z < 7.8f || x > 3.8f || y > 3.8f) {
                    faceDownSince = 0;
                    handleEcoSleepStateChanged(false);
                }
            } else if (z > 8.4f && x < 3.4f && y < 3.4f && !isCameraBusy()) {
                if (faceDownSince == 0) faceDownSince = now;
                else if (now - faceDownSince >= RearPetActivity.FACE_DOWN_SLEEP_DELAY_MS) {
                    handleEcoSleepStateChanged(true);
                }
            } else {
                faceDownSince = 0;
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    private void updateEcoSensor() {
        boolean wanted = isRunning && ecoFaceDownEnabled && RearPetActivity.hasRearInstance();
        if (wanted == sensorRegistered || sensors == null) return;
        if (wanted) {
            if (orientationSensor == null) {
                orientationSensor = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, false);
            }
            if (orientationSensor != null) {
                lastSensorAt = SystemClock.elapsedRealtime();
                sensorRegistered = sensors.registerListener(ecoSensor, orientationSensor, 250000, handler);
            }
        } else {
            sensors.unregisterListener(ecoSensor);
            sensorRegistered = false;
            faceDownSince = 0;
        }
        RearPetActivity.syncRearWindowFlagsIfRunning();
    }

    private void reconcileEcoSensor() {
        updateEcoSensor();
        if (!ecoSleeping) return;
        if (!ecoFaceDownEnabled || !RearPetActivity.hasRearInstance()) {
            faceDownSince = 0;
            handleEcoSleepStateChanged(false);
        }
    }

    private final Runnable checkSensorAfterWake = () -> {
        if (!isRunning || !ecoSleeping || ShizukuBridge.getDisplayState(this, guardDisplayId) != Display.STATE_ON) return;
        if (!sensorRegistered || SystemClock.elapsedRealtime() - lastSensorAt >= 2500L) {
            faceDownSince = 0;
            handleEcoSleepStateChanged(false);
        }
    };

    private void resampleEcoSensor() {
        reconcileEcoSensor();
        handler.removeCallbacks(checkSensorAfterWake);
        if (ecoSleeping) handler.postDelayed(checkSensorAfterWake, 2800L);
    }

    private final CameraManager.AvailabilityCallback cameraCallback = new CameraManager.AvailabilityCallback() {
        @Override
        public void onCameraUnavailable(String cameraId) {
            boolean wasActive = !activeCameraIds.isEmpty();
            activeCameraIds.add(cameraId);
            handler.removeCallbacks(cameraResumeRunnable);
            cameraGuardPaused = true;
            invalidateAutoRepin();
            if (!wasActive) {
                DiagLog.log("Guard", "相机开启(id=" + cameraId + ")，暂停守护");
                syncKeepAliveLock();
            }
        }

        @Override
        public void onCameraAvailable(String cameraId) {
            boolean removed = activeCameraIds.remove(cameraId);
            if (removed && activeCameraIds.isEmpty() && cameraGuardPaused) {
                handler.removeCallbacks(cameraResumeRunnable);
                handler.postDelayed(cameraResumeRunnable, 1500);
            }
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { displayChanged(id); }
        @Override public void onDisplayRemoved(int id) { displayChanged(id); }
        @Override public void onDisplayChanged(int id) {
            displayChanged(id);
        }

        private void displayChanged(int id) {
            if (!isRunning || (id != Display.DEFAULT_DISPLAY && id != guardDisplayId)) return;
            int state = ShizukuBridge.getDisplayState(RearGuardService.this, id);
            if (id == Display.DEFAULT_DISPLAY) {
                if (state == frontDisplayState) return;
                frontDisplayState = state;
            } else {
                if (state == rearDisplayState) return;
                rearDisplayState = state;
            }
            DiagLog.log("Display", DiagLog.screens(RearGuardService.this));
            if (state == Display.STATE_ON) resampleEcoSensor();
            else reconcileEcoSensor();
            scheduleCheck(220);
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            screenEvent(action);
            if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                resampleEcoSensor();
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                handler.removeCallbacks(checkSensorAfterWake);
            }
            if (!Intent.ACTION_SCREEN_OFF.equals(action)) scheduleCheck(350);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        SharedPreferences prefs = getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE);
        String savedUrl = prefs.getString("url", guardUrl);
        if (savedUrl != null && !savedUrl.trim().isEmpty()) guardUrl = savedUrl.trim();
        guardDisplayId = prefs.getInt("display_id", guardDisplayId);
        ecoFaceDownEnabled = prefs.getBoolean("eco_facedown", ecoFaceDownEnabled);
        activeInstance = this;
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, handler);
        }
        try {
            cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (cameraManager != null) {
                cameraManager.registerAvailabilityCallback(cameraCallback, handler);
            }
        } catch (Throwable t) {
            DiagLog.log("Guard", "注册相机监听失败: " + t.getMessage());
        }
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f);
        sensors = getSystemService(SensorManager.class);
        audioManager = getSystemService(AudioManager.class);
        ShizukuBridge.addListener(this);
        ensureShizuku();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            ShizukuBridge.cancelProjection();
            if (intent != null && intent.getBooleanExtra(EXTRA_DISABLE_AUTO_PREF, false)) {
                getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putBoolean(PREF_AUTO_KEEP_REAR, false)
                        .apply();
            }
            isRunning = false;
            invalidateAutoRepin();
            ecoSleeping = false;
            keepAliveLockPaused = false;
            RearPetActivity.syncRearWindowFlagsIfRunning();
            ShizukuBridge.stopRearKeepAlive();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            notifyStateListeners();
            return START_NOT_STICKY;
        }

        // Never restart a stopped guard from a stale notification action.
        if (ACTION_REPIN_NOW.equals(action)) {
            if (!isRunning || intent.getLongExtra("epoch", -1) != notificationEpoch) {
                android.widget.Toast.makeText(this, "常驻状态已变更，本次恢复已取消", android.widget.Toast.LENGTH_SHORT).show();
                if (!isRunning) stopSelf(startId);
                return isRunning ? START_STICKY : START_NOT_STICKY;
            }
            maybeRepin(true);
            return START_STICKY;
        }

        int previousDisplayId = guardDisplayId;
        if (intent != null) {
            String url = intent.getStringExtra("url");
            if (url != null && !url.trim().isEmpty()) guardUrl = url.trim();
            int displayId = intent.getIntExtra("display_id", -1);
            if (displayId > 0) guardDisplayId = displayId;
            if (intent.hasExtra("eco_facedown")) {
                ecoFaceDownEnabled = intent.getBooleanExtra("eco_facedown", ecoFaceDownEnabled);
            }
        }
        if (previousDisplayId != guardDisplayId) invalidateAutoRepin();
        if (ACTION_UPDATE_CONFIG.equals(action)) {
            if (!isRunning) return START_NOT_STICKY;
            reconcileEcoSensor();
            updateNotification();
            return START_STICKY;
        }

        boolean wasRunning = isRunning;
        if (!wasRunning) notificationEpoch = SystemClock.elapsedRealtimeNanos();
        isRunning = true;
        startForeground(NOTIF_ID, buildNotification());
        notifyStateListeners();
        if (!wasRunning || previousDisplayId != guardDisplayId) {
            resetRecovery();
            updateEcoSensor();
            RearPetActivity.syncRearWindowFlagsIfRunning();
            if (ensureShizuku()) ShizukuBridge.startRearKeepAlive(this, guardDisplayId);
            syncKeepAliveLock();
            handler.removeCallbacks(watchdog);
            handler.postDelayed(watchdog, 45000L);
        }
        scheduleCheck(180);
        return START_STICKY;
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (isRunning && nm != null) nm.notify(NOTIF_ID, buildNotification());
        notifyStateListeners();
    }

    private void resetRecovery() {
        unsafeLanding = false;
        rearPaused = false;
        directAttempts = 0;
        refrontAttempts = 0;
        rebuildAttempted = false;
        nextRecoveryAt = 0;
    }

    private void maybeRepin(boolean force) {
        long expectedGen = guardGen;
        DiagLog.count("guard_check");
        if (!isRunning || blocked() || (!force && inLockWindow() && !checkingLock)) return;
        if (!ensureShizuku()) { DiagLog.count("skip_shz"); return; }
        if (!isRunning || !canGuardRun(expectedGen, force)
                || repinInFlight || ShizukuBridge.isProjectionInFlight()) {
            if (force) android.widget.Toast.makeText(this, "请确认 Shizuku 与常驻状态", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (guardDisplayId != 1 || ShizukuBridge.getDisplayState(this, 1) == Display.STATE_UNKNOWN) {
            markPaused();
            return;
        }

        boolean hasTask = RearPetActivity.hasRearInstance();
        if (force) {
            projectFromNotification(expectedGen);
            return;
        }
        if (!inLockWindow() && !ShizukuBridge.isDisplayAwake(this, 1)) {
            if (!hasTask) markPaused();
            return;
        }
        if (hasTask && RearPetActivity.isRearReady() && rearVisible()) {
            DiagLog.count("skip_already_vis");
            if (rearPaused || refrontAttempts != 0 || directAttempts != 0 || rebuildAttempted) {
                resetRecovery();
                updateNotification();
            }
            return;
        }
        if (!hasTask || (rearPaused && !inLockWindow() && refrontAttempts >= 2)) {
            recover();
            return;
        }

        long now = SystemClock.elapsedRealtime();
        long retryDelay = refrontAttempts == 0 ? 3500L : 8000L;
        if (!inLockWindow() && now - lastRepinAt < retryDelay) {
            scheduleCheck(retryDelay - (now - lastRepinAt));
            return;
        }
        lastRepinAt = now;
        repinInFlight = true;
        DiagLog.count("refront_try");
        ShizukuBridge.guardRepinOnRearDisplay(this, guardUrl, guardDisplayId, expectedGen, false, (ok, detail) -> {
            repinInFlight = false;
            DiagLog.result(true, ok, detail);
            if (ok && (detail.contains("OK:already_on_rear") || detail.contains("_visible"))) stopLockChecks();
            if (!canGuardRun(expectedGen, false)) return;
            boolean pending = detail.contains("OK:refront_pending:");
            if (detail.contains("FAIL:wrong_display:")) {
                notifyUnsafeLanding();
            } else if (detail.contains("OK:no_rear_task")) {
                recover();
            } else if (!ok || pending || detail.contains("front_not_off_locked")
                    || (!detail.contains("OK:yield:") && !RearPetActivity.isRearReady())) {
                if (++refrontAttempts >= 2) {
                    markPaused();
                    nextRecoveryAt = SystemClock.elapsedRealtime() + RECOVERY_MS;
                    scheduleCheck(RECOVERY_MS);
                } else {
                    scheduleCheck(8000L);
                }
            } else if (!detail.contains("OK:yield:")) {
                resetRecovery();
                updateNotification();
            }
        });
    }

    private void markPaused() {
        if (rearPaused) return;
        rearPaused = true;
        updateNotification();
    }

    private void projectFromNotification(long expectedGen) {
        repinInFlight = true;
        ShizukuBridge.launchOnRearDisplay(this, guardUrl, guardDisplayId, true, expectedGen, (ok, detail) -> {
            repinInFlight = false;
            if (!canGuardRun(expectedGen, true)) return;
            if (ok) resetRecovery();
            else rearPaused = true;
            updateNotification();
        });
    }

    private void recover() {
        long expectedGen = guardGen;
        if (!canGuardRun(expectedGen, false) || repinInFlight) return;
        if (!ShizukuBridge.frontIsOffAndLocked(this)) {
            DiagLog.frontSkip(this);
            markPaused();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now < nextRecoveryAt) {
            scheduleCheck(nextRecoveryAt - now);
            return;
        }
        boolean rebuild = directAttempts > 0 && !rebuildAttempted;
        if (!rebuild && directAttempts >= 2) {
            markPaused();
            return;
        }
        nextRecoveryAt = now + RECOVERY_MS;
        repinInFlight = true;
        DiagLog.count("recreate_try");
        ShizukuBridge.recoverRearDisplay(this, guardUrl, guardDisplayId, expectedGen, false, rebuild, (ok, detail) -> {
            repinInFlight = false;
            DiagLog.result(false, ok, detail);
            if (!canGuardRun(expectedGen, false)) return;
            if (detail.contains("FAIL:wrong_display:")) {
                notifyUnsafeLanding();
                return;
            }
            if (!detail.contains("OK:yield:")) {
                if (rebuild) rebuildAttempted = true;
                else directAttempts++;
                if (ok && RearPetActivity.isRearReady()) {
                    resetRecovery();
                    updateEcoSensor();
                    updateNotification();
                    return;
                }
                markPaused();
            }
            scheduleCheck(Math.max(0, nextRecoveryAt - SystemClock.elapsedRealtime()));
        });
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "背屏桌宠后台常驻", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持背屏 AI 桌宠常驻显示，被切走后自动恢复");
            nm.createNotificationChannel(ch);
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openApp = PendingIntent.getActivity(
                this, 1, new Intent(this, MainActivity.class), piFlags);
        PendingIntent repinIntent = PendingIntent.getService(
                this, 2, new Intent(this, RearGuardService.class).setAction(ACTION_REPIN_NOW)
                        .setIdentifier(Long.toString(notificationEpoch)).putExtra("epoch", notificationEpoch), piFlags);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 3, new Intent(this, RearGuardService.class)
                        .setAction(ACTION_STOP)
                        .putExtra(EXTRA_DISABLE_AUTO_PREF, true), piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        String subtitle = ecoFaceDownEnabled
                ? "自动保持背屏常驻 · 贴桌自动黑屏省电"
                : "自动保持背屏常驻 · 背屏持续显示中";

        String title = "背屏桌宠常驻运行中";
        PendingIntent action = openApp;
        if (!shizukuReady) {
            title = ShizukuBridge.isBinderAlive() ? "需要完成 Shizuku 授权" : "Shizuku 未在运行";
            subtitle = ShizukuBridge.isBinderAlive() ? "点此返回桌宠点击「一键授权 Shizuku」" : "点此打开 Shizuku 点击「启动」即可恢复";
            Intent manager = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (!ShizukuBridge.isBinderAlive() && manager != null) {
                action = PendingIntent.getActivity(this, 4, manager, piFlags);
            } else if (!ShizukuBridge.isBinderAlive()) {
                subtitle = "点此返回桌宠一键安装并启动 Shizuku";
            }
        } else if (rearPaused || unsafeLanding) {
            title = "背屏桌宠已暂停显示";
            subtitle = unsafeLanding
                    ? "点此打开桌宠并点击「立即拉回背屏」恢复显示"
                    : "点此或点下方「立即拉回背屏」即可恢复";
            action = unsafeLanding ? openApp : repinIntent;
        } else if (wakeLockUnavailable) {
            subtitle = "系统省电限制了背屏常亮，点此打开「防掉线体检」设置";
        }
        return b.setContentTitle(title)
                .setContentText(subtitle)
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .setContentIntent(action)
                .addAction(new Notification.Action.Builder(null, "立即拉回背屏", repinIntent).build())
                .addAction(new Notification.Action.Builder(null, "停止常驻", stopIntent).build())
                .build();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(lockCheck);
        if (activeInstance == this) {
            activeInstance = null;
        }
        isRunning = false;
        invalidateAutoRepin();
        ecoSleeping = false;
        keepAliveLockPaused = false;
        RearPetActivity.syncRearWindowFlagsIfRunning();
        ShizukuBridge.stopRearKeepAlive();
        handler.removeCallbacksAndMessages(null);
        if (cameraManager != null) {
            try { cameraManager.unregisterAvailabilityCallback(cameraCallback); } catch (Throwable ignored) {}
        }
        try { unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Throwable ignored) {}
        }
        ShizukuBridge.removeListener(this);
        if (sensors != null) sensors.unregisterListener(ecoSensor);
        sensorRegistered = false;
        notifyStateListeners();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
