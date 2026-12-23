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
         * 트랜잭션 하나의 메시지를 다 넘겼다.
         *
         * @param commitScn 그 트랜잭션의 커밋 SCN
         * @param restartSequence 그 커밋 때 열려 있던 트랜잭션 중 가장 먼저 시작한 것이 든 로그의 시퀀스.
         *        커밋 SCN 이 이보다 큰 위치에서 이어받을 때는 이 로그부터 읽으면 된다
         */
        void transactionSent(long commitScn, long restartSequence);
    }

    /**
     * from 뒤의 메시지를 sink 에 차례로 넘긴다. 더 읽을 것이 없으면 새로 쓰이기를 기다린다.
     * 스레드가 인터럽트되면 InterruptedException 으로 끝난다.
     */
    void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException;
}
