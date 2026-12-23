package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.output.MessageBuilder.Message;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayDeque;

/**
 * 스트림 서버. 한 번에 접속 하나만 받는다. 메시지는 4바이트 길이(리틀 엔디안)와 본문이다.
 * 받는 쪽은 INFO 로 묻고, START 나 CONTINUE 로 위치를 준 다음 메시지를 받으며, CONFIRM 으로 받은 위치를 알린다.
 * 확인받은 위치는 체크포인트에 적는다.
 */
public final class StreamServer {

    /** 요청 하나의 길이 상한. 깨진 길이 값으로 메모리를 잡지 않기 위한 값이다. */
    private static final int MAX_REQUEST = 1 << 20;
    private static final int MAX_UNCONFIRMED = 1 << 20;

    private final MessageSource source;
    private final Checkpoint checkpoint;
    private final PrintStream log;
    /** 보냈지만 아직 확인받지 못한 트랜잭션의 (커밋 SCN, 시작 시퀀스). 보낸 순서다. */
    private final ArrayDeque<long[]> sent = new ArrayDeque<>();
    /** 접속을 닫으며 보내는 스레드를 멈추는 중. */
    private volatile boolean closing;

    public StreamServer(MessageSource source, Checkpoint checkpoint, PrintStream log) {
        this.source = source;
        this.checkpoint = checkpoint;
        this.log = log;
    }

    /** 접속을 차례로 받아 처리한다. 스레드가 인터럽트되거나 소켓이 닫히면 끝난다. */
    public void serve(ServerSocket server) throws IOException {
        log.println("listening on port " + server.getLocalPort());
        while (!Thread.currentThread().isInterrupted()) {
            try (Socket socket = server.accept()) {
                log.println("client connected: " + socket.getRemoteSocketAddress());
                try {
                    handle(socket);
                } catch (IOException | RedoFormatException e) {
                    log.println("client connection ended: " + e);
                }
                log.println("client disconnected");
            }
        }
    }

