package io.redotap.parser;

import java.util.List;

/**
 * 로그 라이터가 한 번에 내려쓴 묶음 하나.
 *
 * @param startBlock 묶음의 첫 블록 번호
 * @param endBlock 묶음 다음 블록 번호
 * @param scn 묶음 헤더의 SCN
 * @param timestamp 묶음 헤더의 시각 원값
 * @param records 묶음 안의 레코드. 처리 순서로 정렬돼 있다
 */
public record Lwn(long startBlock, long endBlock, long scn, long timestamp, List<RedoRecord> records) {
}
