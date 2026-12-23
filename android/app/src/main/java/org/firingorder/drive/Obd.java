package org.firingorder.drive;

import java.util.ArrayList;
import java.util.List;

/** Decodes what an ELM327 adapter prints. No Android classes in here, so it can be tested on any computer. */
final class Obd {
    private Obd() {}

    static final class Reading {
        double kmh, pedal01;
        boolean brake;
        int gear = -1;          // -1 unknown, 0 park or neutral, 1.. gear
    }

    /** The data bytes of each CAN frame from ECU rxId, e.g. "7EA", in the order they arrived. Headers must be on (ATH1). */
    static List<byte[]> frames(String raw, String rxId) {
        final List<byte[]> out = new ArrayList<>();
        for (String line : raw.split("[\r\n]+")) {
            final String s = line.replace(" ", "").replace(">", "").toUpperCase();
            if (!s.startsWith(rxId)) continue;
            final String hex = s.substring(rxId.length());
            if (hex.length() < 2 || hex.length() % 2 != 0 || !hex.matches("[0-9A-F]+")) continue;
            final byte[] b = new byte[hex.length() / 2];
            for (int i = 0; i < b.length; ++i) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            out.add(b);
        }
        return out;
    }

    /**
     * Puts a reply that may span several frames (ISO 15765-2) back together.
     * Returns the longest complete reply, starting at its service byte, or null if there is none.
     */
    static byte[] reply(String raw, String rxId) {
        byte[] best = null, buf = null;
        int have = 0, next = 1;
        for (byte[] f : frames(raw, rxId)) {
            final int type = (f[0] & 0xF0) >> 4;
            if (type == 0) {                                            // single frame
                final int len = f[0] & 0x0F;
                if (len >= 1 && len <= f.length - 1 && (best == null || len > best.length)) {
                    best = new byte[len]; System.arraycopy(f, 1, best, 0, len);
                }
                buf = null;
            } else if (type == 1 && f.length >= 3) {                    // first frame
                final int len = ((f[0] & 0x0F) << 8) | (f[1] & 0xFF);
                buf = new byte[len];
                have = Math.min(len, f.length - 2);
                System.arraycopy(f, 2, buf, 0, have);
                next = 1;
            } else if (type == 2 && buf != null) {                      // the frames that follow
                if ((f[0] & 0x0F) != (next & 0x0F)) { buf = null; continue; }
                final int n = Math.min(buf.length - have, f.length - 1);
                System.arraycopy(f, 1, buf, have, n);
                have += n; ++next;
            }
            if (buf != null && have >= buf.length) { if (best == null || buf.length > best.length) best = buf; buf = null; }
        }
        return best;
    }

    static int frameCount(String raw, String rxId) { return frames(raw, rxId).size(); }

    private static int le16(byte[] p, int i) { return (p[i] & 0xFF) | ((p[i + 1] & 0xFF) << 8); }

    /** Hyundai E-GMP drive controller (7E2), data 22 E004: accelerator pedal and road speed. */
    static Reading parseE004(byte[] p) {
        if (p == null || p.length < 15 || (p[0] & 0xFF) != 0x62 || (p[1] & 0xFF) != 0xE0 || (p[2] & 0xFF) != 0x04) return null;
        final Reading r = new Reading();
        r.pedal01 = Math.min(1.0, le16(p, 11) / 512.0 / 100.0);
        r.kmh = Math.abs((short) le16(p, 13) * 0.015625);
        return r;
    }

    /**
     * Hyundai/Kia drive controller (7E2), service 21 01: selector position and brake.
     * Only trusted when exactly one of P, R, N, D is set. Returns {gear (0 for P or N, -1 for R or D), brake 0/1} or null.
     */
    static int[] parse2101(byte[] p) {
        if (p == null || p.length < 9 || (p[0] & 0xFF) != 0x61 || (p[1] & 0xFF) != 0x01) return null;
        final int sel = p[7] & 0x0F;                                    // D 8, N 4, R 2, P 1
        if (Integer.bitCount(sel) != 1) return null;
        return new int[] { (sel == 4 || sel == 1) ? 0 : -1, (p[8] & 0x02) != 0 ? 1 : 0 };
    }

    /** Standard OBD 01 0D: road speed in km/h, or -1. */
    static double parseSpeed010D(String raw) {
        final String s = raw.replace(" ", "").replace("\r", "\n").toUpperCase();
        final int i = s.indexOf("410D");
        if (i < 0 || s.length() < i + 6) return -1;
        try { return Integer.parseInt(s.substring(i + 4, i + 6), 16); } catch (NumberFormatException e) { return -1; }
    }
}
