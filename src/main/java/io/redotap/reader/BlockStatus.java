package io.redotap.reader;

/** 데이터 블록 하나를 검사한 결과. */
public enum BlockStatus {
    /** 이 파일의 유효한 블록. */
    OK,
    /** 블록의 시퀀스가 파일의 시퀀스보다 작다. 아직 이 자리에 쓰이지 않았다. */
    NOT_WRITTEN,
    /** 블록의 시퀀스가 파일의 시퀀스보다 크다. 파일이 재사용되어 덮어쓰였다. */
    OVERWRITTEN,
    /** 블록 서명이 다르다. */
    BAD_SIGNATURE,
    /** 블록 번호가 기대한 값과 다르다. */
    BAD_BLOCK_NUMBER,
    /** 체크섬이 맞지 않는다. 쓰는 도중의 블록일 수 있다. */
    BAD_CHECKSUM
}
