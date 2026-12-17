package ru.mxprint.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Термопринтер MX11 (Cat-Printer BLE, сервис ae30, TX ae01, RX ae02).
 * Протокол и последовательность команд совпадают с десктопной версией
 * (библиотека mx11): качество 0x32, энергия 0x8000 + latch, LATTICE,
 * строки 48 байт (384 px), конец LATTICE, подача 2 байта LE; XON/XOFF.
 */
public final class Mx11Printer {
    public static final String DEFAULT_ADDRESS = "CA:06:26:70:66:87";

    public interface Listener {
        void onStateChanged(String state, String detail);
    }

    private static final UUID SERVICE_UUID = UUID.fromString("0000ae30-0000-1000-8000-00805f9b34fb");
    private static final UUID ALT_SERVICE_UUID = UUID.fromString("0000af30-0000-1000-8000-00805f9b34fb");
    private static final UUID TX_UUID = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb");
    private static final UUID RX_UUID = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int CMD_DRAW_BITMAP_LINE = 0xA2;
    private static final int CMD_GET_DEVICE_STATE = 0xA3;
    private static final int CMD_SET_QUALITY = 0xA4;
    private static final int CMD_LATTICE = 0xA6;
    private static final int CMD_SET_ENERGY = 0xAF;
    private static final int CMD_SPEED = 0xBD;
    private static final int CMD_APPLY_ENERGY = 0xBE;
    private static final int CMD_FEED_PAPER = 0xA1;

    private static final byte[] LATTICE_START = hex("AA 55 17 38 44 5F 5F 5F 44 38 2C");
    private static final byte[] LATTICE_END = hex("AA 55 17 00 00 00 00 00 00 00 17");
    private static final byte[] XOFF = hex("51 78 ae 01 01 00 10 70 ff");
    private static final byte[] XON = hex("51 78 ae 01 01 00 00 00 ff");

