package org.agentos.lab;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;

/** A byte pipe that, unlike PipedInputStream, does not care which thread wrote last. */
final class Pipe {
    private static final byte[] EOF = new byte[0];
    private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
    private volatile boolean closed;

    final OutputStream out = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int len) throws IOException {
            if (closed) throw new IOException("Pipe closed");
            byte[] copy = new byte[len];
            System.arraycopy(b, off, copy, 0, len);
            chunks.add(copy);
        }
        @Override public void close() { if (!closed) { closed = true; chunks.add(EOF); } }
    };

    final InputStream in = new InputStream() {
        private byte[] current = new byte[0];
        private int at;
        private boolean ended;
        @Override public int read() throws IOException { byte[] one = new byte[1]; int n = read(one, 0, 1); return n == -1 ? -1 : one[0] & 0xff; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (ended) return -1;
            while (at >= current.length) {
                try { current = chunks.take(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
                at = 0;
                if (current == EOF) { ended = true; chunks.add(EOF); return -1; }
            }
            int n = Math.min(len, current.length - at);
            System.arraycopy(current, at, b, off, n);
            at += n;
            return n;
        }
        @Override public void close() throws IOException { out.close(); }
    };
}
