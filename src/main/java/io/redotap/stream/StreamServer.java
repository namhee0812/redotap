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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 스트림 서버. 메시지는 4바이트 길이(리틀 엔디안)와 본문이다.
 * 받는 쪽은 INFO 로 묻고, START 나 CONTINUE 로 위치를 준 다음 메시지를 받으며, CONFIRM 으로 받은 위치를 알린다.
 * 확인받은 위치는 체크포인트에 적는다.
 * 받는 쪽이 요청에 댄 이름으로 채널을 고른다. 채널마다 접속은 하나고, 새 접속이 오면 앞의 접속을 끊는다.
 */
public final class StreamServer {

    /** 요청 하나의 길이 상한. 깨진 길이 값으로 메모리를 잡지 않기 위한 값이다. */
    private static final int MAX_REQUEST = 1 << 20;

    /**
     * 받는 쪽 하나에 보낼 것.
     *
     * @param name 받는 쪽이 대야 하는 이름. NULL 이면 어떤 이름이든 받는다
     */
    public record Channel(String name, MessageSource source, Checkpoint checkpoint) {
    }

    private final List<Channel> channels;
    private final PrintStream log;
    /** 채널을 잡고 있는 접속. */
    private final Map<Channel, Connection> active = new HashMap<>();
    private final Set<Connection> open = new HashSet<>();

    /** 어떤 이름이든 받는 채널 하나로 띄운다. */
    public StreamServer(MessageSource source, Checkpoint checkpoint, PrintStream log) {
        this(List.of(new Channel(null, source, checkpoint)), log);
    }

    public StreamServer(List<Channel> channels, PrintStream log) {
        this.channels = List.copyOf(channels);
        this.log = log;
    }

