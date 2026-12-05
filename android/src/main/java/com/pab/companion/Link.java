package com.pab.companion;

import java.util.Base64;
import org.json.JSONObject;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

final class Link {
    private final URL endpoint;
    private final String token;
    private final String id;
    private final SSLContext tls;
    private final String pin;
    final String namespace;

    Link(String code, String id) throws Exception {
        if (!code.startsWith("PAB1.") || code.length() > 2048) {
            throw new IOException("페어링 코드 형식을 확인해 주세요.");
        }
        this.id = id;
        JSONObject config = new JSONObject(new String(
                Base64.getUrlDecoder().decode(code.substring(5)),
                StandardCharsets.UTF_8));
        endpoint = new URL(config.getString("url"));
        token = config.getString("token");
        pin = config.getString("pin");
        if (!endpoint.getProtocol().equals("https") || !endpoint.getHost().matches("[0-9.]+")
                || endpoint.getPort() < 1 || endpoint.getUserInfo() != null || !endpoint.getFile().isEmpty()
                || endpoint.getRef() != null || !pin.matches("[a-f0-9]{64}") || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new IOException("페어링 주소를 확인해 주세요.");
        }
        namespace = pin.substring(0, 20);
        tls = tls(pin, null);
    }

    String host() { return endpoint.getHost(); }
    int port() { return endpoint.getPort(); }
    /** USB pairs through the adb reverse forward on the phone's own loopback address. */
    boolean usb() { return endpoint.getHost().equals("127.0.0.1"); }

