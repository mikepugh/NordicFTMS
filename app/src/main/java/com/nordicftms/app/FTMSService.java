package com.nordicftms.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class FTMSService extends Service implements GrpcControlService.BackendUnavailableListener {
    private static final String LOG_TAG = "FTMS";
    public static final String ACTION_RETRY_BACKEND = "com.nordicftms.app.action.RETRY_BACKEND";
    public static final String ACTION_RESTART_BLUETOOTH = "com.nordicftms.app.action.RESTART_BLUETOOTH";
    public static final String ACTION_PREFERENCES_CHANGED = "com.nordicftms.app.action.PREFERENCES_CHANGED";

    // FTMS UUIDs
    private static final UUID FTMS_SERVICE_UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb");
    private static final UUID FITNESS_MACHINE_FEATURE_UUID = UUID.fromString("00002ACC-0000-1000-8000-00805f9b34fb");
    private static final UUID TREADMILL_DATA_UUID = UUID.fromString("00002ACD-0000-1000-8000-00805f9b34fb");
    private static final UUID INDOOR_BIKE_DATA_UUID = UUID.fromString("00002AD2-0000-1000-8000-00805f9b34fb");
    private static final UUID CONTROL_POINT_UUID = UUID.fromString("00002AD9-0000-1000-8000-00805f9b34fb");
    private static final UUID MACHINE_STATUS_UUID = UUID.fromString("00002ADA-0000-1000-8000-00805f9b34fb");
    private static final UUID SUPPORTED_SPEED_RANGE_UUID = UUID.fromString("00002AD4-0000-1000-8000-00805f9b34fb");
    private static final UUID SUPPORTED_INCLINATION_RANGE_UUID = UUID.fromString("00002AD5-0000-1000-8000-00805f9b34fb");
    private static final UUID SUPPORTED_RESISTANCE_RANGE_UUID = UUID.fromString("00002AD6-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Control Point opcodes (per FTMS v1.0 spec)
    private static final byte OP_REQUEST_CONTROL = 0x00;
    private static final byte OP_RESET = 0x01;
    private static final byte OP_SET_TARGET_SPEED = 0x02;
    private static final byte OP_SET_TARGET_INCLINATION = 0x03;
    private static final byte OP_SET_TARGET_RESISTANCE = 0x04;
    private static final byte OP_RESPONSE_CODE = (byte) 0x80;

    // Result codes
    private static final byte RESULT_SUCCESS = 0x01;
    private static final byte RESULT_NOT_SUPPORTED = 0x02;
    private static final byte RESULT_OPERATION_FAILED = 0x04;
    private static final byte RESULT_CONTROL_NOT_PERMITTED = 0x05;
    private static final int GATT_PROCEDURE_ALREADY_IN_PROGRESS = 0x80;

    private static final String NOTIFICATION_CHANNEL_ID = "ftms_service_channel";
    private static final int NOTIFICATION_ID = 1338;
    private static final long BACKEND_REPORT_THROTTLE_MS = 60_000L;
    private static final long GATT_SERVICE_REGISTRATION_TIMEOUT_MS = 10_000L;
    private static final long ADVERTISING_START_TIMEOUT_MS = 5_000L;

    private final InclineCommandTracker inclineCommandTracker = new InclineCommandTracker(
            InclineTrackerConstants.INCLINE_TOLERANCE,
            InclineTrackerConstants.COMMAND_INTENT_RETENTION_MS,
            InclineTrackerConstants.MAX_PENDING_INCLINE_TARGETS,
            InclineTrackerConstants.COMMAND_COOLDOWN_MS
    );
    private final GattSubscriptions<BluetoothDevice> subscriptions = new GattSubscriptions<>();
    private final RunningSpeedCadence runningSpeedCadence = new RunningSpeedCadence();
    // Outgoing values and their completion callbacks are serialized on handler.
    private final GattNotificationQueue<BluetoothDevice> notificationQueue = new GattNotificationQueue<>();
    private final Set<BluetoothDevice> rscProceduresInProgress = new CopyOnWriteArraySet<>();
    private final ConcurrentHashMap<BluetoothDevice, Object> pendingSpeedWrites = new ConcurrentHashMap<>();
    private Runnable notificationTimeoutRunnable;
    private final Object startupLock = new Object();
    private final GattServiceRegistrationCoordinator gattRegistrationCoordinator =
            new GattServiceRegistrationCoordinator();
    private final Map<UUID, BluetoothGattService> gattServicesToRegister =
            new ConcurrentHashMap<>();

    private BluetoothManager bluetoothManager;
    private BluetoothGattServer gattServer;
    private volatile long gattGeneration;
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback advertiseCallback;
    private boolean advertisingWithName;
    // Mutated only on the main handler. Publish immutable summaries to UI and reporting threads.
    private BleAdvertisingStartup advertisingStartup = new BleAdvertisingStartup();
    private Handler handler;
    private NotificationManager notificationManager;
    private Runnable notificationRunnable;
    private Runnable gattRegistrationTimeoutRunnable;
    private Runnable advertisingStepRunnable;
    private ScheduledExecutorService startupExecutor;
    private ScheduledFuture<?> startupFuture;
    private volatile boolean controlGranted = false;
    private volatile BluetoothDevice ftmsControlDevice;
    private volatile boolean runtimeStarted = false;
    private volatile boolean runtimeStartInProgress = false;
    private boolean startupTaskScheduled = false;
    private volatile boolean destroyed = false;
    private volatile boolean backendRetryRequested = false;
    private long lastBackendReportAtMs = 0L;
    private long lastPermissionReportAtMs = 0L;
    private int grpcRetryCount = 0;
    private ServiceStartupState startupState = ServiceStartupState.WAITING_FOR_PERMISSION;
    private ServiceStatusSnapshot.BleState bleState = ServiceStatusSnapshot.BleState.STOPPED;
    private ServiceStatusSnapshot.BackendState backendState = ServiceStatusSnapshot.BackendState.DISCONNECTED;
    private ServiceStatusSnapshot.DirconProfile dirconProfile = ServiceStatusSnapshot.DirconProfile.DISABLED;
    private String dirconServiceName = "Unavailable";

    private GrpcControlService grpc;
    private DirconServer dirconServer;
    private BroadcastReceiver bluetoothStateReceiver;
    private final NordicFtmsLogger logger = NordicFtmsLogger.getInstance();

    private BluetoothGattCharacteristic treadmillDataCharacteristic;
    private BluetoothGattCharacteristic indoorBikeDataCharacteristic;
    private BluetoothGattCharacteristic controlPointCharacteristic;
    private BluetoothGattCharacteristic machineStatusCharacteristic;
    private BluetoothGattCharacteristic rscMeasurementCharacteristic;
    private BluetoothGattCharacteristic rscControlPointCharacteristic;
    private byte[] peripheralIdentity;

    @Override
    public void onCreate() {
        super.onCreate();
        logger.info(this, "service_create", "FTMSService created");

        handler = new Handler(Looper.getMainLooper());
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        startupExecutor = Executors.newSingleThreadScheduledExecutor();
        bluetoothManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        grpc = new GrpcControlService(this, this);
        NordicFtmsPreferences.syncStatusSnapshot(this);

        startupState = BluetoothPermissionGate.hasRequiredPermissions(this)
                ? ServiceStartupState.WAITING_FOR_GRPC
                : ServiceStartupState.WAITING_FOR_PERMISSION;
        bleState = BluetoothPermissionGate.hasRequiredPermissions(this)
                ? ServiceStatusSnapshot.BleState.STOPPED
                : ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;
        backendState = ServiceStatusSnapshot.BackendState.DISCONNECTED;

        registerBluetoothStateReceiver();
        startForegroundNotification();
        refreshStatusSnapshot();

        if (BluetoothPermissionGate.hasRequiredPermissions(this)) {
            scheduleGrpcStartup(0L);
        } else {
            logger.warn(this, "service_permissions_missing", "FTMSService created without Bluetooth runtime permissions");
            recordMissingPermissionsIfNeeded("service_on_create", false, false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_RETRY_BACKEND.equals(action)) {
            forceBackendRetry("manual_retry");
            return START_STICKY;
        }
        if (ACTION_RESTART_BLUETOOTH.equals(action)) {
            restartBluetoothPeripheral("manual_bluetooth_restart");
            return START_STICKY;
        }
        if (ACTION_PREFERENCES_CHANGED.equals(action)) {
            handlePreferencesChanged();
            return START_STICKY;
        }

        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            transitionToState(ServiceStartupState.WAITING_FOR_PERMISSION);
            bleState = ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;
            recordMissingPermissionsIfNeeded("service_on_start", isBleExposed(), isDirconExposed());
            refreshStatusSnapshot();
            return START_STICKY;
        }

        if (startupState == ServiceStartupState.WAITING_FOR_PERMISSION) {
            transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
        }

        if (!runtimeStarted && !runtimeStartInProgress) {
            scheduleGrpcStartup(0L);
        } else {
            updateForegroundNotification();
        }

        refreshStatusSnapshot();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        logger.info(this, "service_destroy", "FTMSService destroyed");
        destroyed = true;

        unregisterBluetoothStateReceiver();

        synchronized (startupLock) {
            if (startupExecutor != null) {
                startupExecutor.shutdownNow();
            }
        }

        stopRuntimeComponents();
        if (grpc != null) {
            grpc.shutdown();
        }

        super.onDestroy();
    }

    @Override
    public void onGrpcBackendUnavailable(String source, Throwable error) {
        if (Looper.myLooper() != handler.getLooper()) {
            handler.post(() -> onGrpcBackendUnavailable(source, error));
            return;
        }
        if (destroyed) return;
        boolean bleExposed = isBleExposed();
        boolean dirconExposed = isDirconExposed();

        logger.info(this, "backend_unavailable", "GlassOS backend became unavailable via " + source + "; retrying");
        recordGrpcUnavailableIfNeeded(
                startupState == ServiceStartupState.RUNNING ? "running_disconnect" : "waiting_for_grpc",
                source,
                error,
                0,
                bleExposed,
                dirconExposed
        );

        stopRuntimeComponents();
        backendState = ServiceStatusSnapshot.BackendState.RETRYING;
        transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
        scheduleGrpcRetry();
        refreshStatusSnapshot();
    }

    static long getGrpcRetryDelayMs(int retryCount) {
        if (retryCount <= 0) {
            return 1000L;
        }
        if (retryCount == 1) {
            return 2000L;
        }
        if (retryCount == 2) {
            return 5000L;
        }
        return 10_000L;
    }

    // --- Foreground Notification ---

    private void startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "FTMS BLE Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            notificationManager.createNotificationChannel(channel);
        }

        startForeground(NOTIFICATION_ID, buildForegroundNotification());
    }

    private void updateForegroundNotification() {
        if (notificationManager != null) {
            notificationManager.notify(NOTIFICATION_ID, buildForegroundNotification());
        }
    }

    private Notification buildForegroundNotification() {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_background)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getNotificationText())
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private String getNotificationText() {
        if (backendState == ServiceStatusSnapshot.BackendState.READY
                && bleState == ServiceStatusSnapshot.BleState.ERROR) {
            return "Bluetooth peripheral failed. Open NordicFTMS for details.";
        }
        switch (startupState) {
            case WAITING_FOR_PERMISSION:
                return "Open NordicFTMS to grant Bluetooth access.";
            case WAITING_FOR_GRPC:
                return backendState == ServiceStatusSnapshot.BackendState.RETRYING
                        ? "Trying to reconnect to the treadmill backend."
                        : "Waiting for the treadmill backend to become ready.";
            case WAITING_FOR_BLUETOOTH:
                return "Waiting for the Bluetooth peripheral to start.";
            case RUNNING:
            default:
                return "NordicFTMS is running. Open the app for live status.";
        }
    }

    // --- Startup / Recovery ---

    private void scheduleGrpcStartup(long delayMs) {
        synchronized (startupLock) {
            if (destroyed || backendRetryRequested || startupExecutor == null || startupTaskScheduled) {
                return;
            }

            if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
                grpcRetryCount = 0;
                bleState = ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;
                transitionToState(ServiceStartupState.WAITING_FOR_PERMISSION);
                refreshStatusSnapshot();
                return;
            }

            startupTaskScheduled = true;
            backendState = delayMs > 0L
                    ? ServiceStatusSnapshot.BackendState.RETRYING
                    : ServiceStatusSnapshot.BackendState.CONNECTING;
            transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
            startupFuture = startupExecutor.schedule(() -> {
                synchronized (startupLock) {
                    startupTaskScheduled = false;
                    startupFuture = null;
                }
                attemptGrpcStartup();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
        refreshStatusSnapshot();
    }

    private void scheduleGrpcRetry() {
        synchronized (startupLock) {
            if (destroyed || backendRetryRequested || startupExecutor == null || startupTaskScheduled) {
                return;
            }

            if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
                grpcRetryCount = 0;
                bleState = ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;
                transitionToState(ServiceStartupState.WAITING_FOR_PERMISSION);
                refreshStatusSnapshot();
                return;
            }

            long delayMs = getGrpcRetryDelayMs(grpcRetryCount);
            grpcRetryCount++;
            startupTaskScheduled = true;
            backendState = ServiceStatusSnapshot.BackendState.RETRYING;
            transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
            startupFuture = startupExecutor.schedule(() -> {
                synchronized (startupLock) {
                    startupTaskScheduled = false;
                    startupFuture = null;
                }
                attemptGrpcStartup();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
        refreshStatusSnapshot();
    }

    private void attemptGrpcStartup() {
        if (destroyed) {
            return;
        }

        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions("grpc_startup_attempt");
            return;
        }

        backendState = ServiceStatusSnapshot.BackendState.CONNECTING;
        transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
        refreshStatusSnapshot();

        int attemptNumber;
        synchronized (startupLock) {
            attemptNumber = grpcRetryCount + 1;
        }

        boolean connected = grpc.connect();
        if (destroyed || backendRetryRequested) {
            return;
        }
        if (!connected) {
            backendState = ServiceStatusSnapshot.BackendState.RETRYING;
            recordGrpcUnavailableIfNeeded(
                    "initial_connect",
                    grpc.getLastConnectionErrorSource(),
                    grpc.getLastConnectionError(),
                    attemptNumber,
                    false,
                    false
            );
            scheduleGrpcRetry();
            return;
        }

        synchronized (startupLock) {
            grpcRetryCount = 0;
        }

        backendState = ServiceStatusSnapshot.BackendState.READY;
        grpc.startSubscriptions();
        handler.post(this::startRuntimeComponents);
        refreshStatusSnapshot();
    }

    private void startRuntimeComponents() {
        if (destroyed || backendRetryRequested || grpc == null || !grpc.isConnected()) {
            return;
        }

        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions("runtime_start");
            return;
        }

        if (runtimeStarted) {
            backendState = ServiceStatusSnapshot.BackendState.READY;
            bleState = ServiceStatusSnapshot.BleState.ACTIVE;
            transitionToState(ServiceStartupState.RUNNING);
            clearRecoveredStatusError();
            refreshStatusSnapshot();
            return;
        }

        if (runtimeStartInProgress) {
            backendState = ServiceStatusSnapshot.BackendState.READY;
            bleState = ServiceStatusSnapshot.BleState.STARTING;
            transitionToState(ServiceStartupState.WAITING_FOR_BLUETOOTH);
            return;
        }

        runtimeStartInProgress = true;
        advertisingStartup = new BleAdvertisingStartup();
        publishBluetoothStartup();
        bleState = ServiceStatusSnapshot.BleState.STARTING;
        transitionToState(ServiceStartupState.WAITING_FOR_BLUETOOTH);

        if (!setupGattServer()) {
            runtimeStartInProgress = false;
            advertisingStartup.outcome("registration could not start");
            publishBluetoothStartup();
            bleState = ServiceStatusSnapshot.BleState.ERROR;
            updateForegroundNotification();
            refreshStatusSnapshot();
            return;
        }
    }

    private void completeRuntimeStartup(long generation) {
        if (!isBluetoothStartupActive(generation)) {
            return;
        }

        if (destroyed || grpc == null || !grpc.isConnected()) {
            stopRuntimeComponents();
            return;
        }

        dirconServer = new DirconServer(this, grpc, this);
        dirconServer.start();
        updateDirconStatus(
                dirconServer.isTreadmillProfileActive()
                        ? ServiceStatusSnapshot.DirconProfile.KICKR_RUN
                        : ServiceStatusSnapshot.DirconProfile.GENERIC,
                dirconServer.getCurrentServiceName()
        );

        startNotificationLoop();

        runtimeStarted = true;
        runtimeStartInProgress = false;
        backendState = ServiceStatusSnapshot.BackendState.READY;
        bleState = ServiceStatusSnapshot.BleState.ACTIVE;
        transitionToState(ServiceStartupState.RUNNING);
        clearRecoveredStatusError();
        logger.info(this, "runtime_ready", "FTMS runtime is ready");
        refreshStatusSnapshot();
    }

    private boolean isBluetoothStartupActive(long generation) {
        return runtimeStartInProgress
                && gattServer != null
                && gattRegistrationCoordinator.isCurrent(generation);
    }

    private void publishBluetoothStartup() {
        String summary = advertisingStartup.summary();
        NordicFtmsStatusStore.getInstance().update(snapshot -> snapshot.bluetoothStartupSummary = summary);
    }

    private void failBluetoothStartup(long generation, String eventName, String message) {
        failBluetoothStartup(generation, eventName, message, null);
    }

    private void failBluetoothStartup(long generation, String eventName, String message, Throwable error) {
        if (!isBluetoothStartupActive(generation)) {
            return;
        }

        runtimeStartInProgress = false;
        stopAdvertising();
        closeGattServer();
        String failure = eventName;
        if (error != null) {
            failure += " (" + error.getClass().getSimpleName() + ")";
        } else if ("advertising_start_failure".equals(eventName)) {
            failure = message; // Preserve the callback code even if a later warning replaces Last error.
        }
        advertisingStartup.outcome(failure);
        publishBluetoothStartup();
        bleState = ServiceStatusSnapshot.BleState.ERROR;
        updateForegroundNotification();
        refreshStatusSnapshot();
        // Publish the cause last so cleanup warnings cannot replace it in Troubleshooting.
        if (error == null) {
            logger.warn(this, eventName, message);
        } else {
            logger.error(this, eventName, message, error);
        }
        SentryDiagnostics.recordBluetoothStartupFailure(eventName, message, advertisingStartup.summary());
    }

    private void stopRuntimeComponents() {
        runtimeStarted = false;
        runtimeStartInProgress = false;
        controlGranted = false;
        ftmsControlDevice = null;
        subscriptions.clear();

        stopNotificationLoop();
        stopAdvertising();
        closeGattServer();
        bleState = BluetoothPermissionGate.hasRequiredPermissions(this)
                ? ServiceStatusSnapshot.BleState.STOPPED
                : ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;

        if (dirconServer != null) {
            dirconServer.stop();
            dirconServer = null;
        }
        dirconProfile = ServiceStatusSnapshot.DirconProfile.DISABLED;
        dirconServiceName = "Unavailable";
        refreshStatusSnapshot();
    }

    private void handleMissingPermissions(String source) {
        if (Looper.myLooper() != handler.getLooper()) {
            handler.post(() -> handleMissingPermissions(source));
            return;
        }
        boolean bleExposed = isBleExposed();
        boolean dirconExposed = isDirconExposed();

        logger.warn(
                this,
                "bluetooth_permissions_missing",
                "Bluetooth permissions missing during " + source + ": "
                        + BluetoothPermissionGate.describeMissingPermissions(this)
        );

        recordMissingPermissionsIfNeeded(source, bleExposed, dirconExposed);
        stopRuntimeComponents();
        if (grpc != null) {
            grpc.disconnect();
        }
        synchronized (startupLock) {
            cancelPendingStartupLocked();
            grpcRetryCount = 0;
        }
        backendState = ServiceStatusSnapshot.BackendState.DISCONNECTED;
        bleState = ServiceStatusSnapshot.BleState.WAITING_FOR_PERMISSION;
        transitionToState(ServiceStartupState.WAITING_FOR_PERMISSION);
        refreshStatusSnapshot();
    }

    private void transitionToState(ServiceStartupState newState) {
        if (startupState == newState) {
            updateForegroundNotification();
            refreshStatusSnapshot();
            return;
        }

        startupState = newState;
        updateForegroundNotification();
        refreshStatusSnapshot();
    }

    private void recordGrpcUnavailableIfNeeded(
            String startupPhase,
            String source,
            Throwable error,
            int attempt,
            boolean bleExposed,
            boolean dirconExposed
    ) {
        SupportDiagnostics.request(this, "backend_unavailable", false);
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackendReportAtMs < BACKEND_REPORT_THROTTLE_MS) {
            return;
        }

        lastBackendReportAtMs = now;
        SentryDiagnostics.recordGrpcBackendUnavailable(
                startupPhase,
                source,
                error,
                attempt,
                bleExposed,
                dirconExposed
        );
    }

    private void recordMissingPermissionsIfNeeded(String source, boolean bleExposed, boolean dirconExposed) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastPermissionReportAtMs < BACKEND_REPORT_THROTTLE_MS) {
            return;
        }

        lastPermissionReportAtMs = now;
        SentryDiagnostics.recordMissingBluetoothPermissions(
                "waiting_for_permission",
                source,
                BluetoothPermissionGate.describeMissingPermissions(this),
                bleExposed,
                dirconExposed
        );
    }

    private boolean isBleExposed() {
        return gattServer != null || advertiser != null;
    }

    private boolean isDirconExposed() {
        return dirconServer != null;
    }

    private void forceBackendRetry(String source) {
        logger.info(this, "manual_backend_retry", "Manual backend retry requested from " + source);
        synchronized (startupLock) {
            if (destroyed || backendRetryRequested || startupExecutor == null) return;
            backendRetryRequested = true;
            cancelPendingStartupLocked();
            grpcRetryCount = 0;
        }
        stopRuntimeComponents();
        backendState = ServiceStatusSnapshot.BackendState.RETRYING;
        transitionToState(ServiceStartupState.WAITING_FOR_GRPC);
        // connect() is synchronized and may spend several RPC deadlines waiting
        // for GlassOS. Never wait for its monitor on the UI thread.
        startupExecutor.execute(() -> {
            if (grpc != null) grpc.disconnect();
            backendRetryRequested = false;
            if (!destroyed) scheduleGrpcStartup(0L);
        });
    }

    private void restartBluetoothPeripheral(String source) {
        logger.info(this, "manual_bluetooth_restart", "Manual Bluetooth restart requested from " + source);
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions(source);
            return;
        }
        stopRuntimeComponents();
        if (grpc != null && grpc.isConnected()) {
            handler.post(this::startRuntimeComponents);
        } else {
            forceBackendRetry(source);
        }
    }

    // --- Bluetooth Adapter State ---

    private void registerBluetoothStateReceiver() {
        bluetoothStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_OFF) {
                    logger.warn(FTMSService.this, "bluetooth_adapter_off",
                            "Bluetooth adapter turned off; tearing down BLE components");
                    stopRuntimeComponents();
                    if (backendState == ServiceStatusSnapshot.BackendState.READY) {
                        transitionToState(ServiceStartupState.WAITING_FOR_BLUETOOTH);
                    }
                } else if (state == BluetoothAdapter.STATE_ON) {
                    logger.info(FTMSService.this, "bluetooth_adapter_on",
                            "Bluetooth adapter turned on; restarting");
                    if (BluetoothPermissionGate.hasRequiredPermissions(FTMSService.this)) {
                        if (grpc != null && grpc.isConnected()) {
                            handler.post(() -> startRuntimeComponents());
                        } else {
                            forceBackendRetry("bluetooth_adapter_on");
                        }
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        registerReceiver(bluetoothStateReceiver, filter);
    }

    private void unregisterBluetoothStateReceiver() {
        if (bluetoothStateReceiver != null) {
            try {
                unregisterReceiver(bluetoothStateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            bluetoothStateReceiver = null;
        }
    }

    private void handlePreferencesChanged() {
        NordicFtmsPreferences.syncStatusSnapshot(this);
        if (dirconServer != null) {
            dirconServer.refreshProfileNow();
            updateDirconStatus(
                    dirconServer.isTreadmillProfileActive()
                            ? ServiceStatusSnapshot.DirconProfile.KICKR_RUN
                            : ServiceStatusSnapshot.DirconProfile.GENERIC,
                    dirconServer.getCurrentServiceName()
            );
        }
        refreshStatusSnapshot();
    }

    private void refreshStatusSnapshot() {
        NordicFtmsPreferences.syncStatusSnapshot(this);
        final ServiceStatusSnapshot.BluetoothPermissionState permissionState =
                BluetoothPermissionGate.getPermissionState(this);
        final int reconnectAttempt = grpcRetryCount;
        final ServiceStatusSnapshot.ConsoleSummary consoleSummary = new ServiceStatusSnapshot.ConsoleSummary();
        if (grpc != null && grpc.getConsoleInfo() != null) {
            consoleSummary.applyConsoleInfo(grpc.getConsoleInfo());
        }

        NordicFtmsStatusStore.getInstance().update(snapshot -> {
            snapshot.serviceState = startupState;
            snapshot.bluetoothPermissionState = permissionState;
            snapshot.bleState = bleState;
            snapshot.backendState = backendState;
            snapshot.dirconProfile = dirconProfile;
            snapshot.advertisedFtmsName = bleState != ServiceStatusSnapshot.BleState.ACTIVE
                    ? "Not advertising"
                    : advertisingWithName ? BleAdvertisingStartup.DEVICE_NAME : "Unnamed (FTMS 0x1826)";
            snapshot.dirconServiceName = dirconServiceName;
            snapshot.reconnectAttempt = reconnectAttempt;
            snapshot.consoleSummary = consoleSummary;
            if (grpc != null) {
                snapshot.liveMetrics.speedKph = grpc.getLastSpeedKph();
                snapshot.liveMetrics.inclinePercent = grpc.getLastInclinePercent();
                snapshot.liveMetrics.distanceKm = grpc.getLastDistanceKm();
                snapshot.liveMetrics.resistance = grpc.getLastResistance();
                snapshot.liveMetrics.cadenceRpm = grpc.getLastCadenceRpm();
                snapshot.liveMetrics.watts = grpc.getLastWatts();
            }
        });
    }

    private void clearRecoveredStatusError() {
        if (startupState == ServiceStartupState.RUNNING
                && backendState == ServiceStatusSnapshot.BackendState.READY
                && bleState == ServiceStatusSnapshot.BleState.ACTIVE) {
            NordicFtmsStatusStore.getInstance().clearLastError();
        }
    }

    void onDirconAdvertisementUpdated(boolean treadmillProfile, String serviceName) {
        updateDirconStatus(
                treadmillProfile
                        ? ServiceStatusSnapshot.DirconProfile.KICKR_RUN
                        : ServiceStatusSnapshot.DirconProfile.GENERIC,
                serviceName
        );
    }

    private void updateDirconStatus(
            ServiceStatusSnapshot.DirconProfile newProfile,
            String newServiceName
    ) {
        dirconProfile = newProfile;
        dirconServiceName = newServiceName == null || newServiceName.isEmpty()
                ? "Unavailable"
                : newServiceName;
        refreshStatusSnapshot();
    }

    private void cancelPendingStartupLocked() {
        startupTaskScheduled = false;
        if (startupFuture != null) {
            startupFuture.cancel(false);
            startupFuture = null;
        }
    }

    // --- GATT Server ---

    private boolean setupGattServer() {
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            logger.warn(this, "gatt_permissions_missing", "Skipping GATT server setup because Bluetooth permissions are missing");
            return false;
        }

        BluetoothAdapter adapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            logger.warn(this, "bluetooth_unavailable", "Bluetooth not available or not enabled");
            return false;
        }

        closeGattServer();

        gattServicesToRegister.clear();
        List<UUID> serviceUuids = new ArrayList<>();
        treadmillDataCharacteristic = null;
        indoorBikeDataCharacteristic = null;
        controlPointCharacteristic = null;
        machineStatusCharacteristic = null;
        peripheralIdentity = null;
        try {
            peripheralIdentity = PeripheralIdentity.loadOrCreate(getNoBackupFilesDir());
        } catch (java.io.IOException e) {
            logger.error(this, "peripheral_identity_error", "Cannot load a persistent Bluetooth identity", e);
            return false;
        }

        BluetoothGattService ftmsService = new BluetoothGattService(
                FTMS_SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
        );

        BluetoothGattCharacteristic featureChar = new BluetoothGattCharacteristic(
                FITNESS_MACHINE_FEATURE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
        );
        ftmsService.addCharacteristic(featureChar);

        treadmillDataCharacteristic = new BluetoothGattCharacteristic(
                TREADMILL_DATA_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
        );
        treadmillDataCharacteristic.addDescriptor(createCCCD());
        ftmsService.addCharacteristic(treadmillDataCharacteristic);

        indoorBikeDataCharacteristic = new BluetoothGattCharacteristic(
                INDOOR_BIKE_DATA_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
        );
        indoorBikeDataCharacteristic.addDescriptor(createCCCD());
        ftmsService.addCharacteristic(indoorBikeDataCharacteristic);

        controlPointCharacteristic = new BluetoothGattCharacteristic(
                CONTROL_POINT_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_INDICATE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
        );
        controlPointCharacteristic.addDescriptor(createCCCD());
        ftmsService.addCharacteristic(controlPointCharacteristic);

        machineStatusCharacteristic = new BluetoothGattCharacteristic(
                MACHINE_STATUS_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
        );
        machineStatusCharacteristic.addDescriptor(createCCCD());
        ftmsService.addCharacteristic(machineStatusCharacteristic);

        BluetoothGattCharacteristic speedRangeChar = new BluetoothGattCharacteristic(
                SUPPORTED_SPEED_RANGE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
        );
        ftmsService.addCharacteristic(speedRangeChar);

        BluetoothGattCharacteristic inclinationRangeChar = new BluetoothGattCharacteristic(
                SUPPORTED_INCLINATION_RANGE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
        );
        ftmsService.addCharacteristic(inclinationRangeChar);

        BluetoothGattCharacteristic resistanceRangeChar = new BluetoothGattCharacteristic(
                SUPPORTED_RESISTANCE_RANGE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
        );
        ftmsService.addCharacteristic(resistanceRangeChar);

        BluetoothGattService identityService = new BluetoothGattService(
                PeripheralIdentity.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        identityService.addCharacteristic(new BluetoothGattCharacteristic(
                PeripheralIdentity.CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ));

        gattServicesToRegister.put(ftmsService.getUuid(), ftmsService);
        gattServicesToRegister.put(identityService.getUuid(), identityService);
        serviceUuids.add(ftmsService.getUuid());
        serviceUuids.add(identityService.getUuid());
        rscMeasurementCharacteristic = null;
        rscControlPointCharacteristic = null;
        if (grpc != null && grpc.isTreadmillDevice()) {
            BluetoothGattService rscService = new BluetoothGattService(
                    RunningSpeedCadence.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            rscMeasurementCharacteristic = new BluetoothGattCharacteristic(
                    RunningSpeedCadence.MEASUREMENT_UUID,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0);
            rscMeasurementCharacteristic.addDescriptor(createCCCD());
            rscService.addCharacteristic(rscMeasurementCharacteristic);
            rscService.addCharacteristic(new BluetoothGattCharacteristic(
                    RunningSpeedCadence.FEATURE_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ));
            rscControlPointCharacteristic = new BluetoothGattCharacteristic(
                    RunningSpeedCadence.CONTROL_POINT_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_INDICATE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            rscControlPointCharacteristic.addDescriptor(createCCCD());
            rscService.addCharacteristic(rscControlPointCharacteristic);
            gattServicesToRegister.put(rscService.getUuid(), rscService);
            serviceUuids.add(rscService.getUuid());
        }
        long generation = gattRegistrationCoordinator.begin(serviceUuids);
        gattGeneration = generation;

        gattServer = openGattServerSafely(createGattServerCallback(generation));
        if (gattServer == null) {
            gattRegistrationCoordinator.invalidate();
            gattServicesToRegister.clear();
            return false;
        }

        if (!registerNextGattService(generation)) {
            closeGattServer();
            return false;
        }
        logger.info(this, "gatt_registration_started",
                "GATT service registration started; services=" + serviceUuids);
        return true;
    }

    private boolean registerNextGattService(long generation) {
        if (!isBluetoothStartupActive(generation)) {
            return false;
        }

        UUID serviceUuid = gattRegistrationCoordinator.claimNext(generation);
        if (serviceUuid == null) {
            logger.warn(this, "gatt_registration_sequence_error",
                    "No GATT service was available to register");
            return false;
        }

        BluetoothGattService service = gattServicesToRegister.get(serviceUuid);
        if (service == null) {
            logger.warn(this, "gatt_registration_service_missing",
                    "Missing GATT service definition for " + serviceUuid);
            return false;
        }

        logger.info(this, "gatt_service_add_requested",
                "Requesting GATT service registration for " + serviceUuid);
        if (!addGattServiceSafely(service)) {
            gattRegistrationCoordinator.complete(generation, serviceUuid, false);
            return false;
        }
        scheduleGattRegistrationTimeout(generation, serviceUuid);
        return true;
    }

    private void handleGattServiceAdded(
            long generation,
            int status,
            UUID serviceUuid
    ) {
        UUID expectedServiceUuid =
                gattRegistrationCoordinator.getInFlightServiceUuid(generation);
        GattServiceRegistrationCoordinator.CompletionResult result =
                gattRegistrationCoordinator.complete(
                        generation,
                        serviceUuid,
                        status == BluetoothGatt.GATT_SUCCESS
                );

        if (result == GattServiceRegistrationCoordinator.CompletionResult.STALE) {
            logger.debug(this, "gatt_service_added_stale",
                    "Ignoring stale GATT service callback for " + serviceUuid);
            return;
        }
        cancelGattRegistrationTimeout();

        if (result == GattServiceRegistrationCoordinator.CompletionResult.UNEXPECTED
                || result == GattServiceRegistrationCoordinator.CompletionResult.MISMATCH) {
            failBluetoothStartup(
                    generation,
                    "gatt_service_added_unexpected",
                    "Unexpected GATT service callback: expected=" + expectedServiceUuid
                            + " actual=" + serviceUuid
                            + " status=" + status
            );
            return;
        }

        if (result == GattServiceRegistrationCoordinator.CompletionResult.FAILED) {
            failBluetoothStartup(
                    generation,
                    "gatt_service_add_failure",
                    "Android failed to register GATT service " + serviceUuid
                            + " with status " + status
            );
            return;
        }

        logger.info(this, "gatt_service_added",
                "GATT service registered successfully: " + serviceUuid);

        if (result == GattServiceRegistrationCoordinator.CompletionResult.NEXT) {
            if (!registerNextGattService(generation)) {
                failBluetoothStartup(
                        generation,
                        "gatt_service_add_request_failed",
                        "Failed to request registration of the next GATT service"
                );
            }
            return;
        }

        gattServicesToRegister.clear();
        advertisingStartup.gattReady(rscMeasurementCharacteristic != null);
        logger.info(this, "gatt_ready", "All GATT services registered successfully");
        startAdvertising(generation, 0);
    }

    private BluetoothGattDescriptor createCCCD() {
        BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE
        );
        cccd.setValue(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
        return cccd;
    }

    private BluetoothGattServerCallback createGattServerCallback(long generation) {
        return new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            UUID serviceUuid = service != null ? service.getUuid() : null;
            handler.post(() -> handleGattServiceAdded(generation, status, serviceUuid));
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (!gattRegistrationCoordinator.isCurrent(generation)) {
                return;
            }
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                logger.info(FTMSService.this, "ble_device_connected", "Device connected: " + safeDeviceLabel(device));
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                logger.info(FTMSService.this, "ble_device_disconnected", "Device disconnected: " + safeDeviceLabel(device));
                subscriptions.remove(device);
                rscProceduresInProgress.remove(device);
                pendingSpeedWrites.remove(device);
                handler.post(() -> {
                    if (!gattRegistrationCoordinator.isCurrent(generation)) return;
                    if (notificationQueue.remove(device)) cancelNotificationTimeout();
                    drainNotificationQueue();
                });
                // An RSC client disconnect must not revoke an FTMS app's control.
                if (device.equals(ftmsControlDevice)) {
                    controlGranted = false;
                    ftmsControlDevice = null;
                }
            }
            refreshStatusSnapshot();
        }

        @Override
        public void onCharacteristicReadRequest(
                BluetoothDevice device,
                int requestId,
                int offset,
                BluetoothGattCharacteristic characteristic
        ) {
            if (!gattRegistrationCoordinator.isCurrent(generation)) {
                return;
            }
            if (gattServer == null) {
                return;
            }

            UUID uuid = characteristic.getUuid();

            if (uuid.equals(PeripheralIdentity.CHARACTERISTIC_UUID)) {
                byte[] value = peripheralIdentity;
                if (value == null || offset < 0 || offset > value.length) {
                    sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                } else {
                    sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                            Arrays.copyOfRange(value, offset, value.length));
                }
            } else if (uuid.equals(RunningSpeedCadence.FEATURE_UUID)) {
                sendReadResponse(device, requestId, offset, RunningSpeedCadence.featureValue());
            } else if (uuid.equals(FITNESS_MACHINE_FEATURE_UUID)) {
                byte[] value = buildFeatureValue();
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                        Arrays.copyOfRange(value, offset, value.length));

            } else if (uuid.equals(SUPPORTED_SPEED_RANGE_UUID)) {
                byte[] value = new byte[6];
                int minSpeed = (int) (getMinSpeedKph() * 100);
                int maxSpeed = (int) (getMaxSpeedKph() * 100);
                writeUint16LE(value, 0, minSpeed);
                writeUint16LE(value, 2, maxSpeed);
                writeUint16LE(value, 4, 10);
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                        Arrays.copyOfRange(value, offset, value.length));

            } else if (uuid.equals(SUPPORTED_INCLINATION_RANGE_UUID)) {
                byte[] value = new byte[6];
                int minIncline = (int) (getMinInclinePercent() * 10);
                int maxIncline = (int) (getMaxInclinePercent() * 10);
                writeInt16LE(value, 0, minIncline);
                writeInt16LE(value, 2, maxIncline);
                writeUint16LE(value, 4, 5);
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                        Arrays.copyOfRange(value, offset, value.length));

            } else if (uuid.equals(SUPPORTED_RESISTANCE_RANGE_UUID)) {
                byte[] value = new byte[6];
                int minRes = (int) (getMinResistance() * 10);
                int maxRes = (int) (getMaxResistance() * 10);
                writeUint16LE(value, 0, minRes);
                writeUint16LE(value, 2, maxRes);
                writeUint16LE(value, 4, 10);
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                        Arrays.copyOfRange(value, offset, value.length));

            } else {
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onCharacteristicWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattCharacteristic characteristic,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value
        ) {
            if (!gattRegistrationCoordinator.isCurrent(generation)) {
                return;
            }
            if (gattServer == null) {
                return;
            }

            if (characteristic.getUuid().equals(RunningSpeedCadence.CONTROL_POINT_UUID)) {
                handleRscControlPointWrite(device, requestId, preparedWrite, responseNeeded, offset, value);
            } else if (characteristic.getUuid().equals(CONTROL_POINT_UUID)) {
                if (pendingSpeedWrites.containsKey(device)) {
                    if (responseNeeded) {
                        sendGattResponseSafely(device, requestId, GATT_PROCEDURE_ALREADY_IN_PROGRESS, 0, null);
                    }
                    return;
                }
                if (value != null && value.length > 0 && value[0] == OP_SET_TARGET_SPEED) {
                    handleFtmsSpeedWrite(device, requestId, responseNeeded, value, generation);
                    return;
                }
                byte[] response = handleControlPoint(value);
                if (controlGranted && value != null && value.length > 0 && value[0] == OP_REQUEST_CONTROL) {
                    ftmsControlDevice = device;
                }
                if (responseNeeded) {
                    sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
                }
                queueNotification(device, controlPointCharacteristic, response, true);
            } else if (responseNeeded) {
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onDescriptorReadRequest(
                BluetoothDevice device,
                int requestId,
                int offset,
                BluetoothGattDescriptor descriptor
        ) {
            if (!gattRegistrationCoordinator.isCurrent(generation)) {
                return;
            }
            if (gattServer == null) {
                return;
            }

            if (descriptor.getUuid().equals(CCCD_UUID)) {
                int configuration = subscriptions.get(device, descriptor.getCharacteristic().getUuid());
                sendReadResponse(device, requestId, offset, new byte[]{(byte) configuration, 0});
            } else {
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onDescriptorWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattDescriptor descriptor,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value
        ) {
            if (!gattRegistrationCoordinator.isCurrent(generation)) {
                return;
            }
            if (gattServer == null) {
                return;
            }

            if (descriptor.getUuid().equals(CCCD_UUID)) {
                int status = validateCccdWrite(descriptor.getCharacteristic(), preparedWrite, offset, value);
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    int configuration = readUint16LE(value, 0);
                    subscriptions.set(device, descriptor.getCharacteristic().getUuid(), configuration);
                    logger.info(FTMSService.this, "ble_subscription_changed",
                            "Device " + safeDeviceLabel(device) + " characteristic="
                                    + descriptor.getCharacteristic().getUuid() + " cccd=" + configuration);
                }
                if (responseNeeded) {
                    sendGattResponseSafely(device, requestId, status, offset, null);
                }
            } else if (responseNeeded) {
                sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            handler.post(() -> {
                if (!gattRegistrationCoordinator.isCurrent(generation)) return;
                GattNotificationQueue.Notification<BluetoothDevice> sent = notificationQueue.complete(device);
                if (sent == null) return;
                cancelNotificationTimeout();
                if (sent.characteristic.equals(RunningSpeedCadence.CONTROL_POINT_UUID)) {
                    rscProceduresInProgress.remove(device);
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    logger.warn(FTMSService.this, "ble_notification_failed",
                            "Notification failed for " + sent.characteristic + " status=" + status);
                }
                drainNotificationQueue();
            });
        }
        };
    }

    private void sendReadResponse(BluetoothDevice device, int requestId, int offset, byte[] value) {
        if (offset < 0 || offset > value.length) {
            sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
        } else {
            sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                    Arrays.copyOfRange(value, offset, value.length));
        }
    }

    private int validateCccdWrite(BluetoothGattCharacteristic characteristic,
            boolean preparedWrite, int offset, byte[] value) {
        if (preparedWrite) return BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED;
        if (offset != 0) return BluetoothGatt.GATT_INVALID_OFFSET;
        if (value == null || value.length != 2) return BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH;
        int configuration = readUint16LE(value, 0);
        int properties = characteristic.getProperties();
        if (configuration == GattSubscriptions.DISABLED
                || (configuration == GattSubscriptions.NOTIFICATIONS
                && (properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                || (configuration == GattSubscriptions.INDICATIONS
                && (properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)) {
            return BluetoothGatt.GATT_SUCCESS;
        }
        return BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED;
    }

    private void handleRscControlPointWrite(BluetoothDevice device, int requestId,
            boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
        int status = BluetoothGatt.GATT_SUCCESS;
        if (preparedWrite) status = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED;
        else if (offset != 0) status = BluetoothGatt.GATT_INVALID_OFFSET;
        else if (value == null || value.length == 0) status = BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH;
        else if (subscriptions.get(device, RunningSpeedCadence.CONTROL_POINT_UUID)
                != GattSubscriptions.INDICATIONS) status = 0x81;
        else if (!rscProceduresInProgress.add(device)) status = 0x80;
        if (responseNeeded) sendGattResponseSafely(device, requestId, status, offset, null);
        if (status != BluetoothGatt.GATT_SUCCESS) return;
        byte[] response = runningSpeedCadence.controlPointResponse(value,
                grpc != null ? grpc.getCurrentDistanceKm() : Double.NaN);
        queueNotification(device, rscControlPointCharacteristic, response, true);
    }

    public void setFtmsTargetIncline(double incline) {
        long nowMs = SystemClock.elapsedRealtime();
        inclineCommandTracker.setTargetIncline(incline, nowMs);
        logger.trace(this, "tracker_command_ftms",
                String.format(java.util.Locale.US,
                        "incline=%.2f%% pending=%d oldestAgeMs=%d",
                        incline,
                        inclineCommandTracker.getPendingCount(),
                        inclineCommandTracker.getOldestPendingAgeMs(nowMs)));
    }

    // --- Control Point ---

    private void handleFtmsSpeedWrite(BluetoothDevice device, int requestId, boolean responseNeeded,
            byte[] value, long generation) {
        Object request = new Object();
        if (pendingSpeedWrites.putIfAbsent(device, request) != null) {
            if (responseNeeded) {
                sendGattResponseSafely(device, requestId, GATT_PROCEDURE_ALREADY_IN_PROGRESS, 0, null);
            }
            return;
        }
        if (responseNeeded) {
            sendGattResponseSafely(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
        }

        GrpcControlService backend = grpc;
        if (!controlGranted) {
            finishFtmsSpeedWrite(device, generation, request, RESULT_CONTROL_NOT_PERMITTED);
        } else if (value.length < 3) {
            finishFtmsSpeedWrite(device, generation, request, RESULT_NOT_SUPPORTED);
        } else if (backend == null) {
            finishFtmsSpeedWrite(device, generation, request, RESULT_OPERATION_FAILED);
        } else {
            double speedKmh = readUint16LE(value, 1) / 100.0;
            logger.info(this, "set_target_speed", "Set target speed: " + speedKmh + " km/h (via gRPC)");
            backend.setSpeed(speedKmh, accepted -> finishFtmsSpeedWrite(device, generation, request,
                    accepted ? RESULT_SUCCESS : RESULT_OPERATION_FAILED));
        }
    }

    private void finishFtmsSpeedWrite(BluetoothDevice device, long generation, Object request, byte result) {
        handler.post(() -> {
            if (!gattRegistrationCoordinator.isCurrent(generation)
                    || !pendingSpeedWrites.remove(device, request)) return;
            byte[] response = {OP_RESPONSE_CODE, OP_SET_TARGET_SPEED, result};
            notificationQueue.enqueue(device, CONTROL_POINT_UUID, response, true);
            drainNotificationQueue();
        });
    }

    private byte[] handleControlPoint(byte[] value) {
        if (value == null || value.length < 1) {
            return new byte[]{OP_RESPONSE_CODE, 0x00, RESULT_NOT_SUPPORTED};
        }

        byte opcode = value[0];
        logger.info(this, "control_point_opcode", "Control Point opcode: 0x" + String.format("%02X", opcode));

        switch (opcode) {
            case OP_REQUEST_CONTROL:
                controlGranted = true;
                logger.info(this, "control_granted", "Control granted");
                return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_SUCCESS};

            case OP_RESET:
                controlGranted = false;
                logger.info(this, "control_reset", "Reset received");
                return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_SUCCESS};

            case OP_SET_TARGET_INCLINATION:
                if (!controlGranted) {
                    return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_CONTROL_NOT_PERMITTED};
                }
                if (value.length >= 3) {
                    int inclRaw = readInt16LE(value, 1);
                    double inclination = inclRaw / 10.0;
                    logger.info(this, "set_target_incline", "Set target inclination: " + inclination + "% (via gRPC)");
                    setFtmsTargetIncline(inclination);
                    if (dirconServer != null) {
                        dirconServer.setFtmsTargetIncline(inclination);
                    }
                    if (grpc != null) {
                        grpc.setIncline(inclination);
                    }
                    return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_SUCCESS};
                }
                return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_NOT_SUPPORTED};

            case OP_SET_TARGET_RESISTANCE:
                if (!controlGranted) {
                    return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_CONTROL_NOT_PERMITTED};
                }
                if (value.length >= 2) {
                    int resRaw = value[1] & 0xFF;
                    double resistance = resRaw / 10.0;
                    logger.info(this, "set_target_resistance", "Set target resistance: " + resistance + " (via gRPC)");
                    if (grpc != null) {
                        grpc.setResistance(resistance);
                    }
                    return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_SUCCESS};
                }
                return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_NOT_SUPPORTED};

            default:
                logger.warn(this, "unsupported_control_opcode", "Unsupported opcode: 0x" + String.format("%02X", opcode));
                return new byte[]{OP_RESPONSE_CODE, opcode, RESULT_NOT_SUPPORTED};
        }
    }

    // --- Feature Value ---

    private byte[] buildFeatureValue() {
        byte[] value = new byte[8];
        boolean isBike = grpc != null && grpc.isBikeDevice();

        if (isBike) {
            int features = (1 << 1) | (1 << 7) | (1 << 14);
            writeUint32LE(value, 0, features);
            int targets = (1 << 2);
            writeUint32LE(value, 4, targets);
        } else {
            int features = (1 << 0) | (1 << 1) | (1 << 13);
            writeUint32LE(value, 0, features);
            int targets = (1 << 0) | (1 << 1);
            writeUint32LE(value, 4, targets);
        }

        return value;
    }

    // --- Range helpers (from gRPC ConsoleInfo) ---

    private double getMinSpeedKph() {
        return grpc != null ? grpc.getMinSpeedKph() : 0.5;
    }

    private double getMaxSpeedKph() {
        return grpc != null ? grpc.getMaxSpeedKph() : 22.0;
    }

    private double getMinInclinePercent() {
        return grpc != null ? grpc.getMinInclinePercent() : -6.0;
    }

    private double getMaxInclinePercent() {
        return grpc != null ? grpc.getMaxInclinePercent() : 40.0;
    }

    private double getMinResistance() {
        return grpc != null ? grpc.getMinResistance() : 0;
    }

    private double getMaxResistance() {
        return grpc != null ? grpc.getMaxResistance() : 30;
    }

    // --- BLE Advertising ---

    private void startAdvertising(long generation, int retries) {
        if (!isBluetoothStartupActive(generation)) return;
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions("advertising");
            return;
        }

        BluetoothAdapter adapter;
        try {
            adapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;
            if (adapter == null) {
                failBluetoothStartup(generation, "advertising_adapter_missing",
                        "Android could not find a Bluetooth adapter on this console.");
                return;
            }
            if (!adapter.isEnabled()) {
                failBluetoothStartup(generation, "advertising_adapter_off",
                        "Turn on Bluetooth in the console settings to make NordicFTMS discoverable.");
                return;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
        } catch (SecurityException error) {
            handleAdvertisingPermissionError(generation, "get_bluetooth_le_advertiser", error);
            return;
        } catch (RuntimeException error) {
            failBluetoothStartup(generation, "get_bluetooth_le_advertiser_error",
                    "Android could not get the BLE advertiser (" + error.getClass().getSimpleName() + ").", error);
            return;
        }

        advertisingStartup.advertiserLookup(retries + 1, advertiser != null);
        if (advertiser == null) {
            long delayMs = BleAdvertisingStartup.advertiserRetryDelayMs(retries);
            if (delayMs > 0) {
                publishBluetoothStartup();
                logger.info(this, "advertiser_retry", "BLE advertiser unavailable, retrying in " + delayMs + " ms");
                scheduleAdvertisingStep(() -> startAdvertising(generation, retries + 1), delayMs);
                return;
            }
            // Older Android releases can advertise a single peripheral even
            // when multiple advertisements are unsupported. Only use this as a hint.
            String multipleAdvertisements;
            try {
                multipleAdvertisements = Boolean.toString(adapter.isMultipleAdvertisementSupported());
            } catch (RuntimeException unavailable) {
                multipleAdvertisements = "unknown";
            }
            failBluetoothStartup(generation, "advertiser_unavailable",
                    "Bluetooth is on, but Android returned no BLE advertiser after retries "
                            + "(multiple advertisement support=" + multipleAdvertisements + "). "
                            + "Restart the console. If this persists, its Bluetooth software or hardware "
                            + "may lack BLE peripheral support.");
            return;
        }
        prepareAdvertisingName(generation, adapter, false);
    }

    private void prepareAdvertisingName(long generation, BluetoothAdapter adapter, boolean alreadyRequested) {
        if (!isBluetoothStartupActive(generation)) return;
        BleAdvertisingStartup.NameResult result = BleAdvertisingStartup.prepareName(
                adapter::getName, adapter::setName, alreadyRequested);
        advertisingStartup.nameResult(result);
        if (result == BleAdvertisingStartup.NameResult.PENDING) {
            publishBluetoothStartup();
            scheduleAdvertisingStep(() -> prepareAdvertisingName(generation, adapter, true),
                    BleAdvertisingStartup.NAME_SETTLE_MS);
            return;
        }
        if (result != BleAdvertisingStartup.NameResult.READY) {
            logger.info(this, "advertising_name_omitted",
                    "Advertising by service UUID without a local name. Rename result=" + result);
        }
        requestAdvertising(generation, result == BleAdvertisingStartup.NameResult.READY);
    }

    private void requestAdvertising(long generation, boolean includeName) {
        if (!isBluetoothStartupActive(generation)) return;
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions("start_advertising");
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build();

        AdvertiseData.Builder dataBuilder = new AdvertiseData.Builder()
                .setIncludeDeviceName(includeName)
                .addServiceUuid(new ParcelUuid(FTMS_SERVICE_UUID));
        if (rscMeasurementCharacteristic != null) {
            // Both 16-bit UUIDs fit in the primary legacy advertisement with
            // the existing name, below the 31-byte limit. Keep identity data
            // in the scan response so passive RSC scans can discover us.
            dataBuilder.addServiceUuid(new ParcelUuid(RunningSpeedCadence.SERVICE_UUID));
        }
        AdvertiseData data = dataBuilder.build();

        AdvertiseData.Builder scanResponseBuilder = new AdvertiseData.Builder();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            scanResponseBuilder.addServiceData(new ParcelUuid(PeripheralIdentity.SERVICE_UUID), peripheralIdentity);
        } else {
            // Android 5-7 truncate service-data UUIDs to 16 bits. The identity
            // remains available through GATT on these consoles.
            scanResponseBuilder.setIncludeTxPowerLevel(true);
        }
        AdvertiseData scanResponse = scanResponseBuilder.build();

        AdvertiseCallback callback = createAdvertiseCallback(generation, includeName);
        advertiseCallback = callback;
        advertisingStartup.outcome("requesting advertising");
        publishBluetoothStartup();
        try {
            advertiser.startAdvertising(settings, data, scanResponse, callback);
        } catch (SecurityException error) {
            handleAdvertisingPermissionError(generation, "start_advertising", error);
            return;
        } catch (RuntimeException error) {
            failBluetoothStartup(generation, "start_advertising_error",
                    "Android could not start BLE advertising (" + error.getClass().getSimpleName() + ").", error);
            return;
        }
        scheduleAdvertisingStep(() -> failBluetoothStartup(generation, "advertising_start_timeout",
                "Timed out waiting for Android to start BLE advertising"), ADVERTISING_START_TIMEOUT_MS);
        logger.info(this, "advertising_requested",
                "Requested BLE advertising with local name=" + includeName);
    }

    private void handleAdvertisingPermissionError(long generation, String operation, SecurityException error) {
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions(operation);
            return;
        }
        failBluetoothStartup(generation, "bluetooth_security_exception",
                "Android denied Bluetooth access during " + operation + " despite granted permissions.", error);
    }

    private void stopAdvertising() {
        BluetoothLeAdvertiser advertiserToStop = advertiser;
        AdvertiseCallback callbackToStop = advertiseCallback;
        cancelAdvertisingStep();
        advertiser = null;
        advertiseCallback = null;
        advertisingWithName = false;

        if (advertiserToStop == null || callbackToStop == null) return;
        try {
            advertiserToStop.stopAdvertising(callbackToStop);
        } catch (SecurityException e) {
            logger.warn(this, "advertising_stop_permission_error", "Ignoring Bluetooth permission error while stopping advertising", e);
        } catch (Exception e) {
            logger.error(this, "advertising_stop_error", "Error stopping advertising", e);
        }
    }

    private AdvertiseCallback createAdvertiseCallback(long generation, boolean includeName) {
        return new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings settingsInEffect) {
                handler.post(() -> {
                    if (!isBluetoothStartupActive(generation) || advertiseCallback != this) {
                        return;
                    }
                    cancelAdvertisingStep();
                    advertisingWithName = includeName;
                    advertisingStartup.outcome(includeName ? "started with name" : "started without name");
                    publishBluetoothStartup();
                    logger.info(FTMSService.this, "advertising_start_success",
                            "BLE advertising started with local name=" + includeName);
                    SentryDiagnostics.recordAdvertisingStarted(advertisingStartup.summary());
                    completeRuntimeStartup(generation);
                });
            }

            @Override
            public void onStartFailure(int errorCode) {
                handler.post(() -> {
                    if (!isBluetoothStartupActive(generation) || advertiseCallback != this) return;
                    if (BleAdvertisingStartup.retryWithoutName(includeName, errorCode)) {
                        // The system name can change between building and encoding the packet.
                        cancelAdvertisingStep();
                        advertisingStartup.retryOversizedPacket();
                        logger.info(FTMSService.this, "advertising_name_omitted",
                                "Retrying without the local name after an oversized advertisement");
                        requestAdvertising(generation, false);
                        return;
                    }
                    failBluetoothStartup(
                            generation,
                            "advertising_start_failure",
                            BleAdvertisingStartup.describeFailure(errorCode)
                    );
                });
            }
        };
    }

    private void scheduleGattRegistrationTimeout(long generation, UUID serviceUuid) {
        cancelGattRegistrationTimeout();
        gattRegistrationTimeoutRunnable = () -> {
            UUID inFlightServiceUuid =
                    gattRegistrationCoordinator.getInFlightServiceUuid(generation);
            if (isBluetoothStartupActive(generation)
                    && serviceUuid.equals(inFlightServiceUuid)) {
                failBluetoothStartup(
                        generation,
                        "gatt_service_add_timeout",
                        "Timed out waiting for Android to register GATT service " + serviceUuid
                );
            }
        };
        handler.postDelayed(
                gattRegistrationTimeoutRunnable,
                GATT_SERVICE_REGISTRATION_TIMEOUT_MS
        );
    }

    private void cancelGattRegistrationTimeout() {
        if (handler != null && gattRegistrationTimeoutRunnable != null) {
            handler.removeCallbacks(gattRegistrationTimeoutRunnable);
        }
        gattRegistrationTimeoutRunnable = null;
    }

    private void scheduleAdvertisingStep(Runnable step, long delayMs) {
        cancelAdvertisingStep();
        advertisingStepRunnable = step;
        handler.postDelayed(step, delayMs);
    }

    private void cancelAdvertisingStep() {
        if (handler != null && advertisingStepRunnable != null) {
            handler.removeCallbacks(advertisingStepRunnable);
        }
        advertisingStepRunnable = null;
    }

    // --- Notification Loop ---

    private void startNotificationLoop() {
        if (notificationRunnable != null) {
            return;
        }

        notificationRunnable = new Runnable() {
            @Override
            public void run() {
                sendDataNotifications();
                refreshStatusSnapshot();
                handler.postDelayed(this, 500);
            }
        };
        handler.postDelayed(notificationRunnable, 1000);
    }

    private void stopNotificationLoop() {
        if (handler != null && notificationRunnable != null) {
            handler.removeCallbacks(notificationRunnable);
            notificationRunnable = null;
        }
    }

    private void sendDataNotifications() {
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions("notification_loop");
            return;
        }

        GrpcControlService g = grpc;
        if (gattServer == null || g == null || !g.isConnected()) {
            return;
        }

        if (rscMeasurementCharacteristic != null) {
            runningSpeedCadence.updateDistance(g.getCurrentDistanceKm());
        }

        checkForManualInclineChange(g);

        boolean isBike = g.isBikeDevice();

        if (isBike) {
            notifySubscribers(indoorBikeDataCharacteristic, buildIndoorBikeData(g));
        } else {
            notifySubscribers(treadmillDataCharacteristic, buildTreadmillData(g));
        }
        if (rscMeasurementCharacteristic != null) {
            notifySubscribers(rscMeasurementCharacteristic,
                    runningSpeedCadence.measurement(g.getLastSpeedKph()));
        }
    }

    private void notifySubscribers(BluetoothGattCharacteristic characteristic, byte[] value) {
        if (characteristic == null) return;
        for (BluetoothDevice device : subscriptions.devicesFor(
                characteristic.getUuid(), GattSubscriptions.NOTIFICATIONS)) {
            queueNotification(device, characteristic, value, false);
        }
    }

    private void checkForManualInclineChange(GrpcControlService g) {
        double currentIncline = g.getLastInclinePercent();
        long nowMs = SystemClock.elapsedRealtime();
        double closestPending = inclineCommandTracker.getClosestPendingValue(currentIncline);
        double closestDelta = inclineCommandTracker.getClosestPendingDelta(currentIncline);
        int pendingCount = inclineCommandTracker.getPendingCount();
        long msSinceLastCmd = inclineCommandTracker.getMsSinceLastCommand(nowMs);

        InclineCommandTracker.ChangeResult changeResult = inclineCommandTracker.updateObservedIncline(
                currentIncline,
                nowMs
        );

        logger.trace(this, "tracker_check_ftms",
                String.format(java.util.Locale.US,
                        "observed=%.2f%% closestPending=%.2f%% delta=%.3f%% pending=%d msSinceCmd=%d result=%s",
                        currentIncline,
                        closestPending,
                        closestDelta,
                        pendingCount,
                        msSinceLastCmd,
                        changeResult));

        if (changeResult != InclineCommandTracker.ChangeResult.MANUAL_OVERRIDE) {
            return;
        }

        int inclRaw = (int) (currentIncline * 10);
        byte[] status = new byte[3];
        status[0] = 0x06;
        writeInt16LE(status, 1, inclRaw);

        logger.info(this, "manual_incline_detected",
                String.format(java.util.Locale.US,
                        "Manual incline change detected: observed=%.2f%% closestPending=%.2f%% delta=%.3f%% pending=%d msSinceCmd=%d",
                        currentIncline, closestPending, closestDelta, pendingCount, msSinceLastCmd));

        notifySubscribers(machineStatusCharacteristic, status);

        if (dirconServer != null) {
            dirconServer.sendMachineStatusToAll(status);
        }
    }

    // --- Data Builders ---

    private byte[] buildTreadmillData(GrpcControlService g) {
        byte[] data = new byte[11];

        writeUint16LE(data, 0, 0x000C);

        int speed = (int) (g.getLastSpeedKph() * 100);
        if (speed < 0) {
            speed = 0;
        }
        writeUint16LE(data, 2, speed);

        int distMeters = (int) (g.getLastDistanceKm() * 1000);
        if (distMeters < 0) {
            distMeters = 0;
        }
        data[4] = (byte) (distMeters & 0xFF);
        data[5] = (byte) ((distMeters >> 8) & 0xFF);
        data[6] = (byte) ((distMeters >> 16) & 0xFF);

        int inclination = (int) (g.getLastInclinePercent() * 10);
        writeInt16LE(data, 7, inclination);
        writeInt16LE(data, 9, 0);

        return data;
    }

    private byte[] buildIndoorBikeData(GrpcControlService g) {
        byte[] data = new byte[10];

        writeUint16LE(data, 0, 0x0064);

        int speed = (int) (g.getLastSpeedKph() * 100);
        if (speed < 0) {
            speed = 0;
        }
        writeUint16LE(data, 2, speed);

        int cadence = (int) (g.getLastCadenceRpm() * 2);
        writeUint16LE(data, 4, cadence);

        int resistance = (int) (g.getLastResistance() * 10);
        writeInt16LE(data, 6, resistance);

        int power = (int) g.getLastWatts();
        writeInt16LE(data, 8, power);

        return data;
    }

    // --- Cleanup ---

    private void closeGattServer() {
        cancelGattRegistrationTimeout();
        cancelNotificationTimeout();
        notificationQueue.clear();
        subscriptions.clear();
        rscProceduresInProgress.clear();
        pendingSpeedWrites.clear();
        gattRegistrationCoordinator.invalidate();
        gattServicesToRegister.clear();

        BluetoothGattServer serverToClose = gattServer;
        gattServer = null;
        if (serverToClose != null) {
            try {
                serverToClose.close();
            } catch (SecurityException e) {
                logger.warn(this, "gatt_close_permission_error", "Ignoring Bluetooth permission error while closing the GATT server", e);
            } catch (Exception e) {
                logger.error(this, "gatt_close_error", "Error closing GATT server", e);
            }
        }
    }

    private String safeDeviceLabel(BluetoothDevice device) {
        if (device == null) {
            return "unknown-device";
        }
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            return "permission-blocked-device";
        }
        try {
            return device.getAddress();
        } catch (SecurityException e) {
            handleBluetoothSecurityException("device_address", e);
            return "permission-blocked-device";
        }
    }

    private BluetoothGattServer openGattServerSafely(BluetoothGattServerCallback callback) {
        try {
            return bluetoothManager != null ? bluetoothManager.openGattServer(this, callback) : null;
        } catch (SecurityException e) {
            handleBluetoothSecurityException("open_gatt_server", e);
            return null;
        } catch (Exception e) {
            logger.error(this, "open_gatt_server_error", "Failed to open GATT server", e);
            return null;
        }
    }

    private boolean addGattServiceSafely(BluetoothGattService service) {
        if (gattServer == null) {
            return false;
        }
        try {
            return gattServer.addService(service);
        } catch (SecurityException e) {
            handleBluetoothSecurityException("add_gatt_service", e);
            return false;
        } catch (Exception e) {
            logger.error(this, "add_gatt_service_error", "Failed to add the FTMS GATT service", e);
            return false;
        }
    }

    private void sendGattResponseSafely(
            BluetoothDevice device,
            int requestId,
            int status,
            int offset,
            byte[] value
    ) {
        if (gattServer == null) {
            return;
        }
        try {
            gattServer.sendResponse(device, requestId, status, offset, value);
        } catch (SecurityException e) {
            handleBluetoothSecurityException("send_gatt_response", e);
        } catch (Exception e) {
            logger.error(this, "send_gatt_response_error", "Failed to send a GATT response", e);
        }
    }

    private void queueNotification(
            BluetoothDevice device,
            BluetoothGattCharacteristic characteristic,
            byte[] value,
            boolean confirm
    ) {
        if (gattServer == null || characteristic == null) return;
        long generation = gattGeneration;
        byte[] snapshot = value.clone();
        handler.post(() -> {
            if (!gattRegistrationCoordinator.isCurrent(generation)) return;
            notificationQueue.enqueue(device, characteristic.getUuid(), snapshot, confirm);
            drainNotificationQueue();
        });
    }

    private void drainNotificationQueue() {
        GattNotificationQueue.Notification<BluetoothDevice> next;
        while (gattServer != null && (next = notificationQueue.claimNext()) != null) {
            BluetoothGattCharacteristic characteristic = findNotifiableCharacteristic(next.characteristic);
            int requiredConfiguration = next.indicate
                    ? GattSubscriptions.INDICATIONS : GattSubscriptions.NOTIFICATIONS;
            boolean started = false;
            if (characteristic != null
                    && subscriptions.get(next.device, next.characteristic) == requiredConfiguration) {
                try {
                    characteristic.setValue(next.value);
                    started = gattServer.notifyCharacteristicChanged(next.device, characteristic, next.indicate);
                } catch (SecurityException e) {
                    handleBluetoothSecurityException("notify_characteristic_changed", e);
                } catch (Exception e) {
                    logger.error(this, "notify_characteristic_error", "Failed to notify a Bluetooth client", e);
                }
            }
            if (started) {
                BluetoothDevice device = next.device;
                notificationTimeoutRunnable = () -> {
                    notificationQueue.remove(device);
                    rscProceduresInProgress.remove(device);
                    pendingSpeedWrites.remove(device);
                    subscriptions.remove(device);
                    logger.warn(this, "ble_notification_timeout", "Timed out sending to " + safeDeviceLabel(device));
                    try {
                        if (gattServer != null) gattServer.cancelConnection(device);
                    } catch (SecurityException e) {
                        handleBluetoothSecurityException("notification_timeout", e);
                    }
                    drainNotificationQueue();
                };
                handler.postDelayed(notificationTimeoutRunnable, 30_000L);
                return;
            }
            notificationQueue.complete(next.device);
            if (next.characteristic.equals(RunningSpeedCadence.CONTROL_POINT_UUID)) {
                rscProceduresInProgress.remove(next.device);
            }
        }
    }

    private BluetoothGattCharacteristic findNotifiableCharacteristic(UUID uuid) {
        if (uuid.equals(TREADMILL_DATA_UUID)) return treadmillDataCharacteristic;
        if (uuid.equals(INDOOR_BIKE_DATA_UUID)) return indoorBikeDataCharacteristic;
        if (uuid.equals(MACHINE_STATUS_UUID)) return machineStatusCharacteristic;
        if (uuid.equals(CONTROL_POINT_UUID)) return controlPointCharacteristic;
        if (uuid.equals(RunningSpeedCadence.MEASUREMENT_UUID)) return rscMeasurementCharacteristic;
        if (uuid.equals(RunningSpeedCadence.CONTROL_POINT_UUID)) return rscControlPointCharacteristic;
        return null;
    }

    private void cancelNotificationTimeout() {
        if (handler != null && notificationTimeoutRunnable != null) {
            handler.removeCallbacks(notificationTimeoutRunnable);
        }
        notificationTimeoutRunnable = null;
    }

    private void handleBluetoothSecurityException(String source, SecurityException error) {
        if (Looper.myLooper() != handler.getLooper()) {
            handler.post(() -> handleBluetoothSecurityException(source, error));
            return;
        }
        logger.error(this, "bluetooth_security_exception", "Bluetooth call failed during " + source, error);
        if (!BluetoothPermissionGate.hasRequiredPermissions(this)) {
            handleMissingPermissions(source);
        } else {
            bleState = ServiceStatusSnapshot.BleState.ERROR;
            refreshStatusSnapshot();
        }
    }

    // --- Byte Helpers ---

    private static void writeUint16LE(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static void writeInt16LE(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static void writeUint32LE(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >> 8) & 0xFF);
        data[offset + 2] = (byte) ((value >> 16) & 0xFF);
        data[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }

    private static int readUint16LE(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static int readInt16LE(byte[] data, int offset) {
        int val = (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
        if (val >= 0x8000) {
            val -= 0x10000;
        }
        return val;
    }
}
