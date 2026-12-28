package com.rnppawungs.label;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.SystemClock;

import java.io.IOException;
import java.util.UUID;

/** One Bluetooth serial (SPP) connection. All methods except the constructor run on the caller's worker thread. */
@SuppressLint("MissingPermission")   // MainActivity asks for BLUETOOTH_CONNECT before it creates a Printer
final class Printer {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final Runnable onLost;
    private volatile BluetoothSocket socket;
    private long lastWrite;

    Printer(Runnable onLost) {
        this.onLost = onLost;
    }

    /**
     * Right after another connection ended the printer refuses the next one for a moment, so a quick refusal is tried
     * again. A printer that is off takes long to fail and is not tried again.
     */
    void connect(BluetoothDevice device) throws IOException {
        long start = SystemClock.elapsedRealtime();
        for (int attempt = 1; ; attempt++) {
            // The channel comes from the printer's own service record. Insecure: works with modules that lack encryption.
            BluetoothSocket s = attempt % 2 == 1
                    ? device.createRfcommSocketToServiceRecord(SPP)
                    : device.createInsecureRfcommSocketToServiceRecord(SPP);
            try {
                s.connect();
                socket = s;
                watch(s);
                return;
            } catch (IOException e) {
                quietly(s);
                if (attempt == 4 || SystemClock.elapsedRealtime() - start > 8000) throw e;
                SystemClock.sleep(1000);
            }
        }
    }

    void write(byte[] data) throws IOException {
        if (socket == null) throw new IOException("not connected");
        socket.getOutputStream().write(data);
        lastWrite = SystemClock.elapsedRealtime();
    }

    void close() {
        BluetoothSocket s = socket;
        if (s == null) return;
        // Closing at once can drop what the radio has not sent yet.
        long left = lastWrite == 0 ? 0 : lastWrite + 1500 - SystemClock.elapsedRealtime();
        if (left > 0) SystemClock.sleep(left);
        socket = null;
        quietly(s);
    }

    /** Reads and ignores what the printer says; the read fails when the connection is gone. */
    private void watch(BluetoothSocket s) {
        Thread t = new Thread(() -> {
            byte[] b = new byte[256];
            try {
                while (s.getInputStream().read(b) >= 0) { }
            } catch (IOException ignored) { }
            if (s == socket) onLost.run();   // not when close() ended it
        }, "printer-watch");
        t.setDaemon(true);
        t.start();
    }

    private static void quietly(BluetoothSocket s) {
        try {
            s.close();
        } catch (IOException ignored) { }
    }
}
