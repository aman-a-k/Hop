package app.hop;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Carries this phone's connections to the Mac through one Bluetooth channel. Hop connects to a port on the phone itself,
 * and what goes in there comes out at the Mac. So everything above it works as over Wi-Fi: the encryption, the progress,
 * and going on after a break.
 *
 * Both sides send frames: a byte for the kind, two for the connection it belongs to, two for the length, then that many
 * bytes. Each side may only have so much of a connection on its way at a time, which keeps a big file from getting
 * in the way of everything else on a slow channel. The Mac's half is tunnel.go.
 *
 * Between two phones both ends are this class, and both open connections. The one that made the channel numbers its own
 * from 0x8000, so that they never meet.
 */
final class Tunnel {
    private static final int OPEN = 1, DATA = 2, END = 3, DROP = 4, ROOM = 5;
    private static final int MOST = 4 << 10, WINDOW = 32 << 10;

    private final DataInputStream in;
    private final OutputStream out;
    private final Closeable line;
    private final Runnable ended;
    private final java.util.function.IntSupplier home; // where this phone answers what the other side opens, or 0
    private final int first;
    private final ServerSocket door;
    private final ReentrantLock send = new ReentrantLock(true); // fair, so connections take turns
    private final Map<Integer, Pipe> pipes = new HashMap<>();
    private boolean closed;
    private int last;

    /** One connection inside the tunnel. */
    private final class Pipe {
        final int id;
        final Socket s;
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        int room = WINDOW, halves;
        boolean over, gone;
        Pipe(int id, Socket s) {
            this.id = id;
            this.s = s;
        }

        /** What Hop on this phone sends. */
        void up() {
            byte[] b = new byte[MOST];
            try {
                InputStream i = s.getInputStream();
                while (true) {
                    int most;
                    synchronized (this) {
                        while (room == 0 && !gone) wait();
                        if (gone) return;
                        most = Math.min(room, MOST);
                    }
                    int n = i.read(b, 0, most);
                    if (n < 0) break;
                    synchronized (this) {
                        room -= n;
                    }
                    write(DATA, id, b, n);
                }
                write(END, id, b, 0);
                half();
            } catch (IOException | InterruptedException e) {
                drop(true);
            }
        }

        /** What the Mac answers. It may send more once this has been passed on. */
        void down() {
            try {
                OutputStream o = s.getOutputStream();
                for (int passed = 0; ; ) {
                    byte[] b;
                    synchronized (this) {
                        while (queue.isEmpty() && !over && !gone) wait();
                        if (gone) return;
                        b = queue.poll();
                    }
                    if (b == null) break;
                    o.write(b);
                    passed += b.length;
                    if (passed >= WINDOW / 4) {
                        write(ROOM, id, ByteBuffer.allocate(4).putInt(passed).array(), 4);
                        passed = 0;
                    }
                }
                s.shutdownOutput();
                half();
            } catch (IOException | InterruptedException e) {
                drop(true);
            }
        }

        private void half() {
            boolean both;
            synchronized (this) {
                both = ++halves == 2;
            }
            if (both) drop(false);
        }

        void drop(boolean tell) {
            synchronized (this) {
                if (gone) return;
                gone = true;
                notifyAll();
            }
            quietly(s);
            synchronized (pipes) {
                pipes.remove(id, this);
            }
            if (tell) {
                try {
                    write(DROP, id, new byte[0], 0);
                } catch (IOException e) {
                    // the whole tunnel is gone
                }
            }
        }
    }

    Tunnel(InputStream in, OutputStream out, Closeable line, boolean made, java.util.function.IntSupplier home, Runnable ended) throws IOException {
        first = made ? 0x8000 : 1;
        this.home = home;
        this.in = new DataInputStream(new BufferedInputStream(in, 16 << 10));
        this.out = out;
        this.line = line;
        this.ended = ended;
        door = new ServerSocket();
        door.setReceiveBufferSize(WINDOW); // what waits in here would look sent already
        door.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        start("hop-tunnel-in", this::read);
        start("hop-tunnel", this::accept);
    }

    int port() {
        return door.getLocalPort();
    }

    private static void start(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void quietly(Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // it is gone either way
        }
    }

    private void accept() {
        try {
            while (true) {
                Socket s = door.accept();
                s.setTcpNoDelay(true);
                s.setSendBufferSize(WINDOW);
                Pipe p;
                synchronized (pipes) {
                    if (closed) { // it came in at the last moment, and would wait for an answer
                        quietly(s);
                        return;
                    }
                    do last = (last + 1) % 0x7FFF; while (pipes.containsKey(first + last));
                    p = new Pipe(first + last, s);
                    pipes.put(p.id, p);
                }
                write(OPEN, p.id, new byte[0], 0);
                start("hop-up", p::up);
                start("hop-down", p::down);
            }
        } catch (IOException e) {
            close();
        }
    }

    /** The other phone wants to talk to Hop here. */
    private void opened(int id) throws IOException {
        int to = home.getAsInt();
        Socket s = new Socket();
        Pipe p = new Pipe(id, s);
        synchronized (pipes) {
            if (closed || (id ^ first) < 0x8000 || pipes.size() > 60) return;
            pipes.put(id, p);
        }
        start("hop-up", () -> {
            try {
                if (to == 0) throw new IOException("nobody is home");
                s.setReceiveBufferSize(WINDOW);
                s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), to), 5000);
                s.setTcpNoDelay(true);
                s.setSendBufferSize(WINDOW);
            } catch (IOException e) {
                p.drop(true);
                return;
            }
            start("hop-down", p::down);
            p.up();
        });
    }

    private void read() {
        try {
            while (true) {
                int kind = in.readUnsignedByte(), id = in.readUnsignedShort(), n = in.readUnsignedShort();
                if (kind < OPEN || kind > ROOM || n > MOST) throw new IOException("that is not Hop");
                byte[] b = new byte[n];
                in.readFully(b);
                if (kind == OPEN) {
                    opened(id);
                    continue;
                }
                Pipe p;
                synchronized (pipes) {
                    p = pipes.get(id);
                }
                if (p == null) continue; // it ended on this side a moment ago
                if (kind == DROP) {
                    p.drop(false);
                    continue;
                }
                synchronized (p) {
                    if (kind == DATA) p.queue.add(b);
                    else if (kind == END) p.over = true;
                    else if (kind == ROOM && n == 4) p.room += ByteBuffer.wrap(b).getInt();
                    p.notifyAll();
                }
            }
        } catch (IOException | RuntimeException e) {
            close();
        }
    }

    private void write(int kind, int id, byte[] b, int n) throws IOException {
        byte[] f = new byte[5 + n];
        ByteBuffer.wrap(f).put((byte) kind).putShort((short) id).putShort((short) n).put(b, 0, n);
        send.lock();
        try {
            out.write(f);
        } finally {
            send.unlock();
        }
    }

    boolean closed() {
        synchronized (pipes) {
            return closed;
        }
    }

    void close() {
        Pipe[] all;
        synchronized (pipes) {
            if (closed) return;
            closed = true;
            all = pipes.values().toArray(new Pipe[0]);
        }
        quietly(door);
        quietly(line);
        for (Pipe p : all) p.drop(false);
        ended.run();
    }
}