    /** The stored pairing for the same PC (same certificate and token) at a new address. */
    String code(String host) throws Exception {
        URL moved = new URL("https", host, endpoint.getPort(), "");
        JSONObject trusted = new JSONObject().put("url", moved.toString()).put("pin", pin).put("token", token);
        return "PAB1." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(trusted.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Asks the local network where the PC with this certificate is now. Only the PC answers, and the
     * answer is just a hint: every later request still requires the pinned certificate.
     */
    static String discover(String namespace, int port) {
        StringBuilder text = new StringBuilder("AUTOPIXEL-FIND 1 ").append(namespace);
        while (text.length() < 64) text.append(' ');
        byte[] request = text.toString().getBytes(StandardCharsets.US_ASCII);
        String expected = "AUTOPIXEL-HERE 1 " + namespace + " " + port;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(1500);
            for (InetAddress target : broadcastTargets()) {
                try { socket.send(new DatagramPacket(request, request.length, target, port)); }
                catch (IOException ignored) { /* try the other interfaces */ }
            }
            String host = answer(socket, expected);
            if (host != null) return host;
            // Some Wi-Fi networks drop broadcasts between devices: ask each address of the local subnet directly.
            int sent = 0;
            for (InetAddress target : subnetHosts()) {
                try { socket.send(new DatagramPacket(request, request.length, target, port)); }
                catch (IOException ignored) { /* a full send buffer drops one probe; the next round asks again */ }
                if (++sent % 64 == 0) Thread.sleep(5);
            }
            return answer(socket, expected);
        } catch (IOException ignored) {
            // No network: the next attempt asks again.
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /** Waits up to 3 s for the exact reply of the pinned PC and returns its address. */
    private static String answer(DatagramSocket socket, String expected) throws IOException {
        long until = System.currentTimeMillis() + 3000;
        byte[] buffer = new byte[256];
        while (System.currentTimeMillis() < until) {
            DatagramPacket answer = new DatagramPacket(buffer, buffer.length);
            try { socket.receive(answer); } catch (SocketTimeoutException timeout) { break; }
            String reply = new String(answer.getData(), 0, answer.getLength(), StandardCharsets.US_ASCII);
            if (reply.equals(expected) && answer.getAddress() instanceof Inet4Address) {
                return answer.getAddress().getHostAddress();
            }
        }
        return null;
    }

    /** Every other address of this phone's IPv4 subnets, for subnets of at most 1024 addresses (/22 or smaller). */
    private static List<InetAddress> subnetHosts() throws IOException {
        List<InetAddress> hosts = new ArrayList<>();
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                if (!(address.getAddress() instanceof Inet4Address)) continue;
                int prefix = address.getNetworkPrefixLength();
                if (prefix < 22 || prefix > 30) continue;
                byte[] own = address.getAddress().getAddress();
                int self = ((own[0] & 0xff) << 24) | ((own[1] & 0xff) << 16) | ((own[2] & 0xff) << 8) | (own[3] & 0xff);
                int mask = -1 << (32 - prefix);
                int base = self & mask, size = 1 << (32 - prefix);
                for (int i = 1; i < size - 1; i++) {
                    int value = base + i;
                    if (value == self) continue;
                    hosts.add(InetAddress.getByAddress(new byte[]{(byte) (value >>> 24), (byte) (value >>> 16),
                            (byte) (value >>> 8), (byte) value}));
                }
            }
        }
        return hosts;
    }

    private static List<InetAddress> broadcastTargets() throws IOException {
        List<InetAddress> targets = new ArrayList<>();
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                if (address.getBroadcast() != null && !targets.contains(address.getBroadcast())) targets.add(address.getBroadcast());
            }
        }
        targets.add(InetAddress.getByName("255.255.255.255"));
        return targets;
    }

    /** The PC's short explanation sent with an error status, if any. */
    static String errorText(HttpsURLConnection conn) {
        try (InputStream in = conn.getErrorStream()) {
            if (in == null) return "";
            return new String(read(in, 4096), StandardCharsets.UTF_8).trim();
        } catch (IOException error) {
            return "";
        }
    }

    static SSLContext tls(String pin, AtomicReference<String> captured) throws Exception {
        TrustManager[] trust = {new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException("Server certificate required");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0) throw new CertificateException("PC certificate missing");
                    chain[0].checkValidity();
                    String actual = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
                    if (pin != null && !MessageDigest.isEqual(pin.getBytes(StandardCharsets.US_ASCII),
                            actual.getBytes(StandardCharsets.US_ASCII))) {
                        throw new CertificateException("PC certificate fingerprint changed");
                    }
                    if (captured != null && !captured.compareAndSet(null, actual) && !actual.equals(captured.get())) {
                        throw new CertificateException("PC certificate changed during pairing");
                    }
                } catch (CertificateException e) {
                    throw e;
                } catch (Exception e) {
                    throw new CertificateException(e);
                }
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trust, null);
        return tls;
    }

    static HttpsURLConnection direct(URL endpoint, String path, SSLContext tls) throws IOException {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(endpoint, path).openConnection(Proxy.NO_PROXY);
        conn.setSSLSocketFactory(tls.getSocketFactory());
        // Pairing authenticates the captured certificate. Subsequent requests require that exact pin.
        conn.setHostnameVerifier((host, session) -> host.equals(endpoint.getHost()));
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(20000);
        return conn;
    }

    HttpsURLConnection connect(String path) throws IOException {
        HttpsURLConnection conn = direct(endpoint, path, tls);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-Device", id);
        return conn;
    }
    JSONObject sync(JSONObject report) throws Exception {
        HttpsURLConnection conn = connect("/v1/sync");
        try {
            byte[] data = report.toString().getBytes(StandardCharsets.UTF_8);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setFixedLengthStreamingMode(data.length);
            try (java.io.OutputStream out = conn.getOutputStream()) { out.write(data); }
            int status = conn.getResponseCode();
            if (status == 426) throw new IOException("윈도우와 픽셀 앱을 같은 버전으로 업데이트해 주세요.");
            if (status == 401) throw new IOException("PC에서 연결이 해제되었습니다 · 새 연결 코드로 다시 연결해 주세요.");
            if (status == 409) throw new IOException("PC가 이 픽셀과 연결되어 있지 않습니다 · 다시 연결해 주세요.");
            if (status != 200) throw new IOException("윈도우 응답 " + status);
            try (InputStream in = conn.getInputStream()) {
                return new JSONObject(new String(read(in, 4 << 20), StandardCharsets.UTF_8));
            }
        } finally {
            conn.disconnect();
        }
    }
    static byte[] read(InputStream in, int limit) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (n > limit - out.size()) throw new IOException("응답이 너무 큽니다.");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
    static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int value = b & 255;
            s.append(Character.forDigit(value >>> 4, 16)).append(Character.forDigit(value & 15, 16));
        }
        return s.toString();
    }
}
