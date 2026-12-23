package io.redotap.stream;

import io.redotap.output.MessageBuilder.Message;
import java.util.List;

/**
 * 받는 쪽이 이어받을 위치. idx 가 NULL 이면 그 SCN 까지의 커밋을 전부 받은 것이다.
 *
 * @param scn 커밋 SCN
 * @param idx 그 커밋 SCN 안에서 마지막으로 받은 메시지의 순번
 */
public record Resume(long scn, Long idx) {

    /**
     * 트랜잭션 하나의 메시지를 통째로 건너뛸지. 이 위치가 가운데 든 트랜잭션은 건너뛰지 않고 처음부터 다시 보낸다.
     * 받는 쪽이 앞부분을 순번으로 버린다.
     */
    public boolean skips(List<Message> transaction) {
        Message last = transaction.get(transaction.size() - 1);
        if (last.cScn() != scn) {
            return last.cScn() < scn;
        }
        return idx == null || last.cIdx() <= idx;
    }
}
