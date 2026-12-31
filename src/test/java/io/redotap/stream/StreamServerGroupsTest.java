package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.output.MessageBuilder.Message;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StreamServerGroupsTest {

    @TempDir
    Path dir;

    private ServerSocket listener;
    private Thread serverThread;
    private final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    private final Map<String, Checkpoint> checkpoints = new ConcurrentHashMap<>();
    /** 그룹마다 지금 돌고 있는 소스 수와 그 최댓값. */
    private final Map<String, AtomicInteger> running = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> mostRunning = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> runs = new ConcurrentHashMap<>();

    /** 그룹 이름을 담은 메시지 하나를 보내고 인터럽트될 때까지 기다린다. */
    private StreamServer.Channel channel(String name) throws IOException {
        Checkpoint checkpoint = new Checkpoint(dir.resolve("test.chk-" + name));
        checkpoints.put(name, checkpoint);
        running.put(name, new AtomicInteger());
        mostRunning.put(name, new AtomicInteger());
        runs.put(name, new AtomicInteger());
        MessageSource source = (from, sink) -> {
            int now = running.get(name).incrementAndGet();
            mostRunning.get(name).accumulateAndGet(now, Math::max);
            runs.get(name).incrementAndGet();
            try {
                sink.send(new Message(from.scn(), 0, name));
                Thread.sleep(Long.MAX_VALUE);
            } finally {
                // 앞 접속의 소스가 멈추기 전에 새 접속의 소스가 돌면 최댓값에 잡히게 늦춘다.
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                running.get(name).decrementAndGet();
            }
        };
        return new StreamServer.Channel(name, source, checkpoint);
    }

    @BeforeEach
    void start() throws IOException {
        List<StreamServer.Channel> channels = new ArrayList<>();
        channels.add(channel("orders"));
        channels.add(channel("pay"));
        listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        StreamServer server = new StreamServer(channels, new PrintStream(logBytes, true));
        serverThread = new Thread(() -> {
            try {
                server.serve(listener);
            } catch (IOException e) {
                // 테스트가 끝나며 소켓을 닫았다.
            }
        });
        serverThread.start();
    }

    @AfterEach
    void stop() throws Exception {
        listener.close();
        serverThread.join(5000);
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket(listener.getInetAddress(), listener.getLocalPort());
        socket.setSoTimeout(5000);
        return socket;
    }

    private static byte[] request(int code, String database, Long cScn) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x08);
        out.write(code);
        if (database != null) {
            out.write(0x12);
            out.write(database.length());
            out.writeBytes(database.getBytes(StandardCharsets.US_ASCII));
        }
        if (cScn != null) {
            out.write(0x40);
            out.write(cScn.intValue());
            out.write(0x48);
            out.write(0);
        }
        return out.toByteArray();
    }

    private static void writeFrame(Socket socket, byte[] body) throws IOException {
        OutputStream out = socket.getOutputStream();
        int n = body.length;
        out.write(new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)});
        out.write(body);
        out.flush();
    }

    /** 접속이 닫혔으면 NULL. */
    private static byte[] readFrame(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        byte[] head = new byte[4];
        if (in.read(head, 0, 1) < 0) {
            return null;
        }
        in.readFully(head, 1, 3);
        byte[] body = new byte[(head[0] & 0xFF) | (head[1] & 0xFF) << 8];
        in.readFully(body);
        return body;
    }

    private static final byte[] REPLICATE = {0x08, 0x04};
    private static final byte[] INVALID_DATABASE = {0x08, 0x06};

    /** INFO 와 CONTINUE 를 보내고 첫 메시지를 받는다. */
    private String stream(Socket socket, String database, long scn) throws IOException {
        writeFrame(socket, request(Proto.REQUEST_INFO, database, null));
        assertArrayEquals(REPLICATE, readFrame(socket));
        writeFrame(socket, request(Proto.REQUEST_CONTINUE, database, scn));
        assertArrayEquals(REPLICATE, readFrame(socket));
        return new String(readFrame(socket), StandardCharsets.US_ASCII);
    }

    private void waitFor(java.util.function.BooleanSupplier done) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out. server log: " + logBytes);
            Thread.sleep(10);
        }
    }

    @Test
    void twoGroupsStreamAtTheSameTimeEachFromItsOwnSource() throws Exception {
        try (Socket orders = connect(); Socket pay = connect()) {
            assertEquals("orders", stream(orders, "orders", 5));
            assertEquals("pay", stream(pay, "pay", 9));
            assertEquals(1, running.get("orders").get());
            assertEquals(1, running.get("pay").get());
            writeFrame(pay, request(Proto.REQUEST_CONFIRM, "pay", 9L));
            waitFor(() -> checkpoints.get("pay").confirmed() != null);
            assertEquals(new Resume(9, 0L), checkpoints.get("pay").confirmed());
            assertEquals(null, checkpoints.get("orders").confirmed());
        }
    }

    @Test
    void aNameThatIsNotAGroupIsRefusedAndTheLogListsTheGroups() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_INFO, "ORCL", null));
            assertArrayEquals(INVALID_DATABASE, readFrame(socket));
            assertEquals(null, readFrame(socket));
        }
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_INFO, null, null));
            assertArrayEquals(INVALID_DATABASE, readFrame(socket));
        }
        waitFor(() -> logBytes.toString().contains("database=null rejected"));
        assertTrue(logBytes.toString().contains("request INFO database=ORCL rejected: groups are orders, pay"),
                logBytes.toString());
        assertEquals(0, runs.get("orders").get() + runs.get("pay").get());
    }

    @Test
    void aNewClientOfAGroupReplacesTheOldOneAfterItsSourceHasStopped() throws Exception {
        try (Socket other = connect(); Socket first = connect(); Socket second = connect()) {
            assertEquals("pay", stream(other, "pay", 1));
            assertEquals("orders", stream(first, "orders", 5));
            assertEquals("orders", stream(second, "orders", 6));
            // 보내던 접속은 리셋으로 끊긴다. 받는 쪽이 다시 붙을 오류로 보게 하려는 것이다.
            org.junit.jupiter.api.Assertions.assertThrows(java.net.SocketException.class, () -> readFrame(first));
            assertEquals(2, runs.get("orders").get());
            assertEquals(1, mostRunning.get("orders").get());
            // 다른 그룹의 접속은 그대로다.
            assertEquals(1, runs.get("pay").get());
            assertEquals(1, running.get("pay").get());
            writeFrame(other, request(Proto.REQUEST_INFO, "pay", null));
            assertArrayEquals(REPLICATE, readFrame(other));
        }
        assertTrue(logBytes.toString().contains("group orders: new client"), logBytes.toString());
    }
}
