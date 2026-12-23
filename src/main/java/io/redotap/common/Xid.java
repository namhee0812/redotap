package io.redotap.common;

/**
 * 트랜잭션 ID.
 *
 * @param usn undo 세그먼트 번호
 * @param slot 그 세그먼트의 트랜잭션 테이블 슬롯
 * @param sqn 슬롯이 재사용될 때마다 올라가는 순번
 */
public record Xid(int usn, int slot, long sqn) {

    @Override
    public String toString() {
        return usn + "." + slot + "." + sqn;
    }
}
