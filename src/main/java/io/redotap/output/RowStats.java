package io.redotap.output;

/** 행 조립 통계. rows 로 시작하지 않는 것은 정상이면 0 이어야 한다. */
public final class RowStats {

    public long rowsInsert;
    public long rowsUpdate;
    public long rowsDelete;
    /** 대상 테이블이 아니어서 넘긴 연산. */
    public long opsFiltered;
    /** 클러스터 키나 파티션 이동 표시가 있어 넘긴 조각. */
    public long piecesKeyFlag;
    /** 머리나 보충 로그를 해석하지 못해 넘긴 조각. */
    public long piecesUnparsed;
    /** 보충 로그가 없어 조각 하나를 행 하나로 본 경우. */
    public long piecesWithoutSuppLog;
    /** 앞 조각들과 행 위치가 달라 앞의 것을 버린 경우. */
    public long piecesGroupMismatch;
    /** 트랜잭션이 끝났는데 마지막 조각이 오지 않은 행. */
    public long rowsIncomplete;
    /** 풀지 못하는 형식(압축, 뭉친 UPDATE)이라 버린 행. */
    public long rowsUnsupported;
    /** 컬럼 번호가 사전의 컬럼 수를 넘어 버린 행. */
    public long rowsColumnOutOfRange;
    /** 다건 연산에서 한 조각으로 완전하지 않아 버린 행. */
    public long rowsMultiPartial;
}
