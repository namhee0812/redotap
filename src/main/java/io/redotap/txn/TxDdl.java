package io.redotap.txn;

/**
 * 트랜잭션 안에서 실행된 DDL 문장 하나. 글은 DB 문자셋의 바이트 그대로다.
 *
 * @param type DDL 종류 번호
 * @param owner 대상 객체의 소유자
 * @param name 대상 객체의 이름
 * @param obj 대상 객체 번호. 없으면 0
 * @param sql 문장
 */
public record TxDdl(int type, byte[] owner, byte[] name, long obj, byte[] sql) {
}
