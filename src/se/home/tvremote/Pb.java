package se.home.tvremote;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tiny protobuf encoder/decoder: just enough for the Android TV Remote v2 protocol. */
final class Pb {
    private final ByteArrayOutputStream b = new ByteArrayOutputStream();

    private void raw(long v) {
        while ((v & ~0x7FL) != 0) { b.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
        b.write((int) v);
    }
    Pb num(int field, long v) { raw((long) field << 3); raw(v); return this; }
    Pb bytes(int field, byte[] d) { raw(((long) field << 3) | 2); raw(d.length); b.write(d, 0, d.length); return this; }
    Pb str(int field, String s) { return bytes(field, s.getBytes(StandardCharsets.UTF_8)); }
    Pb msg(int field, Pb m) { return bytes(field, m.toBytes()); }
    byte[] toBytes() { return b.toByteArray(); }
    byte[] frame() {
        byte[] d = toBytes();
        Pb p = new Pb(); p.raw(d.length); p.b.write(d, 0, d.length);
        return p.toBytes();
    }

    static final class Msg {
        final Map<Integer, List<Object>> f = new HashMap<>();
        boolean has(int n) { return f.containsKey(n); }
        long num(int n, long def) {
            List<Object> l = f.get(n);
            if (l == null) return def;
            Object o = l.get(0);
            return o instanceof Long ? (Long) o : def;
        }
        byte[] bytes(int n) {
            List<Object> l = f.get(n);
            if (l == null) return null;
            Object o = l.get(0);
            return o instanceof byte[] ? (byte[]) o : null;
        }
        Msg sub(int n) { byte[] d = bytes(n); return parse(d == null ? new byte[0] : d); }
        String str(int n) { byte[] d = bytes(n); return d == null ? null : new String(d, StandardCharsets.UTF_8); }
    }

    static Msg parse(byte[] d) {
        Msg m = new Msg();
        int[] p = {0};
        try {
            while (p[0] < d.length) {
                long tag = readVar(d, p);
                int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
                Object v;
                if (wt == 0) v = readVar(d, p);
                else if (wt == 2) {
                    int len = (int) readVar(d, p);
                    v = Arrays.copyOfRange(d, p[0], p[0] + len);
                    p[0] += len;
                } else if (wt == 1) { p[0] += 8; continue; }
                else if (wt == 5) { p[0] += 4; continue; }
                else break;
                List<Object> l = m.f.get(fn);
                if (l == null) { l = new ArrayList<>(); m.f.put(fn, l); }
                l.add(v);
            }
        } catch (RuntimeException ignored) { }
        return m;
    }

    private static long readVar(byte[] d, int[] p) {
        long r = 0; int s = 0;
        while (true) {
            int c = d[p[0]++] & 0xFF;
            r |= (long) (c & 0x7F) << s;
            if ((c & 0x80) == 0) return r;
            s += 7;
        }
    }

    static byte[] readFrame(InputStream in) throws IOException {
        long len = 0; int s = 0;
        while (true) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            len |= (long) (c & 0x7F) << s;
            if ((c & 0x80) == 0) break;
            s += 7;
        }
        if (len > 1_000_000) throw new IOException("frame too big");
        byte[] d = new byte[(int) len];
        new DataInputStream(in).readFully(d);
        return d;
    }
}
