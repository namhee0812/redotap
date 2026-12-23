package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.output.MessageBuilder.Message;
import java.io.IOException;
import java.sql.SQLException;

/** 스트림으로 보낼 메시지를 순서대로 만들어 내는 쪽. */
public interface MessageSource {

    /** 메시지를 받는 쪽. */
    interface Sink {
        void send(Message message) throws IOException;

        /**
         * 받는 쪽이 point 의 SCN 보다 뒤의 커밋 SCN 을 확인하면, 그 뒤로는 point 에서 다시 읽기 시작해도 된다.
         * 시퀀스가 앞으로 갈 때만 불린다.
         */
        void restartPoint(Checkpoint.Restart point);
    }

    /**
     * from 뒤의 메시지를 sink 에 차례로 넘긴다. 더 읽을 것이 없으면 새로 쓰이기를 기다린다.
     * 스레드가 인터럽트되면 InterruptedException 으로 끝난다.
     */
    void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException;
}
