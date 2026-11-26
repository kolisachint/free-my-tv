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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;

/**
 * HTTP for the home data: timeouts (connect 8 s, read 15 s), gzip, redirects, cancellable, connections kept open and
 * reused per host (a TLS handshake costs ~350 ms on the TV's CPU). Never logs URLs with keys.
 */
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
     * One request, its answer copied to `sink`: a GET when body is null, else a POST with that JSON body. HTTP/1.1 with
     * keep-alive: the connection goes back to Pool when its body (Content-Length or chunked) was read to the end. Redirects (301, 302, 303, 307, 308) are followed, up to 5,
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
            String host = u.getPort() < 0 ? u.getHost() : u.getHost() + ":" + u.getPort();
            StringBuilder req = new StringBuilder(body == null ? "GET " : "POST ")
                    .append(u.getFile().isEmpty() ? "/" : u.getFile()).append(" HTTP/1.1\r\nHost: ").append(host).append("\r\n");
            for (Map.Entry<String, String> h : head.entrySet()) req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            if (body != null) req.append("Content-Length: ").append(bytes.length).append("\r\n");
            byte[] request = req.append("Connection: keep-alive\r\n\r\n").toString().getBytes(StandardCharsets.UTF_8);
            Conn conn = null;
            boolean reusable = false;
            try {
                // A kept connection the server has closed meanwhile fails before any answer: then once more on a new one.
                String status = null;
                for (int attempt = 0; status == null; attempt++) {
                    conn = attempt == 0 ? Pool.take(u) : null;
                    boolean kept = conn != null;
                    if (conn == null) conn = open(u, what, c);
                    try {
                        if (kept) c.add(conn.raw);
                        conn.raw.setSoTimeout(c.readMs);
                        conn.out.write(request);
                        if (body != null) conn.out.write(bytes);
                        conn.out.flush();
                        status = line(conn.in);   // "HTTP/1.1 200 OK"
                    } catch (IOException e) {
                        c.remove(conn.raw);
                        closeQuietly(conn.raw);
                        conn = null;
                        if (!kept || c.isCancelled()) throw e;
                    }
                }
                String[] parts = status.split(" ");
                int code = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                boolean gzip = false, chunked = false;
                boolean keep = status.startsWith("HTTP/1.1");
                long length = -1;
                String location = null;
                for (String h = line(conn.in); !h.isEmpty(); h = line(conn.in)) {
                    String lower = h.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("content-encoding:") && lower.contains("gzip")) gzip = true;
                    else if (lower.startsWith("content-length:")) length = Long.parseLong(lower.substring(15).trim());
                    else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true;
                    else if (lower.startsWith("connection:")) keep = lower.contains("keep-alive") || keep && !lower.contains("close");
                    else if (lower.startsWith("location:")) location = h.substring(9).trim();
                }
                // The body ends at its chunk end or its length; without either, when the server closes (not reusable).
                boolean empty = code == 204 || code == 304 || code / 100 == 1;
                InputStream framed = empty ? new Limited(conn.in, 0, what) : chunked ? new Chunked(conn.in, what)
                        : length >= 0 ? new Limited(conn.in, length, what) : conn.in;
                keep &= empty || chunked || length >= 0;
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (location == null) throw new IOException("redirect without a place");
                    if (keep) drain(framed);
                    reusable = keep;
                    url = new URL(u, location).toString();
                    if (code == 303) body = null;
                    continue;
                }
                if (code != 200 && !listed(answers, code)) throw new HttpError(code, what);
                copy(gzip ? new GZIPInputStream(framed) : framed, sink);
                drain(framed);   // gzip may stop before the body's last bytes (its trailer is read, padding is not)
                reusable = keep;
                return;
            } catch (NumberFormatException e) {
                throw new IOException(what + ": bad answer");
            } finally {
                if (conn != null) {
                    c.remove(conn.raw);
                    if (reusable && !c.isCancelled()) Pool.put(u, conn); else closeQuietly(conn.raw);
                }
            }
        }
        throw new IOException("too many redirects");
    }

    /** A connection: the socket (what Cancel cuts), its buffered streams (TLS over it for https). */
    private static final class Conn {
        final Socket raw;
        final InputStream in;
        final OutputStream out;
        long idleSince;

        Conn(Socket raw, Socket conn) throws IOException {
            this.raw = raw;
            this.in = new java.io.BufferedInputStream(conn.getInputStream(), 16384);
            this.out = new java.io.BufferedOutputStream(conn.getOutputStream(), 4096);
        }
    }

    /** A new connection to the host of `u` (IPv4 first), registered in `c`. */
    private static Conn open(URL u, String what, Cancel c) throws IOException {
        Socket raw = connect(u, what, c);
        try {
            return new Conn(raw, "https".equalsIgnoreCase(u.getProtocol()) ? tls(raw, u, what) : raw);
        } catch (IOException | RuntimeException e) {
            c.remove(raw);
            closeQuietly(raw);
            throw e;
        }
    }

    /**
     * Idle connections kept for the next request to the same scheme, host and port: at most 4 a host, 8 in all, each for
     * 20 s (servers close idle ones after 60 s or more; a closed one is caught and replaced by exchange).
     */
    private static final class Pool {
        private static final int PER_HOST = 4, ALL = 8;
        private static final long IDLE_MS = 20_000L;
        private static final Map<String, ArrayDeque<Conn>> IDLE = new TreeMap<>();
        private static int count;

        private static String key(URL u) {
            return u.getProtocol().toLowerCase(java.util.Locale.ROOT) + "://" + u.getHost().toLowerCase(java.util.Locale.ROOT)
                    + ":" + (u.getPort() < 0 ? u.getDefaultPort() : u.getPort());
        }

        /** The most recently used idle connection to that host, or null. */
        static Conn take(URL u) {
            List<Socket> stale = new ArrayList<>();
            Conn out = null;
            synchronized (IDLE) {
                expire(stale);
                ArrayDeque<Conn> q = IDLE.get(key(u));
                if (q != null && !q.isEmpty()) {
                    out = q.pollLast();
                    count--;
                }
            }
            for (Socket s : stale) closeQuietly(s);
            return out;
        }

        static void put(URL u, Conn conn) {
            List<Socket> stale = new ArrayList<>();
            synchronized (IDLE) {
                expire(stale);
                ArrayDeque<Conn> q = IDLE.get(key(u));
                if (q == null) IDLE.put(key(u), q = new ArrayDeque<>());
                if (q.size() >= PER_HOST || count >= ALL) {
                    stale.add(conn.raw);
                } else {
                    conn.idleSince = android.os.SystemClock.uptimeMillis();
                    q.addLast(conn);
                    count++;
                }
            }
            for (Socket s : stale) closeQuietly(s);
        }

        /** Drops the connections idle too long (closed by the caller, outside the lock). */
        private static void expire(List<Socket> stale) {
            long now = android.os.SystemClock.uptimeMillis();
            for (ArrayDeque<Conn> q : IDLE.values()) {
                for (Iterator<Conn> it = q.iterator(); it.hasNext(); ) {
                    Conn conn = it.next();
                    if (now - conn.idleSince > IDLE_MS) {
                        it.remove();
                        count--;
                        stale.add(conn.raw);
                    }
                }
            }
        }
    }

    /** A body of a known length: ends there; ending sooner is "cut short". */
    private static final class Limited extends InputStream {
        private final InputStream in;
        private final String what;
        private long left;

        Limited(InputStream in, long length, String what) {
            this.in = in;
            this.left = length;
            this.what = what;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException(what + ": cut short");
            left -= n;
            return n;
        }
    }

    /** A chunked body (Transfer-Encoding: chunked): the chunks joined; the connection ending first is "cut short". */
    private static final class Chunked extends InputStream {
        private final InputStream in;
        private final String what;
        private long left;
        private boolean started, done;

        Chunked(InputStream in, String what) {
            this.in = in;
            this.what = what;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (done) return -1;
            if (left == 0) {
                if (started && !line(in).isEmpty()) throw new IOException(what + ": bad chunk");   // the CRLF after a chunk
                started = true;
                String size = line(in);
                int semi = size.indexOf(';');
                try {
                    left = Long.parseLong((semi < 0 ? size : size.substring(0, semi)).trim(), 16);
                } catch (NumberFormatException e) {
                    throw new IOException(what + ": bad chunk");
                }
                if (left == 0) {
                    while (!line(in).isEmpty()) { }   // trailers
                    done = true;
                    return -1;
                }
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException(what + ": cut short");
            left -= n;
            return n;
        }
    }

    /** Reads what is left of a body (so the connection is at the next answer). */
    private static void drain(InputStream framed) throws IOException {
        byte[] buffer = new byte[4096];
        //noinspection StatementWithEmptyBody
        while (framed.read(buffer) >= 0) { }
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
