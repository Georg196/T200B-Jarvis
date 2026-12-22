package com.t200b.jarvis;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

/**
 * Eyevue / T200B BLE link: AA12 service, AA13 command writes, AA14 notifications (commands,
 * Wi-Fi SSID, battery) and AA15 photo preview stream.
 */
public final class GlassesBle {
    public static final String TAG = "T200Jarvis";

    public static final UUID SERVICE = UUID.fromString("0000aa12-0000-1000-8000-00805f9b34fb");
    public static final UUID WRITE_CHAR = UUID.fromString("0000aa13-0000-1000-8000-00805f9b34fb");
    public static final UUID NOTIFY_CHAR = UUID.fromString("0000aa14-0000-1000-8000-00805f9b34fb");
    public static final UUID PHOTO_CHAR = UUID.fromString("0000aa15-0000-1000-8000-00805f9b34fb");
    public static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onBleState(boolean connected, boolean connecting, String detail);

        void onNotification(int commandId, byte[] payload);

        void onPhotoPreview(byte[] jpeg, String info);

        void onBattery(int percent, boolean charging);
    }

    private static final class Outgoing {
        final int cmd;
        final byte[] frame;

        Outgoing(int cmd, byte[] frame) {
            this.cmd = cmd;
            this.frame = frame;
        }
    }

    private final Context app;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic notifyChar;
    private BluetoothGattCharacteristic photoChar;

    private volatile boolean connected;
    private volatile boolean connecting;
    private int setupStep = 0;
    private int mtu = 23;
    private String deviceName = "";
    private String deviceAddress = "";
    private long lastPhotoLog = 0;

    private final ArrayDeque<Outgoing> writeQueue = new ArrayDeque<>();
    private boolean writing = false;
    private int writeGen = 0;

    // BLE preview photo (AA15 file-transfer frames)
    private byte[] photoBuffer = new byte[0];
    private int photoHighWater = 0;
    private volatile boolean photoCapturing = false;
    private volatile boolean photoExpected = false;
    private int photoChunkCount = 0;
    private byte[] lastPhotoPreview;
    private long lastPhotoTime = 0;

    private final Runnable connectTimeout = () -> {
        if (connecting && !connected) {
            Log.w(TAG, "ble: connect timeout");
            closeGatt();
            connecting = false;
            emitState(false, false, "Таймаут подключения к очкам");
        }
    };

    private final Runnable setupTimeout = () -> {
        if (connected) {
            return;
        }
        Log.w(TAG, "ble: setup step " + setupStep + " timeout, continuing");
        advanceSetup();
    };

    private final Runnable photoTimeout = () -> {
        if (photoCapturing) {
            Log.w(TAG, "ble photo: inactivity timeout, highWater=" + photoHighWater);
            finishPhoto("timeout");
        }
    };

    private final Runnable expectTimeout = () -> {
        if (!photoCapturing) {
            photoExpected = false;
        }
    };

    public GlassesBle(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected;
    }

    public boolean isConnecting() {
        return connecting;
    }

    public String describe() {
        return deviceName + (deviceAddress.isEmpty() ? "" : " (" + deviceAddress + ")");
    }

    private boolean hasPerm(String p) {
        return app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void emitState(final boolean conn, final boolean connIng, final String detail) {
        main.post(() -> listener.onBleState(conn, connIng, detail));
    }

    public void connect() {
        if (connected || connecting) {
            return;
        }
        try {
            if (!hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
                emitState(false, false, "Нет разрешения Bluetooth — откройте приложение");
                return;
            }
            BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                emitState(false, false, "Bluetooth выключен");
                return;
            }
            BluetoothDevice target = null;
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                String n = null;
                try {
                    n = d.getName();
                } catch (SecurityException ignored) {
                }
                if (n != null && n.toUpperCase(Locale.ROOT).contains("T200")) {
                    target = d;
                    break;
                }
            }
            if (target == null) {
                emitState(false, false, "Очки T200 не найдены среди сопряжённых устройств");
                return;
            }
            try {
                deviceName = target.getName() == null ? "T200" : target.getName();
            } catch (SecurityException e) {
                deviceName = "T200";
            }
            deviceAddress = target.getAddress() == null ? "" : target.getAddress();
            connecting = true;
            setupStep = 0;
            Log.i(TAG, "ble: connecting to " + deviceName + " " + deviceAddress);
            emitState(false, true, "Подключаюсь к " + deviceName + "…");
            main.removeCallbacks(connectTimeout);
            main.postDelayed(connectTimeout, 12000);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                gatt = target.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = target.connectGatt(app, false, callback);
            }
            if (gatt == null) {
                connecting = false;
                emitState(false, false, "connectGatt вернул null");
            }
        } catch (SecurityException e) {
            connecting = false;
            Log.e(TAG, "ble: no permission", e);
            emitState(false, false, "Нет доступа к Bluetooth");
        } catch (Throwable t) {
            connecting = false;
            Log.e(TAG, "ble: connect failed", t);
            emitState(false, false, "Ошибка BLE: " + t.getMessage());
        }
    }

    public void disconnect() {
        Log.i(TAG, "ble: disconnect requested");
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(setupTimeout);
        closeGatt();
        connecting = false;
        connected = false;
        setupStep = 0;
        clearWrites();
        photoCapturing = false;
        photoExpected = false;
        main.removeCallbacks(photoTimeout);
        main.removeCallbacks(expectTimeout);
        emitState(false, false, "Отключено");
    }

    private void closeGatt() {
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(setupTimeout);
        BluetoothGatt g = gatt;
        gatt = null;
        writeChar = null;
        notifyChar = null;
        photoChar = null;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Throwable ignored) {
            }
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void clearWrites() {
        synchronized (writeQueue) {
            writeQueue.clear();
        }
        writing = false;
        writeGen++;
    }

    private void failSetup(String message) {
        Log.w(TAG, "ble setup failed: " + message);
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(setupTimeout);
        closeGatt();
        clearWrites();
        connecting = false;
        connected = false;
        setupStep = 0;
        emitState(false, false, message);
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            Log.i(TAG, "ble: connection state status=" + status + " newState=" + newState);
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                main.removeCallbacks(connectTimeout);
                main.postDelayed(() -> {
                    BluetoothGatt cur = gatt;
                    if (cur == null || !connecting) {
                        return;
                    }
                    boolean ok = false;
                    try {
                        ok = cur.discoverServices();
                    } catch (Throwable t) {
                        Log.w(TAG, "ble discoverServices error: " + t.getMessage());
                    }
                    Log.i(TAG, "ble: discoverServices=" + ok);
                    if (!ok) {
                        failSetup("Не удалось запустить поиск BLE-сервисов");
                    }
                }, 150);
            } else {
                final int st = status;
                main.post(() -> {
                    if (gatt == g || connecting || connected) {
                        closeGatt();
                        connected = false;
                        connecting = false;
                        setupStep = 0;
                        clearWrites();
                        photoExpected = false;
                        photoCapturing = false;
                        emitState(false, false, st == BluetoothGatt.GATT_SUCCESS
                                ? "Очки отключены" : "Ошибка BLE (" + st + ")");
                    }
                });
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            Log.i(TAG, "ble: services discovered status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                main.post(() -> failSetup("Ошибка поиска сервисов BLE (" + status + ")"));
                return;
            }
            BluetoothGattService s = g.getService(SERVICE);
            if (s == null) {
                main.post(() -> failSetup("У очков нет BLE-сервиса AA12"));
                return;
            }
            writeChar = s.getCharacteristic(WRITE_CHAR);
            notifyChar = s.getCharacteristic(NOTIFY_CHAR);
            photoChar = s.getCharacteristic(PHOTO_CHAR);
            if (writeChar == null || notifyChar == null || photoChar == null) {
                main.post(() -> failSetup("Не найдены BLE-характеристики AA13/AA14/AA15"));
                return;
            }
            main.post(() -> {
                setupStep = 1;
                enableNotifyChar(notifyChar, "AA14");
                main.removeCallbacks(setupTimeout);
                main.postDelayed(setupTimeout, 2500);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            Log.i(TAG, "ble: descriptor write status=" + status + " char="
                    + (descriptor == null || descriptor.getCharacteristic() == null ? "?"
                    : descriptor.getCharacteristic().getUuid().toString().substring(4, 8)));
            main.post(() -> {
                if (connected) {
                    return;
                }
                if (setupStep == 1 || setupStep == 2) {
                    main.removeCallbacks(setupTimeout);
                    advanceSetup();
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            Log.i(TAG, "ble: mtu changed to " + newMtu + " status=" + status);
            mtu = newMtu;
            main.post(() -> {
                if (!connected && setupStep == 3) {
                    main.removeCallbacks(setupTimeout);
                    advanceSetup();
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            final int cmd = ch != null && ch.getValue() != null && ch.getValue().length > 4
                    ? (ch.getValue()[4] & 0xFF) : -1;
            Log.i(TAG, "ble: write done status=" + status + " cmd=0x" + Integer.toHexString(cmd));
            main.post(() -> {
                writing = false;
                writeGen++;
                drainWrites();
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (ch != null) {
                handleNotification(ch.getUuid(), ch.getValue());
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (ch != null) {
                handleNotification(ch.getUuid(), value);
            }
        }
    };

    private void enableNotifyChar(BluetoothGattCharacteristic ch, String label) {
        try {
            boolean local = gatt != null && gatt.setCharacteristicNotification(ch, true);
            BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
            boolean wrote = false;
            if (d != null && gatt != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                wrote = gatt.writeDescriptor(d);
            }
            Log.i(TAG, "ble: enable notify " + label + " local=" + local + " descWrote=" + wrote);
        } catch (Throwable t) {
            Log.w(TAG, "ble: enable notify " + label + " failed: " + t.getMessage());
        }
    }

    /** Runs on main thread. */
    private void advanceSetup() {
        if (connected) {
            return;
        }
        if (setupStep == 1) {
            setupStep = 2;
            enableNotifyChar(photoChar, "AA15");
            main.removeCallbacks(setupTimeout);
            main.postDelayed(setupTimeout, 2500);
        } else if (setupStep == 2) {
            setupStep = 3;
            boolean ok = false;
            try {
                ok = gatt != null && gatt.requestMtu(517);
            } catch (Throwable t) {
                Log.w(TAG, "ble: requestMtu error " + t.getMessage());
            }
            Log.i(TAG, "ble: requestMtu(517)=" + ok);
            main.removeCallbacks(setupTimeout);
            if (ok) {
                main.postDelayed(setupTimeout, 1600);
            } else {
                markConnected();
            }
        } else if (setupStep == 3) {
            markConnected();
        }
    }

    /** Runs on main thread. */
    private void markConnected() {
        if (connected) {
            return;
        }
        connected = true;
        connecting = false;
        setupStep = 4;
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(setupTimeout);
        String detail = "Подключено: " + deviceName + " · MTU " + mtu;
        Log.i(TAG, "ble: READY " + detail);
        main.post(() -> listener.onBleState(true, false, detail));
    }

    public static byte[] commandFrame(int cmd, byte[] payload) {
        if (payload == null) {
            payload = new byte[0];
        }
        int len = 1 + payload.length + 1;
        ByteArrayOutputStream b = new ByteArrayOutputStream(4 + len);
        b.write(0xAB);
        b.write(0x55);
        b.write((len >> 8) & 0xFF);
        b.write(len & 0xFF);
        b.write(cmd & 0xFF);
        int crc = cmd & 0xFF;
        for (byte x : payload) {
            crc = (crc + (x & 0xFF)) & 0xFF;
        }
        b.write(payload, 0, payload.length);
        b.write(crc);
        return b.toByteArray();
    }

    public void sendCommand(int cmd, byte[] payload) {
        final byte[] frame = commandFrame(cmd, payload == null ? new byte[0] : payload);
        main.post(() -> {
            if (!connected || writeChar == null || gatt == null) {
                Log.w(TAG, "ble tx skipped (not connected) cmd=0x" + Integer.toHexString(cmd));
                return;
            }
            synchronized (writeQueue) {
                writeQueue.add(new Outgoing(cmd, frame));
            }
            drainWrites();
        });
    }

    /** Runs on main thread. */
    private void drainWrites() {
        if (writing) {
            return;
        }
        Outgoing o;
        synchronized (writeQueue) {
            o = writeQueue.poll();
        }
        if (o == null) {
            return;
        }
        if (!connected || writeChar == null || gatt == null) {
            clearWrites();
            return;
        }
        try {
            writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            writeChar.setValue(o.frame);
            boolean ok = gatt.writeCharacteristic(writeChar);
            Log.i(TAG, "ble tx cmd=0x" + Integer.toHexString(o.cmd) + " len=" + o.frame.length + " ok=" + ok);
            if (!ok) {
                main.postDelayed(this::drainWrites, 120);
                return;
            }
            writing = true;
            final int gen = ++writeGen;
            main.postDelayed(() -> {
                if (writing && writeGen == gen) {
                    Log.w(TAG, "ble tx callback timeout cmd=0x" + Integer.toHexString(o.cmd));
                    writing = false;
                    writeGen++;
                    drainWrites();
                }
            }, 1800);
        } catch (Throwable t) {
            Log.w(TAG, "ble tx error: " + t.getMessage());
            writing = false;
            main.postDelayed(this::drainWrites, 150);
        }
    }

    // ---------------- high level commands ----------------

    public void takePhoto(int param) {
        resetPhotoState(true);
        Log.i(TAG, "ble: TAKE_PHOTO param=0x" + Integer.toHexString(param));
        sendCommand(0x22, new byte[]{(byte) param});
    }

    public void startVideo() {
        Log.i(TAG, "ble: RECORD_VIDEO");
        sendCommand(0x23, new byte[]{0x00});
    }

    public void stopVideo() {
        Log.i(TAG, "ble: STOP_RECORD");
        sendCommand(0x24, new byte[]{0x00});
    }

    public void openWifi() {
        Log.i(TAG, "ble: OPEN_WIFI (AP)");
        sendCommand(0x39, new byte[]{0x30});
    }

    public void finishTransfer(boolean clearFiles) {
        Log.i(TAG, "ble: FILE_DOWNLOAD_FINISH clear=" + clearFiles);
        sendCommand(0x44, new byte[]{0x30, (byte) (clearFiles ? 0x00 : 0x01)});
    }

    public void queryBattery() {
        sendCommand(0x17, new byte[]{0x00});
    }

    /** Sets one of the glasses' internal volume channels (0 system, 1 media, 2 call). */
    public void setGlassesVolume(int type, int value) {
        Log.i(TAG, "ble: SET_VOLUME type=" + type + " value=" + value);
        sendCommand(0x70, new byte[]{(byte) (type & 0xFF), (byte) (value & 0xFF)});
    }

    /** Asks the glasses to report all three internal volume levels (reply 0x69). */
    public void queryGlassesVolume() {
        sendCommand(0x69, new byte[]{0x00});
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%02x", x & 0xFF));
        }
        return sb.toString();
    }

    public void sendSetTime() {
        try {
            java.util.Calendar c = java.util.Calendar.getInstance();
            int year = c.get(java.util.Calendar.YEAR) - 2000;
            int month = c.get(java.util.Calendar.MONTH) + 1;
            int day = c.get(java.util.Calendar.DAY_OF_MONTH);
            int hour = c.get(java.util.Calendar.HOUR_OF_DAY);
            int minute = c.get(java.util.Calendar.MINUTE);
            int second = c.get(java.util.Calendar.SECOND);
            sendCommand(0x59, new byte[]{(byte) year, (byte) month, (byte) day, (byte) hour, (byte) minute, (byte) second});
            Log.i(TAG, "ble: SET_TIME " + year + "-" + month + "-" + day + " " + hour + ":" + minute + ":" + second);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- notifications ----------------

    private void handleNotification(UUID uuid, byte[] value) {
        if (uuid == null || value == null || value.length == 0) {
            return;
        }
        if (PHOTO_CHAR.equals(uuid)) {
            handlePhotoPacket(value);
            return;
        }
        if (!NOTIFY_CHAR.equals(uuid)) {
            return;
        }
        // Command channel frames: AC 55 len(2) cmd payload... crc
        int off = 0;
        while (off + 6 <= value.length) {
            int hi = value[off] & 0xFF;
            int lo = value[off + 1] & 0xFF;
            if ((hi != 0xAC && hi != 0xAB) || lo != 0x55) {
                off++;
                continue;
            }
            int len = ((value[off + 2] & 0xFF) << 8) | (value[off + 3] & 0xFF);
            int total = 4 + len;
            if (len < 2 || off + total > value.length) {
                break;
            }
            int cmd = value[off + 4] & 0xFF;
            byte[] payload = Arrays.copyOfRange(value, off + 5, off + total - 1);
            int crc = cmd;
            for (byte x : payload) {
                crc = (crc + (x & 0xFF)) & 0xFF;
            }
            int gotCrc = value[off + total - 1] & 0xFF;
            Log.i(TAG, "ble rx cmd=0x" + Integer.toHexString(cmd) + " len=" + payload.length
                    + " crc=" + (crc == gotCrc ? "ok" : "bad(" + gotCrc + ")"));
            final int fcmd = cmd;
            final byte[] fpayload = payload;
            if (fcmd == 0x69 || fcmd == 0x70 || fcmd == 0x32) {
                Log.i(TAG, "ble rx VOLUME cmd=0x" + Integer.toHexString(fcmd) + " payload=" + hex(fpayload));
            }
            if (fcmd == 0x25) {
                String ssid = new String(fpayload, StandardCharsets.UTF_8).replace("\u0000", "").trim();
                Log.i(TAG, "ble rx WIFI SSID='" + ssid + "'");
            } else if (fcmd == 0x17) {
                if (fpayload.length >= 2) {
                    int percent = (fpayload[0] & 0x0F) * 10 + (fpayload[1] & 0x0F);
                    boolean charging = fpayload.length > 2 && fpayload[2] == 1;
                    Log.i(TAG, "ble rx BATTERY " + percent + "% charging=" + charging);
                    main.post(() -> listener.onBattery(percent, charging));
                }
            }
            main.post(() -> listener.onNotification(fcmd, fpayload));
            off += total;
        }
    }

    // ---------------- AA15 photo preview reassembly ----------------

    private void resetPhotoState(boolean expect) {
        main.removeCallbacks(expectTimeout);
        main.removeCallbacks(photoTimeout);
        photoBuffer = new byte[0];
        photoHighWater = 0;
        photoCapturing = false;
        photoChunkCount = 0;
        photoExpected = expect;
        if (expect) {
            main.postDelayed(expectTimeout, 12000);
        }
    }

    private void handlePhotoPacket(byte[] value) {
        if (value.length < 8 || (value[0] & 0xFF) != 0x52 || (value[1] & 0xFF) != 0x58) {
            return;
        }
        int len = ((value[2] & 0xFF) << 8) | (value[3] & 0xFF);
        int total = len + 6;
        if (len < 2 || value.length != total) {
            Log.w(TAG, "ble photo: bad frame len=" + value.length + " declared=" + len);
            return;
        }
        if ((value[value.length - 2] & 0xFF) != 0x58 || (value[value.length - 1] & 0xFF) != 0x52) {
            return;
        }
        int cmd = value[4] & 0xFF;
        byte[] payload = Arrays.copyOfRange(value, 5, value.length - 3);
        if (cmd == 0x97) {
            long size = payload.length >= 4 ? u32(payload, 0) : 0;
            int initial;
            if (size > 0 && size < 2_000_000) {
                initial = (int) size;
            } else if (payload.length >= 4) {
                int alt = ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
                initial = alt > 0 ? alt : 65536;
            } else {
                initial = 65536;
            }
            photoBuffer = new byte[Math.max(4096, initial)];
            photoHighWater = 0;
            photoChunkCount = 0;
            photoCapturing = true;
            main.removeCallbacks(expectTimeout);
            main.removeCallbacks(photoTimeout);
            main.postDelayed(photoTimeout, 3500);
            Log.i(TAG, "ble photo: START announced=" + size + " initial=" + initial);
        } else if (cmd == 0x98) {
            if (payload.length <= 4) {
                return;
            }
            int offset = (int) u32(payload, 0);
            int dataLen = payload.length - 4;
            if (offset < 0 || offset > 5_000_000 || dataLen <= 0) {
                return;
            }
            int need = offset + dataLen;
            if (need > photoBuffer.length) {
                int grow = Math.max(need, Math.min(5_000_000, Math.max(need + 4096, photoBuffer.length * 2)));
                photoBuffer = Arrays.copyOf(photoBuffer, grow);
            }
            System.arraycopy(payload, 4, photoBuffer, offset, dataLen);
            if (need > photoHighWater) {
                photoHighWater = need;
            }
            photoCapturing = true;
            photoChunkCount++;
            main.removeCallbacks(photoTimeout);
            main.removeCallbacks(expectTimeout);
            main.postDelayed(photoTimeout, 3500);
            long now = System.currentTimeMillis();
            if (now - lastPhotoLog > 600) {
                lastPhotoLog = now;
                Log.i(TAG, "ble photo: chunk#" + photoChunkCount + " off=" + offset + " len=" + dataLen
                        + " highWater=" + photoHighWater);
            }
        } else if (cmd == 0x99) {
            Log.i(TAG, "ble photo: END highWater=" + photoHighWater + " chunks=" + photoChunkCount);
            finishPhoto("end");
        }
    }

    private void finishPhoto(String reason) {
        main.removeCallbacks(photoTimeout);
        main.removeCallbacks(expectTimeout);
        boolean was = photoCapturing;
        photoCapturing = false;
        photoExpected = false;
        byte[] data = Arrays.copyOf(photoBuffer, Math.min(photoHighWater, photoBuffer.length));
        photoBuffer = new byte[0];
        photoHighWater = 0;
        photoChunkCount = 0;
        boolean jpeg = data.length > 100 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8;
        Log.i(TAG, "ble photo: finish reason=" + reason + " wasCapturing=" + was + " bytes=" + data.length
                + " jpeg=" + jpeg);
        if (jpeg) {
            lastPhotoPreview = data;
            lastPhotoTime = System.currentTimeMillis();
            main.post(() -> listener.onPhotoPreview(data, "ble " + data.length + "B"));
        }
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8) | (long) (b[off + 3] & 0xFF);
    }
}
