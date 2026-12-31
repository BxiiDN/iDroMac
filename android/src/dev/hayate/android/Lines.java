package dev.hayate.android;

import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Several connections for one download: on many networks each is slow, not all of them together. Every one fetches a piece of
 * the file; the pieces wait in memory until it is their turn, so that the file on the disk is always whole up to its end and
 * can be gone on with as before ({@link Installer#download}). The pieces also outlive a lost connection.
 */
final class Lines {
    static final int PIECE = 2 << 20, LINES = 6, AHEAD = 16;
    /** One piece holds all the others up: after this long it gets a new connection. */
    static long patience = 10_000;

    private static final class Piece {
        final long at;
        final byte[] data;
        final int size;
        /** Bytes received, and those of them in the file. */
        int got, written;
        /** Whose it is to fetch; what another one still brings is not used. */
        Thread by;
        HttpURLConnection line;

        Piece(long at, int size, byte[] data) {
            this.at = at;
            this.size = size;
            this.data = data;
        }

        long end() {
            return at + size;
        }
    }

    /** One try: its threads stop with it, and what they still receive then is not used. */
    private static final class Try {
        boolean over;
        Exception why;
    }

    private final TreeMap<Long, Piece> pieces = new TreeMap<>();
    private final ArrayDeque<byte[]> spare = new ArrayDeque<>();
    /** The file's length, and where the next new piece begins. */
    private long total, front;
    private Try now;
    private long full;

    // ---- For the thread that writes the file ----

    /** What is here for a file that is {@code have} long: false when nothing of it fits (it is forgotten then). */
    synchronized boolean fits(long have) {
        Piece p = pieces.isEmpty() ? null : pieces.firstEntry().getValue();
        if (p != null && have == p.at + p.written) return true;
        pieces.clear();
        return false;
    }

    /** Where the piece ends that the file goes on with at {@code have}, exclusive. */
    synchronized long endAt(long have) {
        return fits(have) ? pieces.firstEntry().getValue().end() : have + PIECE;
    }

    /** Begins, with a connection that was answered already: it brings the first piece, from {@code have} on. */
    synchronized void begin(Context c, Installer.Job j, long have, long total, HttpURLConnection first) {
        if (total != this.total || !fits(have)) pieces.clear();
        this.total = total;
        front = pieces.isEmpty() ? have : pieces.lastEntry().getValue().end();
        Piece p = pieces.isEmpty() ? add() : pieces.firstEntry().getValue();
        for (Piece q : pieces.values()) {
            q.by = null;
            q.line = null;
        }
        Try t = now = new Try();
        full = 0;
        for (int i = 0; i < LINES; i++) {
            boolean one = i == 0;
            Thread w = new Thread(() -> work(c, j, t, one ? p : null, one ? first : null), "idromac-line-" + i);
            if (one) p.by = w;
            w.setDaemon(true);
            w.start();
        }
    }

    interface Out {
        void write(byte[] b, int from, int n) throws IOException;
    }

    /** Writes what is next, waiting a moment for it: how many bytes that were. */
    int next(Out out) throws Exception {
        Piece p;
        int from, n;
        synchronized (this) {
            p = pieces.isEmpty() ? null : pieces.firstEntry().getValue();
            if (now.why == null && (p == null || p.got == p.written)) {
                if (p != null) hurry(p);
                wait(100);
            }
            if (p == null) {
                if (pieces.isEmpty() && now.why != null) throw now.why;
                return 0;
            }
            from = p.written;
            n = p.got - from;
            if (n == 0 && now.why != null) throw now.why;
        }
        if (n > 0) out.write(p.data, from, n); // only what comes after it changes
        synchronized (this) {
            p.written += n;
            if (p.written == p.size) {
                pieces.remove(p.at);
                if (spare.size() < AHEAD) spare.add(p.data);
                notifyAll();
            }
        }
        return n;
    }

    /** All the others have come and wait for this one: its connection is a bad one. */
    private void hurry(Piece head) {
        boolean waits = pieces.size() >= AHEAD || front >= total && pieces.size() > 1;
        for (Piece q : pieces.values()) if (q != head && q.got < q.size) waits = false;
        long t = System.nanoTime() / 1_000_000;
        if (!waits) full = 0;
        else if (full == 0) full = t;
        else if (t - full > patience) {
            full = 0;
            HttpURLConnection h = head.line;
            head.line = null;
            head.by = null; // one of those that wait takes it, from where it is
            notifyAll();
            if (h != null) new Thread(h::disconnect, "idromac-line-off").start(); // may wait for the network
        }
    }

    /** Bytes that {@link #next} would write at once. */
    synchronized int ready() {
        Piece p = pieces.isEmpty() ? null : pieces.firstEntry().getValue();
        return p == null ? 0 : p.got - p.written;
    }

    /** Bytes that are here but not in the file yet. */
    synchronized long waiting() {
        long n = 0;
        for (Piece p : pieces.values()) n += p.got - p.written;
        return n;
    }

    synchronized void end() {
        if (now == null) return;
        now.over = true;
        List<HttpURLConnection> open = new ArrayList<>();
        for (Piece p : pieces.values()) if (p.line != null) open.add(p.line);
        notifyAll();
        if (!open.isEmpty()) new Thread(() -> {
            for (HttpURLConnection h : open) h.disconnect();
        }, "idromac-line-off").start();
    }

    // ---- For the connections' threads ----

    private Piece add() {
        byte[] b = spare.poll();
        Piece p = new Piece(front, (int) Math.min(PIECE, total - front), b != null ? b : new byte[PIECE]);
        pieces.put(front, p);
        front = p.end();
        return p;
    }

    /** The next piece to fetch, once there is one; null when there is none any more. */
    private synchronized Piece take(Try t) throws InterruptedException {
        while (!t.over && t.why == null) {
            for (Piece p : pieces.values())
                if (p.by == null && p.got < p.size) {
                    p.by = Thread.currentThread();
                    return p;
                }
            if (front >= total) return null;
            if (pieces.size() < AHEAD) {
                Piece p = add();
                p.by = Thread.currentThread();
                return p;
            }
            wait();
        }
        return null;
    }

    private void work(Context c, Installer.Job j, Try t, Piece p, HttpURLConnection h) {
        byte[] buf = new byte[64 << 10];
        int bad = 0;
        try {
            while (p != null || (p = take(t)) != null) {
                int had = p.got;
                try {
                    fetch(c, j, t, p, h, buf);
                    p = null;
                    bad = 0;
                } catch (Installer.Refused e) {
                    throw e;
                } catch (IOException | RuntimeException e) { // also what a connection throws that another thread closes
                    if (!mine(t, p)) {
                        p = null;
                        h = null;
                        continue;
                    }
                    if (p.got > had) bad = 0;
                    if (++bad >= 3 || !Installer.mayUse(c, j)) throw e;
                    Thread.sleep(Math.max(1, Installer.pause / 3));
                }
                h = null;
            }
        } catch (Exception e) {
            synchronized (this) {
                if (!t.over && t.why == null) t.why = e;
                notifyAll();
            }
        }
    }

    private void fetch(Context c, Installer.Job j, Try t, Piece p, HttpURLConnection h, byte[] buf) throws Exception {
        boolean whole = false;
        try {
            if (h == null) {
                if (!Installer.mayUse(c, j)) throw new IOException("the connection changed");
                h = Installer.ask(j, p.at + p.got, p.end());
                if (!line(t, p, h)) return;
                int code = h.getResponseCode();
                if (code != 206) throw Installer.unwanted(c, code);
                String range = h.getHeaderField("Content-Range");
                if (range == null || !range.startsWith("bytes " + (p.at + p.got) + "-") || !range.endsWith("/" + total)) throw new IOException("Content-Range " + range);
            } else if (!line(t, p, h)) return;
            try (InputStream in = h.getInputStream()) {
                while (p.got < p.size) {
                    int n = in.read(buf, 0, Math.min(buf.length, p.size - p.got));
                    if (n < 0) throw new IOException("the connection ended early");
                    synchronized (this) {
                        if (!mine(t, p)) return;
                        System.arraycopy(buf, 0, p.data, p.got, n);
                        p.got += n;
                        notifyAll();
                    }
                }
                try {
                    whole = in.read() < 0; // its connection can bring the next piece then
                } catch (IOException e) {
                    whole = false; // the piece is here all the same
                }
            }
        } finally {
            synchronized (this) {
                if (mine(t, p)) p.line = null;
            }
            if (!whole && h != null) h.disconnect();
        }
    }

    private synchronized boolean line(Try t, Piece p, HttpURLConnection h) {
        if (!mine(t, p)) return false;
        p.line = h;
        return true;
    }

    private synchronized boolean mine(Try t, Piece p) {
        return !t.over && p.by == Thread.currentThread();
    }
}
