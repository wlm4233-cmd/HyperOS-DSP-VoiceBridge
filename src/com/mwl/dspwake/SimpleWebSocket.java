package com.mwl.dspwake;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal, zero-dependency RFC 6455 TLS WebSocket client for Gemini Live API (v2.4.0):
 * - Dedicated asynchronous writer thread so AudioRecord NEVER blocks on network/TLS writes!
 * - Bounded send queue: drops stale audio frames under severe network jitter instead of stalling audio.
 * - Priority queue head insertion for setup/greeting/toolResponse/Pong control frames.
 * - Buffered random mask pool to reduce per-frame GC & syscall overhead.
 */
public final class SimpleWebSocket {
    private static final String TAG = "DspLiveWS";
    private static final int MAX_AUDIO_QUEUE = 18; // ~1.8s max buffered audio before dropping oldest

    public interface Listener {
        void onOpen();
        void onMessage(String text);
        void onClosed(int code, String reason);
        void onFailure(Throwable error);
    }

    private static final class OutgoingFrame {
        final int opcode;
        final byte[] payload;
        final boolean droppable;

        OutgoingFrame(int opcode, byte[] payload, boolean droppable) {
            this.opcode = opcode;
            this.payload = payload;
            this.droppable = droppable;
        }
    }

    private final String url;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final LinkedBlockingDeque<OutgoingFrame> sendQueue = new LinkedBlockingDeque<>();
    private final SecureRandom random = new SecureRandom();
    private final byte[] maskPool = new byte[1024];
    private int maskPoolPos = maskPool.length;

    private volatile Socket socket;
    private volatile OutputStream out;
    private Thread readerThread;
    private Thread writerThread;

    public SimpleWebSocket(String url, Listener listener) {
        this.url = url;
        this.listener = listener;
    }

    public void connect() {
        readerThread = new Thread(this::runLoop, "GeminiLive-WS-Reader");
        readerThread.start();
    }

    private void startWriterThread() {
        writerThread = new Thread(this::writeLoop, "GeminiLive-WS-Writer");
        writerThread.start();
    }

