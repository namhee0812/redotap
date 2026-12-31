-- redotap 이 다시 시작할 자리를 두는 테이블. redotap 이 접속하는 계정(db.user)으로 만든다.
-- RAC 에서는 이 테이블이 있어야 서버가 뜬다. 이름을 바꾸면 설정의 checkpoint.table 에 적는다.
CREATE TABLE REDOTAP_CHECKPOINT (
    NAME            VARCHAR2(255) NOT NULL,
    START_SEQUENCE  NUMBER NOT NULL,
    START_THREADS   VARCHAR2(4000),
    DICTIONARY_SCN  NUMBER,
    CONFIRMED_SCN   NUMBER,
    CONFIRMED_IDX   NUMBER,
    DICTIONARY      BLOB,
    UPDATED         TIMESTAMP,
    CONSTRAINT REDOTAP_CHECKPOINT_PK PRIMARY KEY (NAME)
);