    /** 접속을 받아 접속마다 스레드 하나로 처리한다. 스레드가 인터럽트되거나 소켓이 닫히면 열린 접속을 닫고 끝난다. */
    public void serve(ServerSocket server) throws IOException {
        log.println("listening on port " + server.getLocalPort());
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Connection connection = new Connection(server.accept());
                synchronized (open) {
                    open.add(connection);
                }
                connection.thread.start();
            }
        } finally {
            List<Connection> left;
            synchronized (open) {
                left = new ArrayList<>(open);
            }
            for (Connection connection : left) {
                connection.end();
            }
        }
    }

    private Channel find(String database) {
        for (Channel channel : channels) {
            if (channel.name() == null || channel.name().equals(database)) {
                return channel;
            }
        }
        return null;
    }

    private String names() {
        StringBuilder text = new StringBuilder();
        for (Channel channel : channels) {
            text.append(text.length() == 0 ? "" : ", ").append(channel.name());
        }
        return text.toString();
    }

    /** 접속 하나. 첫 요청의 이름으로 채널을 잡는다. */
    private final class Connection {
        final Socket socket;
        final Thread thread = new Thread(this::run, "redotap-client");
        /** 읽는 쪽이 알려 온, 아직 확인받지 못한 다시 시작할 자리. 로그 시퀀스마다 많아야 하나라 몇 개 되지 않는다. */
        final ArrayDeque<Checkpoint.Restart> points = new ArrayDeque<>();
        Channel channel;
        /** 로그 줄 앞에 붙이는 말. 이름 없는 채널이면 비어 있다. */
        String tag = "";
        /** 접속을 닫으며 보내는 스레드를 멈추는 중. */
        volatile boolean closing;

        Connection(Socket socket) {
            this.socket = socket;
        }

        void run() {
            try (socket) {
                log.println("client connected: " + socket.getRemoteSocketAddress());
                try {
                    handle();
                } catch (IOException | RedoFormatException e) {
                    log.println(tag + "client connection ended: " + e);
                }
                log.println(tag + "client disconnected");
            } catch (IOException e) {
                // 닫다가 난 오류다.
            } finally {
                synchronized (active) {
                    if (channel != null) {
                        active.remove(channel, this);
                    }
                }
                synchronized (open) {
                    open.remove(this);
                }
            }
        }

        /** 소켓을 닫고 이 접속의 스레드가 끝나기를 기다린다. */
        void end() throws IOException {
            socket.close();
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while closing a connection");
            }
        }

        /** 이름에 맞는 채널을 잡는다. 그 채널을 잡고 있던 접속은 끊고, 그 접속이 보내기를 멈춘 뒤에 돌아온다. */
        boolean bind(String code, String database) throws IOException {
            Channel found = find(database);
            if (found == null) {
                log.println("request " + code + " database=" + database + " rejected: groups are " + names());
                return false;
            }
            Connection old;
            synchronized (active) {
                old = active.put(found, this);
            }
            channel = found;
            tag = found.name() == null ? "" : "group " + found.name() + ": ";
            if (old != null) {
                log.println(tag + "new client " + socket.getRemoteSocketAddress() + " replaces "
                        + old.socket.getRemoteSocketAddress());
                old.end();
            }
            return true;
        }

        void handle() throws IOException, RedoFormatException {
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
                    if (channel == null && !bind(codeName(request.code()), request.database())) {
                        writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_INVALID_DATABASE));
                        return;
                    }
                    switch (request.code()) {
                        case Proto.REQUEST_INFO -> {
                            // 항상 이어받기로 답한다. 시작 전이라고 답하면 받는 쪽이 순번 없이 SCN 만 보내서,
                            // 가운데서 끊긴 트랜잭션의 나머지를 건너뛰게 된다.
                            log.println(tag + "request INFO database=" + request.database());
                            writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_REPLICATE));
                        }
                        case Proto.REQUEST_START, Proto.REQUEST_CONTINUE -> {
                            boolean start = request.code() == Proto.REQUEST_START;
                            Long scn = start ? request.scn() : request.cScn();
                            if (scn == null || sender != null) {
                                log.println(tag + "request " + (start ? "START" : "CONTINUE") + " rejected: scn=" + scn
                                        + " streaming=" + (sender != null));
                                writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_INVALID_COMMAND));
                                return;
                            }
                            Resume from = new Resume(scn, start ? null : request.cIdx());
                            log.println(tag + "request " + (start ? "START" : "CONTINUE") + " scn=" + from.scn()
                                    + " idx=" + from.idx());
                            writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_REPLICATE));
                            // 보내기 시작한 접속은 끊길 때 리셋으로 끊기게 한다. 정상으로 닫히면 Debezium 이 다시 붙지 않고 멈춘다.
                            // 프로세스가 죽어 운영체제가 닫을 때도 같다.
                            socket.setSoLinger(true, 0);
                            // 이 뒤로 소켓에 쓰는 것은 보내는 스레드뿐이다.
                            sender = new Thread(() -> send(from, out),
                                    channel.name() == null ? "redotap-sender" : "redotap-sender-" + channel.name());
                            sender.start();
                        }
                        case Proto.REQUEST_CONFIRM -> {
                            // 순번은 쓰지 않는다. 받는 쪽이 늘 0 을 보내고, 0 은 전송에서 빠질 수도 있다.
                            if (request.cScn() != null) {
                                long idx = request.cIdx() == null ? 0 : request.cIdx();
                                channel.checkpoint().confirm(new Resume(request.cScn(), idx), restartFor(request.cScn()));
                                confirms++;
                            }
                        }
                        default -> {
                            log.println(tag + "request with unknown code " + request.code());
                            if (sender == null) {
                                writeFrame(out, Proto.encodeResponse(Proto.RESPONSE_INVALID_COMMAND));
                            }
                            return;
                        }
                    }
                }
            } finally {
                log.println(tag + "confirmations received on this connection: " + confirms);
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
                synchronized (points) {
                    points.clear();
                }
            }
        }

        void send(Resume from, OutputStream out) {
            long[] count = {0};
            try {
                channel.source().run(from, new MessageSource.Sink() {
                    @Override
                    public void send(Message message) throws IOException {
                        writeFrame(out, message.json().getBytes(StandardCharsets.UTF_8));
                        count[0]++;
                    }

                    @Override
                    public void restartPoint(Checkpoint.Restart point) {
                        synchronized (points) {
                            points.addLast(point);
                        }
                    }
                });
            } catch (InterruptedException e) {
                // 접속이 끝나 멈춘 것이다.
            } catch (IOException e) {
                log.println(tag + "sending ended: " + e);
            } catch (RedoFormatException | SQLException | RuntimeException e) {
                // 접속을 닫느라 인터럽트한 것이 DB 호출 도중에 걸리면 DB 오류로 나온다.
                if (!closing) {
                    log.println(tag + "streaming stopped: " + e);
                }
            } finally {
                log.println(tag + "messages sent on this connection: " + count[0]);
                try {
                    // 읽는 쪽 스레드가 끝을 알게 한다.
                    socket.close();
                } catch (IOException e) {
                    // 이미 닫혔다.
                }
            }
        }

        /** 확인받은 커밋 SCN 보다 앞선 자리 중 마지막 것. 없으면 NULL. */
        Checkpoint.Restart restartFor(long confirmedScn) {
            Checkpoint.Restart point = null;
            synchronized (points) {
                while (!points.isEmpty() && points.peekFirst().scn() < confirmedScn) {
                    point = points.pollFirst();
                }
            }
            return point;
        }
    }

    private static String codeName(int code) {
        return switch (code) {
            case Proto.REQUEST_INFO -> "INFO";
            case Proto.REQUEST_START -> "START";
            case Proto.REQUEST_CONTINUE -> "CONTINUE";
            case Proto.REQUEST_CONFIRM -> "CONFIRM";
            default -> Integer.toString(code);
        };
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
