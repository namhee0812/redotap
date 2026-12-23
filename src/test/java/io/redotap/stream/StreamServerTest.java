package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StreamServerTest {

    @TempDir
    Path dir;

    private ServerSocket listener;
    private Thread serverThread;
    private Checkpoint checkpoint;
    private final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    private final List<Resume> asked = new CopyOnWriteArrayList<>();
    /** 소스가 보낼 것. 다 보낸 뒤에는 인터럽트될 때까지 기다린다. */
    private volatile List<Message> toSend = List.of();
    private volatile List<Checkpoint.Restart> toOffer = List.of();
    private volatile CountDownLatch sourceEnded = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        checkpoint = new Checkpoint(dir.resolve("test.chk"));
        MessageSource source = (from, sink) -> {
            asked.add(from);
            try {
                for (Message message : toSend) {
                    sink.send(message);
                }
                for (Checkpoint.Restart point : toOffer) {
                    sink.restartPoint(point);
                }
                Thread.sleep(Long.MAX_VALUE);
            } finally {
                sourceEnded.countDown();
            }
        };
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        StreamServer server = new StreamServer(source, checkpoint, new PrintStream(logBytes, true));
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

    private static void varint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }

    /** 요청 하나. 값이 NULL 인 필드는 넣지 않는다. */
    private static byte[] request(int code, Long scn, Long cScn, Long cIdx) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x08);
        varint(out, code);
        out.write(0x12);
        out.write(2);
        out.write('D');
        out.write('B');
        if (scn != null) {
            out.write(0x18);
            varint(out, scn);
        }
        if (cScn != null) {
            out.write(0x40);
            varint(out, cScn);
        }
        if (cIdx != null) {
            out.write(0x48);
            varint(out, cIdx);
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

    private static byte[] readFrame(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        byte[] head = new byte[4];
        in.readFully(head);
        int n = (head[0] & 0xFF) | (head[1] & 0xFF) << 8 | (head[2] & 0xFF) << 16 | (head[3] & 0xFF) << 24;
        byte[] body = new byte[n];
        in.readFully(body);
        return body;
    }

    private static final byte[] REPLICATE = {0x08, 0x04};

    private void waitFor(java.util.function.BooleanSupplier done) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out. server log: " + logBytes);
            Thread.sleep(10);
        }
    }

    @Test
    void infoIsAlwaysAnsweredWithReplicate() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_INFO, null, null, null));
            assertArrayEquals(REPLICATE, readFrame(socket));
            writeFrame(socket, request(Proto.REQUEST_INFO, null, null, null));
            assertArrayEquals(REPLICATE, readFrame(socket));
        }
        assertTrue(asked.isEmpty());
    }

    @Test
    void continueStartsTheSourceAtTheGivenPositionAndFramesItsMessages() throws Exception {
        toSend = List.of(new Message(100, 0, "{\"a\":1}"), new Message(100, 1, "{\"한\":2}"));
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 7L));
            assertArrayEquals(REPLICATE, readFrame(socket));
            assertEquals("{\"a\":1}", new String(readFrame(socket), StandardCharsets.UTF_8));
            assertEquals("{\"한\":2}", new String(readFrame(socket), StandardCharsets.UTF_8));
        }
        assertEquals(List.of(new Resume(100, 7L)), asked);
    }

    @Test
    void startCarriesNoIndex() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_START, 55L, null, null));
            assertArrayEquals(REPLICATE, readFrame(socket));
        }
        waitFor(() -> !asked.isEmpty());
        assertEquals(List.of(new Resume(55, null)), asked);
    }

    @Test
    void confirmIsWrittenToTheCheckpoint() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 0L));
            readFrame(socket);
            writeFrame(socket, request(Proto.REQUEST_CONFIRM, null, 120L, 3L));
            waitFor(() -> checkpoint.confirmed() != null);
        }
        assertEquals(new Resume(120, 3L), new Checkpoint(dir.resolve("test.chk")).confirmed());
        assertNull(checkpoint.restart());
    }

    @Test
    void confirmWithoutIndexIsAccepted() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 0L));
            readFrame(socket);
            writeFrame(socket, request(Proto.REQUEST_CONFIRM, null, 120L, null));
            waitFor(() -> checkpoint.confirmed() != null);
        }
        assertEquals(new Resume(120, 0L), checkpoint.confirmed());
        // 접속을 닫은 뒤에 서버가 적는다.
        waitFor(() -> logBytes.toString().contains("confirmations received on this connection: 1"));
    }

    @Test
    void confirmMovesTheRestartPointToTheLastOneBeforeTheConfirmedScn() throws Exception {
        toSend = List.of(new Message(100, 0, "{}"));
        toOffer = List.of(new Checkpoint.Restart(5, 110, new byte[] {1}), new Checkpoint.Restart(6, 119, new byte[] {2}),
                new Checkpoint.Restart(7, 120, new byte[] {3}), new Checkpoint.Restart(8, 130, new byte[] {4}));
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 0L));
            readFrame(socket);
            readFrame(socket);
            // 자리를 알리는 것은 메시지 뒤라서 잠깐 기다린다.
            Thread.sleep(200);
            writeFrame(socket, request(Proto.REQUEST_CONFIRM, null, 120L, 0L));
            waitFor(() -> checkpoint.confirmed() != null);
            // 확인한 커밋 SCN 과 같은 자리(120)는 쓰지 않는다.
            assertEquals(6, checkpoint.restart().sequence());
            assertEquals(119, checkpoint.restart().scn());
            writeFrame(socket, request(Proto.REQUEST_CONFIRM, null, 125L, 0L));
            waitFor(() -> checkpoint.confirmed().scn() == 125);
            assertEquals(7, checkpoint.restart().sequence());
        }
        Checkpoint.Restart saved = new Checkpoint(dir.resolve("test.chk")).restart();
        assertEquals(7, saved.sequence());
        assertArrayEquals(new byte[] {3}, saved.dictionary());
    }

    @Test
    void restartPointsOfAClosedConnectionAreNotUsedByTheNextOne() throws Exception {
        toOffer = List.of(new Checkpoint.Restart(5, 110, new byte[] {1}));
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 0L));
            readFrame(socket);
            Thread.sleep(200);
        }
        assertTrue(sourceEnded.await(5, TimeUnit.SECONDS));
        toOffer = List.of();
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 100L, 0L));
            readFrame(socket);
            writeFrame(socket, request(Proto.REQUEST_CONFIRM, null, 500L, 0L));
            waitFor(() -> checkpoint.confirmed() != null);
        }
        assertNull(checkpoint.restart());
    }

    @Test
    void disconnectStopsTheSourceAndTheNextClientIsServed() throws Exception {
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_CONTINUE, null, 1L, 0L));
            readFrame(socket);
        }
        assertTrue(sourceEnded.await(5, TimeUnit.SECONDS));
        try (Socket socket = connect()) {
            writeFrame(socket, request(Proto.REQUEST_INFO, null, null, null));
            assertArrayEquals(REPLICATE, readFrame(socket));
        }
        assertTrue(!logBytes.toString().contains("streaming stopped"), logBytes.toString());
    }
}
