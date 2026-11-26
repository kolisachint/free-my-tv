package io.freemytv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;

/** HTTP for the home data: timeouts (connect 8 s, read 15 s), gzip, redirects, cancellable. Never logs URLs with keys. */
final class Net {
    private Net() {}

    private static final java.util.concurrent.atomic.AtomicInteger PART_ID = new java.util.concurrent.atomic.AtomicInteger();
    private static final int[] NO_ANSWERS = {};

    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String what) {
            super(what + " returned HTTP " + code);
            this.code = code;
        }
    }

    /**
     * Stops the requests made with it: the ones open are cut, later ones throw at once. Carries its own timeouts.
     */
    static final class Cancel {
        private final List<Socket> open = new ArrayList<>();
        private volatile boolean cancelled;
        final int connectMs, readMs;

        Cancel() { this(8000, 15000); }

        Cancel(int connectMs, int readMs) {
            this.connectMs = connectMs;
            this.readMs = readMs;
        }

        boolean isCancelled() { return cancelled; }

        void cancel() {
            List<Socket> copy;
            synchronized (open) {
                cancelled = true;
                copy = new ArrayList<>(open);
            }
            for (Socket s : copy) closeQuietly(s);
        }

        private void add(Socket s) throws IOException {
            synchronized (open) {
                if (cancelled) throw new IOException("cancelled");
                open.add(s);
            }
        }

        private void remove(Socket s) {
            synchronized (open) { open.remove(s); }
        }
    }

    /** GET; `headers` are name, value pairs. `what` names the service in errors ("TMDB"). */
    static String get(String url, String what, Cancel cancel, String... headers) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        exchange(url, null, what, cancel, headers, body, NO_ANSWERS);
        return body.toString(StandardCharsets.UTF_8.name());
    }

    /** POST with a JSON body. The answers with a code in `answers` are returned too (JustWatch's 400 lists its errors). */
    static String postJson(String url, String json, String what, Cancel cancel, int... answers) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        exchange(url, json, what, cancel, new String[] {"Content-Type", "application/json"}, out, answers);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /**
     * One request, its answer copied to `sink`: a GET when body is null, else a POST with that JSON body. HTTP/1.0: one
     * request per connection, the body ends when it closes. Redirects (301, 302, 303, 307, 308) are followed, up to 5,
     * http to https too (a 303 turns a POST into a GET); headers go only to the first host. Answers other than 200 are
     * HttpError, unless their code is in `answers`. The certificate and the host name are checked like
     * HttpsURLConnection does.
     */
    private static void exchange(String url, String body, String what, Cancel cancel, String[] headers, OutputStream sink,
            int[] answers) throws IOException {
        Cancel c = cancel != null ? cancel : new Cancel();
        String firstHost = new URL(url).getHost();
        for (int hops = 0; hops < 5; hops++) {
            URL u = new URL(url);
            Map<String, String> head = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            head.put("Accept-Encoding", "gzip");
            head.put("Accept", "application/json, image/*");
            head.put("User-Agent", "FreeMyTV");
            if (firstHost.equalsIgnoreCase(u.getHost())) {   // never send Authorization elsewhere
                for (int i = 0; i + 1 < headers.length; i += 2) head.put(headers[i], headers[i + 1]);
            }
            Socket raw = connect(u, what, c);
            try {
                Socket conn = "https".equalsIgnoreCase(u.getProtocol()) ? tls(raw, u, what) : raw;
                String host = u.getPort() < 0 ? u.getHost() : u.getHost() + ":" + u.getPort();
                StringBuilder req = new StringBuilder(body == null ? "GET " : "POST ")
                        .append(u.getFile().isEmpty() ? "/" : u.getFile()).append(" HTTP/1.0\r\nHost: ").append(host).append("\r\n");
                for (Map.Entry<String, String> h : head.entrySet()) req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
                byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
                if (body != null) req.append("Content-Length: ").append(bytes.length).append("\r\n");
                OutputStream out = conn.getOutputStream();
                out.write(req.append("Connection: close\r\n\r\n").toString().getBytes(StandardCharsets.UTF_8));
                if (body != null) out.write(bytes);
                out.flush();
                InputStream in = new java.io.BufferedInputStream(conn.getInputStream());
                String status = line(in);   // "HTTP/1.1 200 OK"
                String[] parts = status.split(" ");
                int code = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                boolean gzip = false;
                long length = -1;
                String location = null;
                for (String h = line(in); !h.isEmpty(); h = line(in)) {
                    String lower = h.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("content-encoding:") && lower.contains("gzip")) gzip = true;
                    else if (lower.startsWith("content-length:")) length = Long.parseLong(lower.substring(15).trim());
                    else if (lower.startsWith("location:")) location = h.substring(9).trim();
                }
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (location == null) throw new IOException("redirect without a place");
                    url = new URL(u, location).toString();
                    if (code == 303) body = null;
                    continue;
                }
                if (code != 200 && !listed(answers, code)) throw new HttpError(code, what);
                CountingStream counted = new CountingStream(in);
                copy(gzip ? new GZIPInputStream(counted) : counted, sink);
                if (length >= 0 && counted.count != length) throw new IOException(what + ": cut short");
                return;
            } catch (NumberFormatException e) {
                throw new IOException(what + ": bad answer");
            } finally {
                c.remove(raw);
                closeQuietly(raw);
            }
        }
        throw new IOException("too many redirects");
    }

    private static boolean listed(int[] codes, int code) {
        for (int c : codes) if (c == code) return true;
        return false;
    }

    /**
     * A connected socket to the host, its IPv4 addresses first. Some TVs have IPv6 addresses but no working IPv6 route,
     * and HttpURLConnection tries every IPv6 address first (3 to 4 s each: a new connection to TMDB took ~26 s on the
     * owner's TV, 2026-11-26). IPv6 is still tried, last, for an IPv6-only network. The socket stays in `c` until the
     * caller removes it.
     */
    private static Socket connect(URL u, String what, Cancel c) throws IOException {
        String host = u.getHost();
        int port = u.getPort() < 0 ? u.getDefaultPort() : u.getPort();
        InetAddress[] all = InetAddress.getAllByName(host);
        List<InetAddress> addresses = new ArrayList<>();
        for (InetAddress a : all) if (a instanceof Inet4Address) addresses.add(a);
        for (InetAddress a : all) if (!(a instanceof Inet4Address)) addresses.add(a);
        IOException last = new IOException("no address for " + what);
        for (InetAddress a : addresses) {
            Socket s = new Socket();
            c.add(s);
            try {
                s.connect(new InetSocketAddress(a, port), c.connectMs);
                s.setSoTimeout(c.readMs);
                return s;
            } catch (IOException e) {
                c.remove(s);
                closeQuietly(s);
                if (c.isCancelled()) throw e;
                last = e;
            }
        }
        throw last;
    }

    /** The TLS session over `raw`, its certificate and host name checked like HttpsURLConnection checks them. */
    private static Socket tls(Socket raw, URL u, String what) throws IOException {
        String host = u.getHost();
        int port = u.getPort() < 0 ? u.getDefaultPort() : u.getPort();
        SSLSocket ssl = (SSLSocket) HttpsURLConnection.getDefaultSSLSocketFactory().createSocket(raw, host, port, true);
        ssl.startHandshake();
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
            throw new SSLPeerUnverifiedException(what + ": wrong certificate");
        }
        return ssl;
    }

    /** Counts the bytes read through it (the body against its Content-Length). */
    private static final class CountingStream extends java.io.FilterInputStream {
        long count;

        CountingStream(InputStream in) { super(in); }

        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    /** One header line (without its CRLF); "" at the blank line. */
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) throw new IOException("the connection closed");
            if (c != '\r' && b.size() < 8192) b.write(c);
        }
        return b.toString(StandardCharsets.UTF_8.name());
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    /** Downloads to `dest` (through a .part file renamed at the end). */
    static void download(String url, File dest, Cancel cancel) throws IOException {
        File part = new File(dest.getPath() + "." + PART_ID.incrementAndGet() + ".part");   // ours alone
        try (OutputStream out = new FileOutputStream(part)) {
            exchange(url, null, "image server", cancel, new String[0], out, NO_ANSWERS);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        }
        keep(part, dest);
    }

    /** The finished .part file becomes dest. */
    private static void keep(File part, File dest) throws IOException {
        if (!part.renameTo(dest)) {
            boolean there = dest.exists() && dest.length() > 0;   // another download won the race
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            if (there) return;
            throw new IOException("couldn't save the file");
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
    }
}
