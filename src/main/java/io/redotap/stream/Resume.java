package io.redotap.stream;

/**
 * 받는 쪽이 이어받을 위치. idx 가 NULL 이면 그 SCN 까지의 커밋을 전부 받은 것이다.
 *
 * @param scn 커밋 SCN
 * @param idx 그 커밋 SCN 안에서 마지막으로 받은 메시지의 순번
 */
public record Resume(long scn, Long idx) {

    /**
     * 커밋 SCN 이 cScn 이고 마지막 메시지의 순번이 lastIdx 인 트랜잭션을 통째로 건너뛸지.
     * 이 위치가 가운데 든 트랜잭션은 건너뛰지 않고 처음부터 다시 보낸다. 받는 쪽이 앞부분을 순번으로 버린다.
     */
    public boolean skips(long cScn, long lastIdx) {
        if (cScn != scn) {
            return cScn < scn;
        }
        return idx == null || lastIdx <= idx;
    }

    /** 건너뛸지가 마지막 메시지의 순번에 달렸는지. 아니면 {@link #skips} 에 순번으로 아무 값이나 줘도 된다. */
    public boolean needsLastIndex(long cScn) {
        return cScn == scn && idx != null;
    }
}
