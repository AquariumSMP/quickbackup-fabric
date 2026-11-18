package qbm;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * One thread owns the real stdin and each server run reads it through its own view. {@link #rotate()} ends the
 * previous view: its reader (the old "Server console handler") gets EOF and exits. Without this every inplace restore
 * would leave another thread blocked in read() on fd 0, and readers competing for the same pipe split lines between
 * them (measured: 1500 rapid lines with 8 readers lost 3% and mangled 2%; with one reader nothing is lost).
 * No Minecraft imports.
 */
final class ConsoleInput {
    private static final byte[] EOF = new byte[0];
    private static View current;
    private static Thread pump;
    private static boolean eof;

    private ConsoleInput() {
    }

    /** A fresh view for the next console thread; the previous view (if any) sees EOF. Use as {@code System.setIn(...)}. */
    static synchronized InputStream rotate() {
        View old = current;
        current = new View();
        if (old != null) {
            old.q.add(EOF);
        }
        if (eof) {
            current.q.add(EOF);
        } else if (pump == null) {
            pump = new Thread(ConsoleInput::pump, "QuickBackup-Stdin");
            pump.setDaemon(true);
            pump.start();
        }
        return current;
    }

    private static void pump() {
        byte[] buf = new byte[8192];
        try {
            InputStream in = new FileInputStream(FileDescriptor.in);
            int n;
            while ((n = in.read(buf)) > 0) {
                feed(Arrays.copyOf(buf, n));
            }
        } catch (IOException ignored) {
            // stdin closed: same as EOF
        }
        feedEof();
    }

    /** Package-private so a test can drive the views without a real stdin. */
    static synchronized void feed(byte[] chunk) {
        current.q.add(chunk);
    }

    static synchronized void feedEof() {
        eof = true;
        current.q.add(EOF);
    }

    private static final class View extends InputStream {
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>();
        private byte[] cur = EOF;
        private int pos;
        private boolean done;

        // Only the single console thread of this run reads a view, so cur/pos/done need no lock; the queue is the sync point.
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (done) {
                return -1;
            }
            if (pos >= cur.length) {
                try {
                    cur = q.take();
                } catch (InterruptedException e) {
                    throw new InterruptedIOException();
                }
                pos = 0;
                if (cur == EOF) {
                    done = true;
                    return -1;
                }
            }
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int available() {
            return done ? 0 : cur.length - pos;
        }
    }
}
