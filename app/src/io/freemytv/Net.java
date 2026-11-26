package io.freemytv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;

/** HTTP for the home data: timeouts (connect 8 s, read 15 s), gzip, redirects, cancellable. Never logs URLs with keys. */
final class Net {
    private Net() {}

    private static final java.util.concurrent.atomic.AtomicInteger PART_ID = new java.util.concurrent.atomic.AtomicInteger();

    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String what) {
            super(what + " returned HTTP " + code);
            this.code = code;
        }
    }

    /**
     * Stops the requests made with it: the ones open are cut, later ones throw at once. Carries its own timeouts, and
     * whether its GETs go direct (see getDirect).
     */
    static final class Cancel {
        private final List<Object> open = new ArrayList<>();   // HttpURLConnections and Sockets
        private volatile boolean cancelled;
        final int connectMs, readMs;
        final boolean direct;

        Cancel() { this(8000, 15000, false); }

        Cancel(int connectMs, int readMs, boolean direct) {
            this.connectMs = connectMs;
            this.readMs = readMs;
            this.direct = direct;
        }

        boolean isCancelled() { return cancelled; }

        void cancel() {
            List<Object> copy;
            synchronized (open) {
                cancelled = true;
                copy = new ArrayList<>(open);
            }
            for (Object c : copy) {
                if (c instanceof HttpURLConnection) ((HttpURLConnection) c).disconnect();
                else closeQuietly((Socket) c);
            }
        }

        private void add(Object c) throws IOException {
            synchronized (open) {
                if (cancelled) throw new IOException("cancelled");
                open.add(c);
            }
        }

        private void remove(Object c) {
            synchronized (open) { open.remove(c); }
        }
    }

    /** GET; `headers` are name, value pairs. `what` names the service in errors ("TMDB"). */
    static String get(String url, String what, Cancel cancel, String... headers) throws IOException {
        if (cancel != null && cancel.direct && url.startsWith("https://")) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            getDirect(new URL(url), what, cancel, headers, body);
            return body.toString(StandardCharsets.UTF_8.name());
        }
        return request(url, null, what, cancel, headers);
    }

    /**
     * A GET over its own HTTPS connection, the host's IPv4 addresses first. Some TVs have IPv6 addresses but no working
     * IPv6 route, and HttpURLConnection tries every IPv6 address first (3 to 4 s each: a new connection to TMDB took
     * ~26 s on the owner's TV, 2026-11-26). HTTP/1.0: one request per connection, the body ends when it closes. No
     * redirects (TMDB's API has none). The certificate and the host name are checked like HttpsURLConnection does.
     */
    private static void getDirect(URL u, String what, Cancel cancel, String[] headers, OutputStream sink) throws IOException {
        String host = u.getHost();
        int port = u.getPort() < 0 ? 443 : u.getPort();
        InetAddress[] all = InetAddress.getAllByName(host);
        List<InetAddress> addresses = new ArrayList<>();
        for (InetAddress a : all) if (a instanceof Inet4Address) addresses.add(a);
        for (InetAddress a : all) if (!(a instanceof Inet4Address)) addresses.add(a);
        Socket raw = null;
        IOException last = new IOException("no address for " + what);
        for (InetAddress a : addresses) {
            Socket s = new Socket();
            cancel.add(s);
            try {
                s.connect(new InetSocketAddress(a, port), cancel.connectMs);
                raw = s;
                break;
            } catch (IOException e) {
                cancel.remove(s);
                closeQuietly(s);
                if (cancel.isCancelled()) throw e;
                last = e;
            }
        }
        if (raw == null) throw last;
        try {
            raw.setSoTimeout(cancel.readMs);
            SSLSocket ssl = (SSLSocket) HttpsURLConnection.getDefaultSSLSocketFactory().createSocket(raw, host, port, true);
            ssl.startHandshake();
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                throw new SSLPeerUnverifiedException(what + ": wrong certificate");
            }
            StringBuilder req = new StringBuilder("GET ").append(u.getFile().isEmpty() ? "/" : u.getFile())
                    .append(" HTTP/1.0\r\nHost: ").append(host)
                    .append("\r\nAccept-Encoding: gzip\r\nAccept: application/json, image/*\r\nUser-Agent: FreeMyTV\r\nConnection: close\r\n");
            for (int i = 0; i + 1 < headers.length; i += 2) req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
            OutputStream out = ssl.getOutputStream();
            out.write(req.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = new java.io.BufferedInputStream(ssl.getInputStream());
            String status = line(in);   // "HTTP/1.1 200 OK"
            String[] parts = status.split(" ");
            int code = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            boolean gzip = false;
            long length = -1;
            for (String h = line(in); !h.isEmpty(); h = line(in)) {
                String lower = h.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("content-encoding:") && lower.contains("gzip")) gzip = true;
                if (lower.startsWith("content-length:")) length = Long.parseLong(lower.substring(15).trim());
            }
            if (code != 200) throw new HttpError(code, what);
            CountingStream counted = new CountingStream(in);
            copy(gzip ? new GZIPInputStream(counted) : counted, sink);
            if (length >= 0 && counted.count != length) throw new IOException(what + ": cut short");
        } catch (NumberFormatException e) {
            throw new IOException(what + ": bad answer");
        } finally {
            cancel.remove(raw);
            closeQuietly(raw);
        }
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

    /** POST with a JSON body. */
    static String postJson(String url, String json, String what, Cancel cancel) throws IOException {
        return request(url, json, what, cancel, new String[] {"Content-Type", "application/json"});
    }

    private static String request(String url, String body, String what, Cancel cancel, String[] headers) throws IOException {
        HttpURLConnection c = open(url, body, cancel, headers);
        try (InputStream in = stream(c)) {
            int code = c.getResponseCode();
            if (code != 200) throw new HttpError(code, what);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            if (cancel != null) cancel.remove(c);
            c.disconnect();
        }
    }

    /** Downloads to `dest` (through a .part file renamed at the end). */
    static void download(String url, File dest, Cancel cancel) throws IOException {
        File part = new File(dest.getPath() + "." + PART_ID.incrementAndGet() + ".part");   // ours alone
        if (cancel != null && cancel.direct && url.startsWith("https://")) {
            try (OutputStream out = new FileOutputStream(part)) {
                getDirect(new URL(url), "image server", cancel, new String[0], out);
            } catch (IOException e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw e;
            }
            keep(part, dest);
            return;
        }
        HttpURLConnection c = open(url, null, cancel);
        try (InputStream in = stream(c); OutputStream out = new FileOutputStream(part)) {
            if (c.getResponseCode() != 200) throw new HttpError(c.getResponseCode(), "image server");
            copy(in, out);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        } finally {
            if (cancel != null) cancel.remove(c);
            c.disconnect();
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

    private static HttpURLConnection open(String url, String body, Cancel cancel, String... headers) throws IOException {
        String firstHost = new URL(url).getHost();
        for (int hops = 0; hops < 5; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            if (cancel != null) cancel.add(c);
            try {
                c.setConnectTimeout(cancel != null ? cancel.connectMs : 8000);
                c.setReadTimeout(cancel != null ? cancel.readMs : 15000);
                c.setInstanceFollowRedirects(false);   // http -> https redirects are not followed by default: do it here
                c.setRequestProperty("Accept-Encoding", "gzip");
                c.setRequestProperty("Accept", "application/json, image/*");
                c.setRequestProperty("User-Agent", "FreeMyTV");
                boolean sameHost = firstHost.equalsIgnoreCase(new URL(url).getHost());   // never send Authorization elsewhere
                for (int i = 0; sameHost && i + 1 < headers.length; i += 2) c.setRequestProperty(headers[i], headers[i + 1]);
                if (body != null) {
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    c.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
                }
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String to = c.getHeaderField("Location");
                    if (cancel != null) cancel.remove(c);
                    c.disconnect();
                    if (to == null) throw new IOException("redirect without a place");
                    url = new URL(new URL(url), to).toString();
                    if (code == 303) body = null;
                    continue;
                }
                return c;
            } catch (IOException | RuntimeException e) {
                if (cancel != null) cancel.remove(c);
                c.disconnect();
                throw e;
            }
        }
        throw new IOException("too many redirects");
    }

    private static InputStream stream(HttpURLConnection c) throws IOException {
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return new java.io.ByteArrayInputStream(new byte[0]);
        return "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(in) : in;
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
