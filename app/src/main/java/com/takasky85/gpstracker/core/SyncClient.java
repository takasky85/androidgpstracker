package com.takasky85.gpstracker.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Talks to the RustyMaps desktop app over the home WiFi: finds it, pairs with a typed code and
 * sends KML files signed with the key both sides derived. No Android classes, so it is tested
 * with plain Java. The protocol is described at the top of the desktop app's phonesync.rs.
 */
public final class SyncClient {
    public static final int PORT = 47680;

    /** A computer found on the network. */
    public static final class Desktop {
        public final String host;
        public final int port;
        public final String id;
        public final String name;

        public Desktop(String host, int port, String id, String name) {
            this.host = host;
            this.port = port;
            this.id = id;
            this.name = name;
        }
    }

    /** What pairing produced. */
    public static final class Pairing {
        public final String desktopId;
        public final String desktopName;
        public final String keyHex;

        Pairing(String desktopId, String desktopName, String keyHex) {
            this.desktopId = desktopId;
            this.desktopName = desktopName;
            this.keyHex = keyHex;
        }
    }

    /** The computer answered, but not with "ok". */
    public static final class Refused extends IOException {
        public final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private SyncClient() {}

    // ---------------------------------------------------------------- crypto

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] hmac(byte[] key, String message) {
        return hmac(key, message.getBytes(StandardCharsets.UTF_8));
    }