    private void handle(Socket socket) throws IOException, RedoFormatException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        Thread sender = null;
        long confirms = 0;
        try {
            while (true) {
                byte[] body = readFrame(in);
                if (body == null) {
                    return;
                }
                Proto.Request request = Proto.decodeRequest(body);
                switch (request.code()) {
                    case Proto.REQUEST_INFO -> {
                        // 항상 이어받기로 답한다. 시작 전이라고 답하면 받는 쪽이 순번 없이 SCN 만 보내서,
                        // 가운데서 끊긴 트랜잭션의 나머지를 건너뛰게 된다.
                        log.println("request INFO database=" + request.database());
                        writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_REPLICATE));
                    }
                    case Proto.REQUEST_START, Proto.REQUEST_CONTINUE -> {
                        boolean start = request.code() == Proto.REQUEST_START;
                        Long scn = start ? request.scn() : request.cScn();
                        if (scn == null || sender != null) {
                            log.println("request " + (start ? "START" : "CONTINUE") + " rejected: scn=" + scn
                                    + " streaming=" + (sender != null));
                            writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_INVALID_COMMAND));
                            return;
                        }
                        Resume from = new Resume(scn, start ? null : request.cIdx());
                        log.println("request " + (start ? "START" : "CONTINUE") + " scn=" + from.scn() + " idx=" + from.idx());
                        writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_REPLICATE));
                        // 이 뒤로 소켓에 쓰는 것은 보내는 스레드뿐이다.
                        sender = new Thread(() -> send(from, out, socket), "redotap-sender");
                        sender.start();
                    }
                    case Proto.REQUEST_CONFIRM -> {
                        if (request.cScn() != null && request.cIdx() != null) {
                            checkpoint.confirm(new Resume(request.cScn(), request.cIdx()), restartSequenceFor(request.cScn()));
                            confirms++;
                        }
                    }
                    default -> {
                        log.println("request with unknown code " + request.code());
                        if (sender == null) {
                            writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_INVALID_COMMAND));
                        }
                        return;
                    }
                }
            }
        } finally {
            log.println("confirmations received on this connection: " + confirms);
            if (sender != null) {
                closing = true;
                sender.interrupt();
                try {
                    sender.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                closing = false;
            }
            synchronized (sent) {
                sent.clear();
            }
        }
    }

    private void send(Resume from, OutputStream out, Socket socket) {
        long[] count = {0};
        try {
            source.run(from, new MessageSource.Sink() {
                @Override
                public void send(Message message) throws IOException {
                    writeFrame(out, message.json().getBytes(StandardCharsets.UTF_8));
                    count[0]++;
                }

                @Override
                public void transactionSent(long commitScn, long restartSequence) {
                    synchronized (sent) {
                        // 같은 커밋 SCN 은 마지막 것만 둔다. 너무 쌓이면 더 넣지 않는다. 시작 시퀀스가 덜 앞으로 갈 뿐이다.
                        if (!sent.isEmpty() && sent.peekLast()[0] == commitScn) {
                            sent.pollLast();
                        }
                        if (sent.size() < MAX_UNCONFIRMED) {
                            sent.addLast(new long[] {commitScn, restartSequence});
                        }
                    }
                }
            });
        } catch (InterruptedException e) {
            // 접속이 끝나 멈춘 것이다.
        } catch (IOException e) {
            log.println("sending ended: " + e);
        } catch (RedoFormatException | SQLException | RuntimeException e) {
            // 접속을 닫느라 인터럽트한 것이 DB 호출 도중에 걸리면 DB 오류로 나온다.
            if (!closing) {
                log.println("streaming stopped: " + e);
            }
        } finally {
            log.println("messages sent on this connection: " + count[0]);
            try {
                // 읽는 쪽 스레드가 끝을 알게 한다.
                socket.close();
            } catch (IOException e) {
                // 이미 닫혔다.
            }
        }
    }

    /**
     * 확인받은 커밋 SCN 보다 앞선 커밋 중 마지막 것의 시작 시퀀스. 그 로그부터 읽으면 확인받은 커밋 SCN 이후의
     * 트랜잭션이 전부 온전히 나온다. 해당하는 것이 없으면 {@link Checkpoint#NO_SEQUENCE}.
     */
    private long restartSequenceFor(long confirmedScn) {
        long sequence = Checkpoint.NO_SEQUENCE;
        synchronized (sent) {
            while (!sent.isEmpty() && sent.peekFirst()[0] < confirmedScn) {
                sequence = sent.pollFirst()[1];
            }
        }
        return sequence;
    }

    /** 접속이 프레임 경계에서 끝났으면 NULL. */
    private static byte[] readFrame(DataInputStream in) throws IOException {
        byte[] size = new byte[4];
        int first = in.read(size, 0, 1);
        if (first < 0) {
            return null;
        }
        in.readFully(size, 1, 3);
        long length = (size[0] & 0xFFL) | (size[1] & 0xFFL) << 8 | (size[2] & 0xFFL) << 16 | (size[3] & 0xFFL) << 24;
        if (length > MAX_REQUEST) {
            throw new IOException("request of " + length + " bytes is over the limit");
        }
        byte[] body = new byte[(int) length];
        try {
            in.readFully(body);
        } catch (EOFException e) {
            throw new IOException("connection closed inside a request");
        }
        return body;
    }

    private static void writeFrame(OutputStream out, byte[] body) throws IOException {
        byte[] frame = new byte[body.length + 4];
        frame[0] = (byte) body.length;
        frame[1] = (byte) (body.length >>> 8);
        frame[2] = (byte) (body.length >>> 16);
        frame[3] = (byte) (body.length >>> 24);
        System.arraycopy(body, 0, frame, 4, body.length);
        out.write(frame);
        out.flush();
    }
}