    private static final int QUALITY = 0x32;
    private static final int ENERGY = 0x8000;
    private static final int PRINT_SPEED = 32;
    private static final int FEED_SPEED = 8;
    private static final int CHUNK_SIZE = 200;
    private static final long CHUNK_DELAY_MS = 20L;
    private static final long HEARTBEAT_MS = 30_000L;
    private static final long SCAN_TIMEOUT_MS = 10_000L;
    private static final long CONNECT_TIMEOUT_MS = 15_000L;

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mx11-io");
        t.setDaemon(true);
        return t;
    });
    private final BluetoothAdapter adapter;

    private final Object flowLock = new Object();
    private final Object txLock = new Object();
    private boolean flowPaused = false;

    private volatile String state = "disconnected";
    private volatile String detail = "";
    private volatile boolean printing = false;
    private volatile boolean released = false;

    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private int connectGen = 0;
    private Runnable scanTimeoutRunnable;
    private Runnable connectTimeoutRunnable;
    private Runnable mtuFallbackRunnable;
    private boolean servicesStarted = false;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic txChar;
    private BluetoothGattCharacteristic rxChar;
    private int mtu = 23;

    public Mx11Printer(Context context, Listener listener) {
        this.ctx = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) this.ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
    }

    public boolean hasAdapter() {
        return adapter != null;
    }

    public boolean isAdapterEnabled() {
        if (adapter == null) {
            return false;
        }
        try {
            return adapter.isEnabled();
        } catch (SecurityException e) {
            return false;
        }
    }

    public String getState() {
        return state;
    }

    public String getDetail() {
        return detail;
    }

    public boolean isConnected() {
        return "connected".equals(state);
    }

    public void setPrinting(boolean value) {
        printing = value;
    }

    // ---------------------------------------------------------------- connect

    public void connect() {
        runOnMain(() -> {
            if (released || printing) {
                return;
            }
            if ("connected".equals(state) || "connecting".equals(state)) {
                return;
            }
            if (adapter == null) {
                setState("disconnected", "Bluetooth не поддерживается на устройстве");
                return;
            }
            if (!isAdapterEnabled()) {
                setState("disconnected", "Bluetooth выключен");
                return;
            }
            final int gen = ++connectGen;
            // Адрес MX11 статичен — подключаемся сразу, без сканирования.
            // Это работает и когда принтер уже «Connected» в системном Bluetooth.
            setState("connecting", "Подключение к MX11…");
            connectDirect(gen);
        });
    }

    private void startScan(int gen) {
        stopScanOnMain();
        removeConnectTimeouts();
        setState("connecting", "Поиск MX11…");
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                connectDirect(gen);
                return;
            }
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            scanTimeoutRunnable = () -> runOnMain(() -> {
                if (gen != connectGen || !"connecting".equals(state) || gatt != null) {
                    return;
                }
                // Принтер не рекламируется (например, уже подключён системно) — пробуем напрямую по адресу.
                connectDirect(gen);
            });
            main.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS);
        } catch (SecurityException e) {
            stopScanOnMain();
            failConnect(gen, "Нет разрешения Bluetooth");
        } catch (Exception e) {
            stopScanOnMain();
            connectDirect(gen);
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleScanResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results != null) {
                for (ScanResult r : results) {
                    handleScanResult(r);
                }
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            runOnMain(() -> {
                if (!"connecting".equals(state) || gatt != null || released) {
                    return;
                }
                connectDirect(connectGen);
            });
        }
    };

    private void handleScanResult(ScanResult result) {
        runOnMain(() -> {
            if (released || !"connecting".equals(state) || gatt != null || result == null || result.getDevice() == null) {
                return;
            }
            BluetoothDevice device = result.getDevice();
            try {
                String address = device.getAddress();
                if (DEFAULT_ADDRESS.equalsIgnoreCase(address)) {
                    stopScanOnMain();
                    connectToDevice(device, connectGen);
                }
            } catch (SecurityException e) {
                failConnect(connectGen, "Нет разрешения Bluetooth");
            }
        });
    }

    private void connectDirect(int gen) {
        runOnMain(() -> {
            if (gen != connectGen || released || gatt != null || !"connecting".equals(state)) {
                return;
            }
            stopScanOnMain();
            try {
                BluetoothDevice device = adapter.getRemoteDevice(DEFAULT_ADDRESS);
                connectToDevice(device, gen);
            } catch (SecurityException e) {
                failConnect(gen, "Нет разрешения Bluetooth");
            } catch (Exception e) {
                failConnect(gen, "MX11 не найден — проверьте, что принтер включён");
            }
        });
    }

    @SuppressLint("MissingPermission")
    private void connectToDevice(BluetoothDevice device, int gen) {
        if (gen != connectGen || released || !"connecting".equals(state)) {
            return;
        }
        closeGattOnMain();
        servicesStarted = false;
        mtu = 23;
        setState("connecting", "Подключение к MX11…");
        try {
            gatt = device.connectGatt(ctx, false, gattCallback,
                    BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, main);
        } catch (Exception e) {
            gatt = null;
            failConnect(gen, "Не удалось начать подключение к MX11");
            return;
        }
        if (gatt == null) {
            failConnect(gen, "Не удалось подключиться к MX11");
            return;
        }
        removeConnectTimeouts();
        connectTimeoutRunnable = () -> runOnMain(() -> {
            if (gen == connectGen && !"connected".equals(state)) {
                failConnect(gen, "Не удалось подключиться к MX11");
            }
        });
        main.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS);
    }

    private void failConnect(int gen, String reason) {
        runOnMain(() -> {
            if (gen != connectGen) {
                return;
            }
            stopScanOnMain();
            removeConnectTimeouts();
            closeGattOnMain();
            stopHeartbeat();
            setState("disconnected", reason);
        });
    }

    private void stopScanOnMain() {
        if (scanTimeoutRunnable != null) {
            main.removeCallbacks(scanTimeoutRunnable);
            scanTimeoutRunnable = null;
        }
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (Exception ignored) {
            }
        }
        scanning = false;
    }

    private void removeConnectTimeouts() {
        if (connectTimeoutRunnable != null) {
            main.removeCallbacks(connectTimeoutRunnable);
            connectTimeoutRunnable = null;
        }
        if (mtuFallbackRunnable != null) {
            main.removeCallbacks(mtuFallbackRunnable);
            mtuFallbackRunnable = null;
        }
    }

    private void closeGattOnMain() {
        txChar = null;
        rxChar = null;
        servicesStarted = false;
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try {
                old.disconnect();
            } catch (Exception ignored) {
            }
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
        resumeFlow();
    }

    // ------------------------------------------------------------------- gatt

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            runOnMain(() -> {
                if (g != gatt) {
                    try {
                        g.close();
                    } catch (Exception ignored) {
                    }
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (connectTimeoutRunnable != null) {
                        main.removeCallbacks(connectTimeoutRunnable);
                        connectTimeoutRunnable = null;
                    }
                    setState("connecting", "Настройка связи…");
                    mtu = 23;
                    boolean requested = false;
                    try {
                        requested = g.requestMtu(247);
                    } catch (Exception ignored) {
                    }
                    if (!requested) {
                        requestServices();
                    } else {
                        mtuFallbackRunnable = () -> runOnMain(() -> {
                            if (g == gatt && "connecting".equals(state)) {
                                requestServices();
                            }
                        });
                        main.postDelayed(mtuFallbackRunnable, 1500);
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    boolean wasConnected = "connected".equals(state);
                    removeConnectTimeouts();
                    closeGattOnMain();
                    stopHeartbeat();
                    if (!released) {
                        if (wasConnected) {
                            setState("disconnected", status != 0
                                    ? "Связь с MX11 потеряна (код " + status + ")"
                                    : "MX11 отключён");
                        } else {
                            setState("disconnected", "Не удалось подключиться к MX11"
                                    + (status != 0 ? " (код " + status + ")" : ""));
                        }
                    }
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            runOnMain(() -> {
                if (g != gatt || released) {
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newMtu >= 23) {
                    mtu = newMtu;
                }
                requestServices();
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            runOnMain(() -> {
                if (g != gatt || released) {
                    return;
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnect(connectGen, "Не удалось получить сервисы MX11");
                    return;
                }
                BluetoothGattService service = g.getService(SERVICE_UUID);
                if (service == null) {
                    service = g.getService(ALT_SERVICE_UUID);
                }
                BluetoothGattCharacteristic tx = service != null ? service.getCharacteristic(TX_UUID) : null;
                BluetoothGattCharacteristic rx = service != null ? service.getCharacteristic(RX_UUID) : null;
                if (tx == null || rx == null) {
                    failConnect(connectGen, "MX11: не найдены характеристики печати");
                    return;
                }
                txChar = tx;
                rxChar = rx;
                try {
                    boolean okNotify = g.setCharacteristicNotification(rx, true);
                    BluetoothGattDescriptor cccd = rx.getDescriptor(CCCD_UUID);
                    if (!okNotify || cccd == null) {
                        failConnect(connectGen, "MX11: не удалось включить уведомления");
                        return;
                    }
                    boolean okWrite;
                    if (Build.VERSION.SDK_INT >= 33) {
                        int res = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        okWrite = res == BluetoothStatusCodes.SUCCESS;
                    } else {
                        //noinspection deprecation
                        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        //noinspection deprecation
                        okWrite = g.writeDescriptor(cccd);
                    }
                    if (!okWrite) {
                        failConnect(connectGen, "MX11: не удалось включить уведомления");
                    }
                } catch (SecurityException e) {
                    failConnect(connectGen, "Нет разрешения Bluetooth");
                } catch (Exception e) {
                    failConnect(connectGen, "MX11: ошибка настройки связи");
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            runOnMain(() -> {
                if (g != gatt || released) {
                    return;
                }
                if (descriptor == null || !CCCD_UUID.equals(descriptor.getUuid())) {
                    return;
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnect(connectGen, "MX11: не удалось включить уведомления");
                    return;
                }
                removeConnectTimeouts();
                synchronized (flowLock) {
                    flowPaused = false;
                    flowLock.notifyAll();
                }
                setState("connected", "MX11 на связи — можно печатать.");
                scheduleHeartbeat();
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
            handleNotification(characteristic != null ? characteristic.getValue() : null);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic, byte[] value) {
            handleNotification(value);
        }
    };

    @SuppressLint("MissingPermission")
    private void requestServices() {
        if (released || gatt == null || servicesStarted || !"connecting".equals(state)) {
            return;
        }
        servicesStarted = true;
        if (mtuFallbackRunnable != null) {
            main.removeCallbacks(mtuFallbackRunnable);
            mtuFallbackRunnable = null;
        }
        try {
            boolean ok = gatt.discoverServices();
            if (!ok) {
                failConnect(connectGen, "MX11: не удалось запустить обнаружение сервисов");
            }
        } catch (SecurityException e) {
            failConnect(connectGen, "Нет разрешения Bluetooth");
        } catch (Exception e) {
            failConnect(connectGen, "MX11: ошибка обнаружения сервисов");
        }
    }

    private void handleNotification(byte[] value) {
        if (value == null) {
            return;
        }
        runOnMain(() -> {
            if (released) {
                return;
            }
            boolean changed = false;
            synchronized (flowLock) {
                if (Arrays.equals(value, XOFF)) {
                    flowPaused = true;
                    changed = true;
                } else if (Arrays.equals(value, XON)) {
                    flowPaused = false;
                    changed = true;
                    flowLock.notifyAll();
                }
            }
            if (changed && !"connected".equals(state) && !"connecting".equals(state)) {
                // ничего: уведомления до полного подключения игнорируем
            }
        });
    }

    private void resumeFlow() {
        synchronized (flowLock) {
            flowPaused = false;
            flowLock.notifyAll();
        }
    }

    private void stopHeartbeat() {
        main.removeCallbacks(heartbeatRunnable);
    }

    private void scheduleHeartbeat() {
        main.removeCallbacks(heartbeatRunnable);
        main.postDelayed(heartbeatRunnable, HEARTBEAT_MS);
    }

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (released || !"connected".equals(state)) {
                return;
            }
            scheduleHeartbeat();
            if (printing) {
                return;
            }
            io.execute(() -> {
                if (printing || released || !"connected".equals(state)) {
                    return;
                }
                try {
                    synchronized (txLock) {
                        if (printing) {
                            return;
                        }
                        sendCommand(CMD_GET_DEVICE_STATE, new byte[]{0x00});
                    }
                } catch (Exception ignored) {
                }
            });
        }
    };

    // ---------------------------------------------------------------- printing

    /** Напечатать одну страницу: строки по 48 байт (упакованные 384 px) и подача. */
    public void printRows(List<byte[]> rows, int feedLines) throws IOException {
        if (!"connected".equals(state)) {
            throw new IOException("MX11 не подключён");
        }
        if (rows == null || rows.isEmpty()) {
            throw new IOException("Пустая страница");
        }
        int feed = Math.max(0, Math.min(0xFFFF, feedLines));
        synchronized (txLock) {
            sendCommand(CMD_GET_DEVICE_STATE, new byte[]{0x00});
            sendCommand(CMD_SET_QUALITY, new byte[]{(byte) QUALITY});
            sendCommand(CMD_SPEED, new byte[]{(byte) PRINT_SPEED});
            sendCommand(CMD_SET_ENERGY, new byte[]{(byte) (ENERGY & 0xFF), (byte) ((ENERGY >> 8) & 0xFF)});
            sendCommand(CMD_APPLY_ENERGY, new byte[]{0x01});
            sendCommand(CMD_LATTICE, LATTICE_START);
            for (byte[] row : rows) {
                sendCommand(CMD_DRAW_BITMAP_LINE, row);
            }
            sendCommand(CMD_LATTICE, LATTICE_END);
            sendCommand(CMD_SPEED, new byte[]{(byte) FEED_SPEED});
            sendCommand(CMD_FEED_PAPER, new byte[]{(byte) (feed & 0xFF), (byte) ((feed >> 8) & 0xFF)});
            sendCommand(CMD_GET_DEVICE_STATE, new byte[]{0x00});
        }
    }

    private void sendCommand(int cmd, byte[] payload) throws IOException {
        sendFrame(makeCommand(cmd, payload));
    }

    private void sendFrame(byte[] frame) throws IOException {
        int chunkSize = Math.max(20, Math.min(CHUNK_SIZE, mtu - 3));
        for (int off = 0; off < frame.length; off += chunkSize) {
            waitForFlow();
            int end = Math.min(frame.length, off + chunkSize);
            byte[] chunk = Arrays.copyOfRange(frame, off, end);
            writeChunkWithRetry(chunk);
            if (CHUNK_DELAY_MS > 0) {
                try {
                    Thread.sleep(CHUNK_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Печать прервана");
                }
            }
        }
    }

    private void waitForFlow() throws IOException {
        synchronized (flowLock) {
            while (flowPaused) {
                if (released || !"connected".equals(state)) {
                    throw new IOException("Связь с MX11 потеряна");
                }
                try {
                    flowLock.wait(200L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Печать прервана");
                }
            }
            if (released || !"connected".equals(state)) {
                throw new IOException("Связь с MX11 потеряна");
            }
        }
    }

    private void writeChunkWithRetry(byte[] chunk) throws IOException {
        for (int attempt = 0; attempt < 30; attempt++) {
            if (released || !"connected".equals(state)) {
                throw new IOException("Связь с MX11 потеряна");
            }
            Boolean ok = onMainResult(() -> writeChunkNow(chunk));
            if (ok == null) {
                throw new IOException("Принтер не отвечает");
            }
            if (ok) {
                return;
            }
            try {
                Thread.sleep(15L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Печать прервана");
            }
        }
        throw new IOException("Принтер не принимает данные");
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private boolean writeChunkNow(byte[] chunk) {
        if (released || gatt == null || txChar == null || !"connected".equals(state)) {
            return false;
        }
        try {
            txChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            txChar.setValue(chunk);
            return gatt.writeCharacteristic(txChar);
        } catch (SecurityException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private interface BoolSupplier {
        boolean get();
    }

    private Boolean onMainResult(BoolSupplier supplier) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return supplier.get();
        }
        FutureTask<Boolean> task = new FutureTask<>(supplier::get);
        main.post(task);
        try {
            return task.get(1, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IOException("Принтер не отвечает", e);
        }
    }

    // ---------------------------------------------------------------- lifecycle

    public void release() {
        runOnMain(() -> {
            released = true;
            connectGen++;
            stopScanOnMain();
            removeConnectTimeouts();
            main.removeCallbacks(heartbeatRunnable);
            closeGattOnMain();
            state = "disconnected";
            detail = "";
            io.shutdownNow();
        });
    }

    private void setState(String newState, String newDetail) {
        state = newState;
        detail = newDetail == null ? "" : newDetail;
        if (listener != null && !released) {
            listener.onStateChanged(state, detail);
        }
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            main.post(r);
        }
    }

    // ------------------------------------------------------------- wire format

    static byte[] makeCommand(int cmdId, byte[] payload) {
        if (payload == null) {
            payload = new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 8);
        out.write(0x51);
        out.write(0x78);
        out.write(cmdId & 0xFF);
        out.write(0x00);
        out.write(payload.length & 0xFF);
        out.write(0x00);
        out.write(payload, 0, payload.length);
        out.write(crc8(payload));
        out.write(0xFF);
        return out.toByteArray();
    }

    static int crc8(byte[] payload) {
        int crc = 0;
        for (byte b : payload) {
            crc ^= (b & 0xFF);
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x80) != 0) {
                    crc = ((crc << 1) ^ 0x07) & 0xFF;
                } else {
                    crc = (crc << 1) & 0xFF;
                }
            }
        }
        return crc;
    }

    private static byte[] hex(String s) {
        String[] parts = s.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }
}