    private void writeLoop() {
        ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(8192);
        byte[] mask = new byte[4];
        try {
            while (!closed.get()) {
                OutgoingFrame f = sendQueue.poll(250, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                OutputStream os = this.out;
                if (os == null) break;
                writeFrameDirect(os, f.opcode, f.payload, frameBuf, mask);
            }
        } catch (InterruptedException ignored) {
            // normal shutdown
        } catch (Throwable t) {
            if (!closed.get()) {
                Log.w(TAG, "Writer loop error: " + t.getMessage());
                if (closed.compareAndSet(false, true)) {
                    closeSocketQuietly();
                    listener.onFailure(t);
                }
            }
        }
    }

    private void runLoop() {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
            int port = uri.getPort() > 0 ? uri.getPort() : (secure ? 443 : 80);
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                path = path + "?" + uri.getRawQuery();
            }

            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), 9000);
            raw.setTcpNoDelay(true);
            raw.setSoTimeout(12000);

            Socket s;
            if (secure) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                s = ssl;
            } else {
                s = raw;
            }

            this.socket = s;
            this.out = s.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 32768);

            // RFC 6455 opening handshake
            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

            String hostHeader = (port == 443 && secure) || (port == 80 && !secure)
                    ? host : (host + ":" + port);
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHeader).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            req.append("User-Agent: DspWakeBridge/2.4\r\n");
            req.append("\r\n");

            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String statusLine = readHeaderLine(in);
            if (statusLine == null || !statusLine.contains(" 101 ")) {
                StringBuilder errBody = new StringBuilder();
                String line;
                while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
                    errBody.append(line).append("; ");
                }
                throw new IOException("WebSocket handshake failed: " + statusLine + " " + errBody);
            }
            String headerLine;
            while ((headerLine = readHeaderLine(in)) != null && !headerLine.isEmpty()) {
                // drain headers
            }

            s.setSoTimeout(0);
            startWriterThread();

            if (!closed.get()) {
                listener.onOpen();
            }

            ByteArrayOutputStream fragmentBuf = new ByteArrayOutputStream(16384);
            int fragmentOpcode = -1;

            while (!closed.get()) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;

                if (len == 126) {
                    int hi = readByteOrThrow(in);
                    int lo = readByteOrThrow(in);
                    len = ((hi & 0xFF) << 8) | (lo & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | (readByteOrThrow(in) & 0xFFL);
                    }
                }

                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(in, mask, 0, 4);
                }

                if (len > 32 * 1024 * 1024) {
                    throw new IOException("WebSocket frame too large: " + len);
                }
                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    readFully(in, payload, 0, (int) len);
                    if (masked && mask != null) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= mask[i & 3];
                        }
                    }
                }

                if (opcode == 0x8) {
                    int code = 1000;
                    String reason = "";
                    if (payload.length >= 2) {
                        code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                        if (payload.length > 2) {
                            reason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                    }
                    if (closed.compareAndSet(false, true)) {
                        closeSocketQuietly();
                        listener.onClosed(code, reason);
                    }
                    return;
                } else if (opcode == 0x9) {
                    // Ping -> high-priority Pong
                    sendQueue.offerFirst(new OutgoingFrame(0xA, payload, false));
                    continue;
                } else if (opcode == 0xA) {
                    continue;
                }

                if (opcode == 0x1 || opcode == 0x2) {
                    fragmentBuf.reset();
                    fragmentOpcode = opcode;
                    fragmentBuf.write(payload);
                } else if (opcode == 0x0 && fragmentOpcode != -1) {
                    fragmentBuf.write(payload);
                }

                if (fin && (fragmentOpcode == 0x1 || fragmentOpcode == 0x2)) {
                    byte[] complete = fragmentBuf.toByteArray();
                    fragmentBuf.reset();
                    fragmentOpcode = -1;
                    String text = new String(complete, StandardCharsets.UTF_8);
                    if (!closed.get()) {
                        listener.onMessage(text);
                    }
                }
            }

            if (closed.compareAndSet(false, true)) {
                closeSocketQuietly();
                listener.onClosed(1006, "EOF");
            }
        } catch (Throwable t) {
            if (closed.compareAndSet(false, true)) {
                closeSocketQuietly();
                Log.w(TAG, "WebSocket failure: " + t.getMessage());
                listener.onFailure(t);
            }
        }
    }

    /** Priority text send (setup, greeting, toolResponse, audioStreamEnd) - never dropped. */
    public boolean sendText(String text) {
        if (closed.get() || out == null || text == null) return false;
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return sendQueue.offerLast(new OutgoingFrame(0x1, data, false));
    }

    /** Non-blocking realtime audio send - drops oldest stale audio chunk if network stalls. */
    public boolean sendAudioText(String text) {
        if (closed.get() || out == null || text == null) return false;
        if (sendQueue.size() >= MAX_AUDIO_QUEUE) {
            // Drop oldest droppable audio frame so live voice stays low-latency
            OutgoingFrame head = sendQueue.peekFirst();
            if (head != null && head.droppable) {
                sendQueue.pollFirst();
            }
        }
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return sendQueue.offerLast(new OutgoingFrame(0x1, data, true));
    }

    private void nextMask(byte[] dst) {
        if (maskPoolPos + 4 > maskPool.length) {
            random.nextBytes(maskPool);
            maskPoolPos = 0;
        }
        dst[0] = maskPool[maskPoolPos++];
        dst[1] = maskPool[maskPoolPos++];
        dst[2] = maskPool[maskPoolPos++];
        dst[3] = maskPool[maskPoolPos++];
    }

    private void writeFrameDirect(OutputStream os, int opcode, byte[] payload,
                                  ByteArrayOutputStream frameBuf, byte[] mask) throws IOException {
        nextMask(mask);
        int len = payload.length;
        frameBuf.reset();
        frameBuf.write(0x80 | (opcode & 0x0F));

        if (len < 126) {
            frameBuf.write(0x80 | len);
        } else if (len < 65536) {
            frameBuf.write(0x80 | 126);
            frameBuf.write((len >>> 8) & 0xFF);
            frameBuf.write(len & 0xFF);
        } else {
            frameBuf.write(0x80 | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) {
                frameBuf.write((int) ((l >>> (i * 8)) & 0xFF));
            }
        }
        frameBuf.write(mask, 0, 4);
        for (int i = 0; i < len; i++) {
            frameBuf.write(payload[i] ^ mask[i & 3]);
        }

        frameBuf.writeTo(os);
        os.flush();
    }

    public void close(int code, String reason) {
        if (closed.compareAndSet(false, true)) {
            sendQueue.clear();
            if (writerThread != null) writerThread.interrupt();
            new Thread(() -> {
                try {
                    OutputStream os = this.out;
                    if (os != null) {
                        byte[] rBytes = reason != null ? reason.getBytes(StandardCharsets.UTF_8) : new byte[0];
                        byte[] payload = new byte[2 + rBytes.length];
                        payload[0] = (byte) ((code >>> 8) & 0xFF);
                        payload[1] = (byte) (code & 0xFF);
                        System.arraycopy(rBytes, 0, payload, 2, rBytes.length);
                        writeFrameDirect(os, 0x8, payload, new ByteArrayOutputStream(64), new byte[4]);
                    }
                } catch (Throwable ignored) {}
                closeSocketQuietly();
            }, "GeminiLive-WS-Close").start();
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    private void closeSocketQuietly() {
        sendQueue.clear();
        if (writerThread != null) writerThread.interrupt();
        Socket s = this.socket;
        this.socket = null;
        this.out = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return buf.size() == 0 ? null : buf.toString("ISO-8859-1");
            }
            if (b == '\n' && prev == '\r') {
                byte[] arr = buf.toByteArray();
                int end = arr.length > 0 && arr[arr.length - 1] == '\r' ? arr.length - 1 : arr.length;
                return new String(arr, 0, end, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            prev = b;
        }
    }

    private static int readByteOrThrow(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("Unexpected EOF");
        return b;
    }

    private static void readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(dst, off + read, len - read);
            if (n == -1) throw new EOFException("Unexpected EOF");
            read += n;
        }
    }
}
