package io.redotap.reader;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 블록을 차례로 쓰는 쪽보다 앞서 읽어 둔다. 읽기를 기다리는 시간이 블록을 처리하는 시간과 겹치게 하려는 것이다.
 * 읽는 스레드 하나가 조각 단위로 읽어 줄에 세우고, 쓰는 쪽은 {@link #next(ByteBuffer)} 로 차례로 받는다.
 */
final class ReadAhead implements AutoCloseable {

    // 앞서 읽어 둘 조각 수. 조각 하나가 1MB 라 이만큼의 메모리를 쓴다.
    private static final int CHUNKS = 4;
    private static final long WAIT_MILLIS = 20;

    private record Chunk(ByteBuffer data, IOException error) {
    }

    private final BlockSource source;
    private final int blockSize;
    private final int chunkBytes;
    private final long limitBlock;
    private final ArrayBlockingQueue<Chunk> ready = new ArrayBlockingQueue<>(CHUNKS);
    private final ArrayBlockingQueue<ByteBuffer> free = new ArrayBlockingQueue<>(CHUNKS + 2);
    private final Thread thread;
    private volatile boolean stopped;
    private boolean ended;

    /** startBlock 부터 limitBlock 앞까지 chunkBytes 씩 읽기 시작한다. */
    ReadAhead(BlockSource source, long startBlock, long limitBlock, int chunkBytes) {
        this.source = source;
        this.blockSize = source.blockSize();
        this.chunkBytes = chunkBytes;
        this.limitBlock = limitBlock;
        for (int i = 0; i < CHUNKS + 2; i++) {
            free.add(ByteBuffer.allocate(chunkBytes));
        }
        thread = new Thread(() -> read(startBlock), "redotap-readahead");
        thread.setDaemon(true);
        thread.start();
    }

    private void read(long block) {
        try {
            while (!stopped && block < limitBlock) {
                ByteBuffer data = take(free);
                if (data == null) {
                    return;
                }
                data.clear();
                data.limit((int) Math.min((long) chunkBytes, (limitBlock - block) * blockSize));
                int want = data.limit();
                int got = source.read(block, data);
                data.flip();
                if (!put(new Chunk(data, null)) || got < want) {
                    return;
                }
                block += got / blockSize;
            }
        } catch (IOException e) {
            put(new Chunk(null, e));
        } catch (RuntimeException e) {
            put(new Chunk(null, new IOException(e)));
        } finally {
            // 더 읽을 것이 없다는 표시.
            put(new Chunk(ByteBuffer.allocate(0), null));
        }
    }

    private ByteBuffer take(ArrayBlockingQueue<ByteBuffer> from) {
        try {
            while (!stopped) {
                ByteBuffer b = from.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                if (b != null) {
                    return b;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private boolean put(Chunk chunk) {
        try {
            while (!stopped) {
                if (ready.offer(chunk, WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /**
     * 다음 조각을 dst 의 맨 앞부터 옮겨 담는다. 읽은 순서대로 이어진다.
     *
     * @return 옮겨 담은 바이트 수. 더 읽을 것이 없으면 0
     */
    int next(ByteBuffer dst) throws IOException {
        if (ended) {
            return 0;
        }
        Chunk chunk;
        try {
            do {
                chunk = ready.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } while (chunk == null && !stopped);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for " + source.name());
        }
        if (chunk == null) {
            return 0;
        }
        if (chunk.error() != null) {
            ended = true;
            throw chunk.error();
        }
        int n = chunk.data().remaining();
        if (n == 0) {
            ended = true;
            return 0;
        }
        dst.clear();
        dst.put(chunk.data());
        free.offer(chunk.data());
        return n;
    }

    /** 읽는 스레드를 멈추고 끝나기를 기다린다. 하고 있던 읽기 하나는 마치게 둔다. */
    @Override
    public void close() {
        stopped = true;
        boolean interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