    public static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    public static byte[] fromHex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** Upper case, letters and digits only: "abcd-efgh" becomes "ABCDEFGH". */
    public static String normalizeCode(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c >= 'a' && c <= 'z') b.append((char) (c - 32));
            else if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) b.append(c);
        }
        return b.toString();
    }

    /** The slow step that turns the short code into a key (20,000 rounds, same as the desktop). */
    public static byte[] stretch(String code) {
        byte[] c = code.getBytes(StandardCharsets.UTF_8);
        Mac mac;
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(c, "HmacSHA256"));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        byte[] k = mac.doFinal("rmaps-v1".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i < 20_000; i++) k = mac.doFinal(k);
        return k;
    }

    public static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return hex(b);
    }

    // ---------------------------------------------------------------- finding the computer

    /** Parses "RMAPS1 HERE port id name", or returns null. */
    public static Desktop parseHere(String host, String text) {
        String[] p = text.trim().split(" ", 5);
        if (p.length < 4 || !p[0].equals("RMAPS1") || !p[1].equals("HERE")) return null;
        try {
            return new Desktop(host, Integer.parseInt(p[2]), p[3], p.length > 4 ? p[4] : "Computer");
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Every address a broadcast on this device's networks should go to. */
    public static List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null && !out.contains(ia.getBroadcast())) out.add(ia.getBroadcast());
                    // Some phones report no broadcast address: work it out from the netmask.
                    InetAddress b = computedBroadcast(ia);
                    if (b != null && !out.contains(b)) out.add(b);
                }
            }
        } catch (IOException ignored) {
            // fall through to the general broadcast address
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (IOException ignored) {
            // cannot happen for a literal address
        }
        return out;
    }

    static InetAddress computedBroadcast(InterfaceAddress ia) {
        if (!(ia.getAddress() instanceof Inet4Address)) return null;
        int prefix = ia.getNetworkPrefixLength();
        if (prefix < 8 || prefix > 30) return null;
        byte[] a = ia.getAddress().getAddress();
        int ip = ((a[0] & 255) << 24) | ((a[1] & 255) << 16) | ((a[2] & 255) << 8) | (a[3] & 255);
        int mask = -1 << (32 - prefix);
        int bc = ip | ~mask;
        try {
            return InetAddress.getByAddress(new byte[]{(byte) (bc >>> 24), (byte) (bc >>> 16), (byte) (bc >>> 8), (byte) bc});
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Asks the network "who is RustyMaps?" and collects the answers for `waitMs`.
     * `targets` are where to send (broadcast addresses, or one computer's address); `port` is the
     * discovery port (normally {@link #PORT}).
     */
    public static List<Desktop> discover(List<InetAddress> targets, int port, int waitMs) {
        Map<String, Desktop> found = new LinkedHashMap<>();
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.setSoTimeout(250);
            byte[] ask = "RMAPS1 WHO".getBytes(StandardCharsets.US_ASCII);
            long end = System.currentTimeMillis() + waitMs;
            long nextAsk = 0;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= nextAsk) {
                    for (InetAddress a : targets) {
                        try {
                            s.send(new DatagramPacket(ask, ask.length, a, port));
                        } catch (IOException ignored) {
                            // that network may not allow broadcasts; the others still can
                        }
                    }
                    nextAsk = System.currentTimeMillis() + 700;
                }
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(in);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                Desktop d = parseHere(in.getAddress().getHostAddress(),
                        new String(in.getData(), 0, in.getLength(), StandardCharsets.UTF_8));
                if (d != null) found.put(d.id, d);
            }
        } catch (IOException e) {
            // no network: nothing found
        }
        return new ArrayList<>(found.values());
    }

    public static List<Desktop> discover(int waitMs) {
        return discover(broadcastAddresses(), PORT, waitMs);
    }

    /** Asks one address directly over TCP ("GET /hello"); null if nothing there answers. */
    public static Desktop hello(String host, int port, int connectMs) {
        try {
            Response r = request(host, port, "GET", "/hello", new HashMap<>(), new byte[0], connectMs, 2000);
            return r.status == 200 ? parseHere(host, r.body) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Looks for one computer at a known address (typed in by hand). Goes straight to it, so it works
     * even when the network search is blocked; falls back to the search for the odd network.
     */
    public static Desktop probe(String host, int waitMs) {
        host = host.trim();
        if (host.isEmpty()) return null;
        // the computer uses the next free port if the first is taken
        for (int k = 0; k < 10; k++) {
            Desktop d = hello(host, PORT + k, 1500);
            if (d != null) return d;
        }
        try {
            List<InetAddress> t = new ArrayList<>();
            t.add(InetAddress.getByName(host));
            List<Desktop> d = discover(t, PORT, waitMs);
            return d.isEmpty() ? null : d.get(0);
        } catch (IOException e) {
            return null;
        }
    }

    /** The /24 neighbourhoods of this device's WiFi addresses, as lists of addresses to try. */
    static List<String> neighbours() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    byte[] a = ia.getAddress().getAddress();
                    if (a[0] == 127 || (a[0] & 255) == 169) continue;
                    for (int h = 1; h < 255; h++) {
                        if (h == (a[3] & 255)) continue;
                        String ip = (a[0] & 255) + "." + (a[1] & 255) + "." + (a[2] & 255) + "." + h;
                        if (!out.contains(ip)) out.add(ip);
                    }
                }
            }
        } catch (IOException ignored) {
            // nothing to scan
        }
        return out;
    }

    /**
     * Second way to look: ask every address on the local network directly over TCP. Slower than
     * the broadcast, but it needs nothing from the router.
     */
    public static List<Desktop> scan(int waitMs) {
        return scan(neighbours(), PORT, waitMs);
    }

    public static List<Desktop> scan(List<String> hosts, int port, int waitMs) {
        Map<String, Desktop> found = new LinkedHashMap<>();
        if (hosts.isEmpty()) return new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(64);
        try {
            List<Callable<Desktop>> jobs = new ArrayList<>();
            for (String h : hosts) jobs.add(() -> hello(h, port, 400));
            for (Future<Desktop> f : pool.invokeAll(jobs, waitMs, TimeUnit.MILLISECONDS)) {
                if (f.isCancelled()) continue;
                try {
                    Desktop d = f.get();
                    if (d != null) found.put(d.id, d);
                } catch (java.util.concurrent.ExecutionException ignored) {
                    // that address just did not answer
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return new ArrayList<>(found.values());
    }

    // ---------------------------------------------------------------- HTTP (by hand: one request per connection)

    static final class Response {
        int status;
        String body;
    }

    static Response request(String host, int port, String method, String path,
                            Map<String, String> headers, byte[] body) throws IOException {
        return request(host, port, method, path, headers, body, 3000, 15000);
    }

    static Response request(String host, int port, String method, String path,
                            Map<String, String> headers, byte[] body,
                            int connectMs, int readMs) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), connectMs);
            s.setSoTimeout(readMs);
            StringBuilder h = new StringBuilder();
            h.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            h.append("Host: ").append(host).append("\r\n");
            h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("Connection: close\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            h.append("\r\n");
            OutputStream out = s.getOutputStream();
            out.write(h.toString().getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
            String text = all.toString("UTF-8");
            int split = text.indexOf("\r\n\r\n");
            if (!text.startsWith("HTTP/1.") || split < 0) throw new IOException("Unexpected answer");
            Response r = new Response();
            String[] first = text.substring(0, text.indexOf("\r\n")).split(" ");
            r.status = Integer.parseInt(first[1]);
            r.body = text.substring(split + 4);
            return r;
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            throw new IOException("Unexpected answer", e);
        }
    }

    static Map<String, String> fields(String body) {
        Map<String, String> m = new HashMap<>();
        for (String line : body.split("\n")) {
            int i = line.indexOf('=');
            if (i > 0) m.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
        return m;
    }

    // ---------------------------------------------------------------- pairing and sending

    /** Pairs with the computer using the code it is showing. Throws {@link Refused} for a wrong code. */
    public static Pairing pair(Desktop d, String phoneId, String phoneName, String typedCode) throws IOException {
        String code = normalizeCode(typedCode);
        byte[] pk = stretch(code);
        String nonce = randomHex(16);
        String name = phoneName.replace('\n', ' ').replace('\r', ' ').replace('|', ' ').trim();
        String proof = hex(hmac(pk, "pair|" + phoneId + "|" + nonce));
        String body = "phone=" + phoneId + "\nname=" + name + "\nnonce=" + nonce + "\nproof=" + proof + "\n";
        Response r = request(d.host, d.port, "POST", "/pair", new HashMap<>(), body.getBytes(StandardCharsets.UTF_8));
        if (r.status != 200) throw new Refused(r.status, r.body.trim());
        Map<String, String> f = fields(r.body);
        String dn = f.get("nonce");
        String want = hex(hmac(pk, "desk|" + nonce + "|" + dn));
        if (dn == null || !want.equals(f.get("proof"))) {
            throw new IOException("That computer did not prove it knows the code");
        }
        String key = hex(hmac(pk, "key|" + nonce + "|" + dn));
        String id = f.get("desk") == null ? d.id : f.get("desk");
        String dname = f.get("name") == null ? d.name : f.get("name");
        return new Pairing(id, dname, key);
    }

    private static Map<String, String> auth(String phoneId, String keyHex, String message, long timeSec) {
        Map<String, String> h = new HashMap<>();
        h.put("X-Phone", phoneId);
        h.put("X-Time", Long.toString(timeSec));
        h.put("X-Sig", hex(hmac(fromHex(keyHex), message)));
        return h;
    }

    /** True when the computer knows this phone. */
    public static boolean ping(String host, int port, String phoneId, String keyHex) throws IOException {
        long t = System.currentTimeMillis() / 1000;
        Response r = request(host, port, "GET", "/ping", auth(phoneId, keyHex, "ping|" + t, t), new byte[0]);
        return r.status == 200;
    }

    /**
     * Sends one KML file. `versionSec` says how new this copy is (the file's modified time), so a
     * late old copy cannot replace a newer one. Throws {@link Refused} if the computer says no.
     */
    public static void put(String host, int port, String phoneId, String keyHex, String fileName,
                           long versionSec, byte[] kml) throws IOException {
        String message = "put|" + fileName + "|" + versionSec + "|" + hex(sha256(kml));
        Response r = request(host, port, "PUT", "/track/" + fileName,
                auth(phoneId, keyHex, message, versionSec), kml);
        // 409 means the computer already has this or a newer copy: nothing more to do
        if (r.status != 200 && r.status != 409) throw new Refused(r.status, r.body.trim());
    }
}
