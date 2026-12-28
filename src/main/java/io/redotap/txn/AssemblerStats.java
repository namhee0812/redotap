package io.redotap.txn;

import java.util.Map;
import java.util.TreeMap;

/** 트랜잭션 조립 중에 센 것. 0 이 아니면 살펴봐야 하는 항목에는 그렇게 적었다. */
public final class AssemblerStats {

    /** 시작 레코드로 만든 트랜잭션 수. */
    public long begun;
    /** 순번이 0 이라 건너뛴 시작 레코드 수. */
    public long beginSkipped;
    /** 커밋으로 끝난 트랜잭션 수. */
    public long committed;
    /** 롤백으로 끝난 트랜잭션 수. */
    public long rolledBack;
    /** 시작을 보지 못한 트랜잭션의 끝 레코드 수. 읽기 시작 전에 열린 트랜잭션이다. */
    public long endWithoutTransaction;
    /** 트랜잭션에 넣은 연산 수. */
    public long opsAdded;
    /** 대상 객체의 것이 아니라 넣지 않은 연산 수. */
    public long opsFiltered;
    /** 대상 객체의 것이 아니라 넘긴 롤백 벡터 수. */
    public long rollbackFiltered;
    /** 시작을 보지 못한 트랜잭션의 연산이라 버린 수. */
    public long opsWithoutTransaction;
    /** 다루지 않는 종류라 버린 연산 수. */
    public long opsSkipped;
    /** 부분 롤백으로 되돌린 연산 수. */
    public long opsRolledBack;
    /** 인덱스 연산이라 넘긴 짝의 수. */
    public long indexPairs;
    /** 대상이 아니라 넘긴 롤백 벡터 수. */
    public long rollbackIgnored;
    /** 시작을 보지 못한 트랜잭션의 롤백 벡터 수. */
    public long rollbackWithoutTransaction;
    /** 되돌릴 연산과 짝이 맞지 않은 롤백 벡터 수. 0 이어야 한다. */
    public long rollbackMismatch;
    /** 짝이 맞지 않은 경우의 종류별 수. 키는 "롤백의 연산 on 마지막 연산" 이다. */
    public final Map<String, Long> rollbackMismatchKinds = new TreeMap<>();
    /** 되돌릴 연산이 남아 있지 않은 롤백 벡터 수. 0 이어야 한다. */
    public long rollbackOnEmpty;
    /** undo 와 짝 벡터의 블록 주소가 다른 수. 0 이어야 한다. */
    public long blockAddressMismatch;
    /** 행 연산의 undo 뒤에 모르는 벡터가 온 수. */
    public long unknownUndoPair;
    /** 행 연산의 롤백 앞에 모르는 벡터가 온 수. */
    public long unknownRollbackPair;
    /** undo 바로 뒤에 시작, 끝, 롤백, DDL 벡터가 온 수. undo 는 버리고 뒤 벡터는 처리한다. */
    public long undoBeforeControl;
    /** 암호화돼 읽지 못한 벡터 수. */
    public long encryptedVectors;
    /** DDL 벡터 수. */
    public long ddlVectors;
    /** 온전히 읽은 문장 수. 여러 벡터로 나뉜 문장도 하나로 센다. */
    public long ddlStatements;
    /** 조각이 빠지거나 순서가 어긋나 버린 문장 수. */
    public long ddlIncomplete;
    /** 문장을 담았지만 열린 트랜잭션을 찾지 못해 버린 수. */
    public long ddlWithoutTransaction;
    /** 지금 열려 있는 트랜잭션 수. */
    public long open;
}
