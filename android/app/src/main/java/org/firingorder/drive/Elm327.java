package org.firingorder.drive;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** A Bluetooth Classic (serial port profile) ELM327-style OBD adapter. */
final class Elm327 implements Closeable {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private BluetoothSocket socket;
    private InputStream in;
    private OutputStream out;
    String version = "";

    @SuppressLint("MissingPermission")      // the activity asks for BLUETOOTH_CONNECT before anything connects
    void connect(BluetoothDevice device) throws IOException {
        IOException first = null;
        for (int attempt = 0; attempt < 2; ++attempt) {
            try {
                socket = attempt == 0 ? device.createRfcommSocketToServiceRecord(SPP)
                                      : device.createInsecureRfcommSocketToServiceRecord(SPP);
                socket.connect();
                in = socket.getInputStream();
                out = socket.getOutputStream();
                return;
            } catch (IOException e) {
                if (first == null) first = e;
                close();
            }
        }
        throw first;
    }

    /** Sends one command and returns everything the adapter prints up to its ">" prompt. */
    String cmd(String command, int timeoutMs) throws IOException {
        if (in == null || out == null) throw new IOException("not connected");
        while (in.available() > 0) in.read();                           // drop anything left over
        out.write((command + "\r").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        final StringBuilder sb = new StringBuilder(96);
        final long end = System.nanoTime() + timeoutMs * 1000000L;
        while (true) {
            if (in.available() > 0) {
                final int c = in.read();
                if (c < 0) throw new IOException("adapter closed the connection");
                if (c == '>') break;
                if (c != 0) sb.append((char) c);
            } else {
                if (System.nanoTime() > end) throw new IOException("adapter did not answer \"" + command + "\"");
                try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("stopped"); }
            }
        }
        return sb.toString().trim();
    }

    /** Resets the adapter and sets it up for 11-bit, 500 kbit/s CAN with headers shown. */
    void init() throws IOException {
        try { cmd("ATZ", 4000); } catch (IOException e) { cmd("ATZ", 4000); }        // the first try can meet a half-sent line
        cmd("ATE0", 1500);
        version = cmd("ATI", 1500).replace("\r", " ").trim();
        cmd("ATL0", 1500);
        cmd("ATS0", 1500);
        cmd("ATH1", 1500);
        cmd("ATSP6", 1500);
        cmd("ATAT1", 1500);
    }

    /** Talk to one ECU: tx "7E2" and rx "7EA", say. */
    void address(String tx, String rx) throws IOException {
        cmd("ATSH" + tx, 1500);
        cmd("ATCRA" + rx, 1500);
    }

    @Override public void close() {
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        socket = null; in = null; out = null;
    }
}
