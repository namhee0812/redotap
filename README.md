# redotap

Oracle redo 로그를 직접 읽어 변경 데이터를 Debezium 으로 내보내는 CDC 엔진이다. Java 로 구현한다.

Debezium Oracle 커넥터의 OpenLogReplicator 어댑터(`database.connection.adapter=olr`)가 쓰는 네트워크 프로토콜로 말한다. Debezium 은 수정하지 않는다.

**상태: 개발 중.** 온라인 redo 파일 하나를 읽어 Debezium 클라이언트에 보내는 데까지 된다. 로그 스위치를 넘어 따라가기, 아카이브 로그, 재기동 복구, RAC, ASM 은 아직 없다. 아래 "되는 것과 안 되는 것"을 먼저 본다.

## 요구 사항

| 항목 | 값 |
|---|---|
| 실행 | JDK 17 이상. 그 밖의 라이브러리는 필요 없다 (Oracle JDBC 는 jar 안에 들어 있다) |
| 빌드 | JDK 17, 인터넷 접속 (Maven 이 의존성을 받는다). Maven 은 `mvnw` 가 받는다 |
| 실행 위치 | redo 파일을 읽을 수 있는 곳. 지금은 Oracle 서버 위에서 redo 파일을 직접 연다 |
| OS 계정 | redo 파일을 읽을 수 있는 계정 (보통 `oracle`). root 권한은 필요 없다 |
| Oracle | 19c (19.20, 단일 인스턴스, 파일 시스템, 리틀 엔디안) 에서만 확인했다 |

네이티브 코드가 없어 빌드한 jar 를 그대로 옮겨 쓴다. Oracle 서버에 컴파일러가 없어도 된다. JDK 는 압축을 풀어 두기만 하면 된다 (설치 권한 불필요).

## 빌드

```bash
./mvnw package
```

결과물은 `target/redotap-0.1.0-SNAPSHOT.jar` 하나다. 단위 테스트가 같이 돈다.

## 설치

디렉토리 하나에 아래 파일을 둔다. 위치는 어디든 된다.

```
/home/oracle/redotap/
  redotap         실행 스크립트 (저장소 최상위의 것)
  redotap.jar     빌드한 jar (target/redotap-0.1.0-SNAPSHOT.jar 를 이 이름으로)
  redotap.conf    설정 (redotap.conf.example 을 복사해 고친다)
  jdk/            JDK 17 을 푼 것. JAVA_HOME 이나 PATH 에 JDK 17 이 있으면 없어도 된다
  work/           로그, pid 파일, 체크포인트 파일 (스크립트가 만든다)
```

## DB 쪽 준비

### 보충 로깅

DB 의 최소 보충 로깅이 켜져 있어야 한다. 한 행이 여러 조각으로 기록될 때 조각을 묶는 기준이 보충 로그에 있다.

```sql
ALTER DATABASE ADD SUPPLEMENTAL LOG DATA;
```

UPDATE 와 DELETE 에서 바뀌지 않은 컬럼의 값도 받으려면 테이블에 전체 컬럼 보충 로깅을 건다. 없으면 바뀐 컬럼만 나온다.

```sql
ALTER TABLE <소유자>.<테이블> ADD SUPPLEMENTAL LOG DATA (ALL) COLUMNS;
```

### 접속 계정의 권한

redotap 은 기동할 때 DB 에 접속해 사전을 읽고, 그 뒤의 사전 변경은 redo 에서 따라간다.

```sql
GRANT CREATE SESSION TO <계정>;
GRANT SELECT ON SYS.V_$DATABASE TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.USER$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.OBJ$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TAB$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.COL$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABPART$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABCOMPART$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABSUBPART$ TO <계정>;
```

OpenLogReplicator 용으로 권한을 준 계정이면 사전 테이블 권한은 이미 있다. redotap 이 쓰는 것은 그 목록의 일부다 (`CCOL$`, `CDEF$`, `ECOL$`, `LOB$`, `DEFERRED_STG$`, `TS$`, XDB 테이블은 지금 읽지 않는다). `V$DATABASE` 는 `SELECT_CATALOG_ROLE` 로도 된다.

대상 테이블 자체에 대한 SELECT 권한은 redotap 에는 필요 없다 (Debezium 의 스냅샷에는 필요하다).

## 설정

`redotap.conf` 는 `키=값` 줄로 된 파일이다. 모르는 키가 있으면 기동하지 않는다.

| 키 | 내용 |
|---|---|
| `port` | Debezium 이 접속하는 포트 |
| `db.url` | JDBC URL. 예: `jdbc:oracle:thin:@//localhost:1521/o19c` |
| `db.user` | DB 계정 |
| `db.password` | DB 비밀번호. 비우면 환경 변수 `REDOTAP_DB_PASSWORD` 에서 받는다. 환경 변수가 있으면 그쪽이 우선이다 |
| `owners` | 내보낼 테이블의 소유자. 여럿이면 쉼표로 나눈다. 그 소유자의 테이블 전부가 대상이다 (테이블 단위 필터는 아직 없다) |
| `redo.file` | 읽을 온라인 로그 파일. **지금 쓰이고 있는 파일 하나**를 적는다 |
| `checkpoint.file` | 받는 쪽이 확인한 마지막 위치(`c_scn c_idx`)를 적는 파일 |

- 파일에 비밀번호를 적으면 권한이 600 이어야 한다. 아니면 기동하지 않는다.
- 파일 경로가 상대 경로면 설정 파일이 있는 디렉토리 기준이다.
- 다른 설정 파일을 쓰려면 환경 변수 `REDOTAP_CONF` 에 경로를 준다.

## 실행

```bash
./redotap            # 이 터미널에서 띄운다. Ctrl-C 로 정지
./redotap start      # 뒤에서 띄운다. 로그는 work/redotap.log, pid 는 work/redotap.pid
./redotap stop       # start 로 띄운 것을 내린다
./redotap status     # 떠 있는지. 떠 있으면 종료 코드 0, 아니면 3
```

- 기동하면 `redo.file` 을 처음부터 읽고, 끝에 닿으면 0.5초마다 새로 쓰인 부분을 이어 읽는다.
- 정지할 때 따로 정리할 것은 없다.
- 체크포인트 파일은 지금은 기록만 한다. 다시 읽는 위치는 받는 쪽이 보내는 값으로 정한다. 초기화하려면 파일을 지운다.

### Debezium 연결

Debezium Oracle 커넥터 3.7.1 의 클라이언트로 확인했다. 커넥터 설정:

```properties
database.connection.adapter=olr
openlogreplicator.host=<redotap 이 도는 호스트>
openlogreplicator.port=<포트>
openlogreplicator.source=<아무 이름>
```

OpenLogReplicator 와 다른 점:

| 항목 | OpenLogReplicator | redotap |
|---|---|---|
| 프로토콜 | 요청·응답은 protobuf, 메시지 본문은 JSON, 4바이트 길이 + 본문 | 같다 |
| 메시지 단위 | 설정에 따름 | 메시지 하나에 연산 하나 (`begin`, 행 변경, `commit`) |
| 위치의 `c_scn` | 2.0.0 은 트랜잭션 시작 SCN | **커밋 SCN** |
| 위치의 `c_idx` | 메시지 순번 | 같은 커밋 SCN 안의 메시지 순번 (0부터) |
| INFO 요청의 응답 | 시작 전이면 READY | **항상 REPLICATE** (받는 쪽이 늘 CONTINUE 로 위치를 보낸다) |
| `openlogreplicator.source` | 설정의 소스 이름과 같아야 함 | 확인하지 않는다 |
| 체크포인트 메시지(`chkpt`) | 보낸다 | **아직 보내지 않는다** |
| DDL 메시지(`ddl`) | 보낸다 | **아직 보내지 않는다** |
| 인증 | 없음 | 없음 (계획에 있다) |

재접속 규칙: 받는 쪽이 보낸 위치가 어떤 트랜잭션의 가운데면, 그 트랜잭션을 `begin` 부터 같은 번호로 다시 보낸다. 그보다 앞선 트랜잭션은 보내지 않는다.

### 진단 명령

redo 파일 하나를 읽어 표준 출력으로 낸다. 서버 없이 동작을 확인할 때 쓴다. 이 명령들은 설정 파일을 읽지 않고, DB 비밀번호를 환경 변수 `REDOTAP_DB_PASSWORD` 로만 받는다.

```bash
./redotap header  <redo 파일>      # 파일 헤더
./redotap scan    <redo 파일>      # 블록 검사
./redotap records <redo 파일>      # 레코드 통계
./redotap txns    <redo 파일>      # 조립한 트랜잭션
./redotap dict    <JDBC URL> <DB 계정> <소유자>[,...] [SCN]               # 읽은 사전
./redotap rows    <redo 파일> <JDBC URL> <DB 계정> <소유자>[,...] [SCN]   # 풀어낸 행
./redotap events  <redo 파일> <JDBC URL> <DB 계정> <소유자>[,...] [SCN]   # 보낼 메시지(JSON)
```

`[SCN]` 은 사전을 읽을 시점이다. 생략하면 현재 SCN 이다. 파일 안에서 DDL 이 일어난 테이블을 맞게 풀려면 그 파일의 첫 SCN 을 준다 (`header` 출력에 있다). 서버는 항상 파일의 첫 SCN 으로 읽는다.

## 메시지 형식

```json
{"scn":10334097,"tm":1798003225000000000,"xid":"0x0017.00b.00000258","db":"O19C",
 "c_scn":10334097,"c_idx":1,
 "payload":[{"op":"u","schema":{"owner":"DBZTEST","table":"RT_TXN_TEST","obj":74982},
             "num":0,"rid":"AAASTmAAHAABL6EAAA","before":{"N":1},"after":{"N":1001}}]}
```

| 타입 | 표기 |
|---|---|
| NUMBER, FLOAT, BINARY_FLOAT, BINARY_DOUBLE | JSON 숫자. 무한대와 NaN 은 문자열 |
| VARCHAR2, CHAR, NVARCHAR2, NCHAR | 문자열 |
| DATE, TIMESTAMP, TIMESTAMP WITH LOCAL TIME ZONE | epoch 나노초 (저장된 연월일시를 UTC 로 보고 센다) |
| TIMESTAMP WITH TIME ZONE | `"<epoch 나노초>,+09:00"` |
| RAW | 16진수 문자열 |
| INTERVAL YEAR TO MONTH | `"+1-02"` |
| INTERVAL DAY TO SECOND | `"+1,02:03:04.000000000"` |

redo 에 기록되지 않은 컬럼은 `before`, `after` 에 넣지 않는다. NULL 은 `null` 이다.

## 되는 것과 안 되는 것

실제 redo 로 확인한 것:

- INSERT, UPDATE, DELETE, 다건 INSERT, 부분 롤백(SAVEPOINT), 전체 롤백
- 한 블록에 안 들어가는 행, 행 이주, 파티션 테이블, 사용 안 함으로 표시한 컬럼이 있는 테이블
- 위 표의 타입, DB 문자셋 KO16MSWIN949, 국가 문자셋 AL16UTF16
- DDL 뒤에도 계속 풀기: 컬럼 추가·삭제·이름 변경·길이 변경, 테이블 생성·삭제·이름 변경·비우기, 파티션 추가·삭제·비우기

아직 안 되는 것:

| 항목 | 지금의 동작 |
|---|---|
| 로그 스위치 | 따라가지 않는다. 지정한 파일만 읽는다 |
| 아카이브 로그, 여러 파일 이어 읽기 | 없다 |
| 재기동 복구 | 재접속할 때마다 파일을 처음부터 다시 읽고 받는 쪽의 위치로 거른다 |
| 읽기 시작 전에 열린 트랜잭션 | 파일 안에 든 부분만 나온다 |
| RAC, ASM | 없다 |
| LOB(CLOB, BLOB), LONG, 사용자 정의 타입, XMLTYPE | 그 컬럼의 값을 빼고 내보낸다 |
| 압축 테이블, direct-path 로 들어간 데이터(CTAS, `INSERT /*+ APPEND */`) | 내보내지 않는다 |
| 인덱스 구성 테이블, 임시 테이블, 중첩 테이블 | 대상에서 뺀다 |
| 기본값과 함께 추가한 컬럼 | 추가 전에 있던 행에서는 그 컬럼이 NULL 로 나온다 |
| 지역 이름으로 저장된 시간대 (`Asia/Seoul` 등) | 시각은 맞고 시간대는 `+00:00` 으로 나온다 |
| DDL 전에 시작해 DDL 뒤에 커밋한 트랜잭션 | DDL 뒤의 구조로 풀린다 |
| 1582년 이전 날짜 중 지금 달력에 없는 날짜 | 그 값을 빼고 내보낸다 |
| 테이블 단위 필터, 관리용 API, 인증 | 없다 |
| 최소 보충 로깅이 꺼진 DB | 확인하지 않았다. 여러 조각으로 기록된 행을 묶지 못한다 |
| Oracle 19c 외의 버전, 빅 엔디안 플랫폼 | 확인하지 않았다 |

성능은 재지 않았다.

## 소스 구성

| 패키지 | 내용 |
|---|---|
| `io.redotap.reader` | redo 파일과 블록 읽기 |
| `io.redotap.parser` | 레코드, 변경 벡터, 행 조각 해석 |
| `io.redotap.txn` | 트랜잭션 조립 |
| `io.redotap.dict` | 사전 읽기와 테이블 구조표 |
| `io.redotap.output` | 행 조립, 값 풀기, 사전 변경 따라가기, 메시지 만들기 |
| `io.redotap.stream` | 스트림 서버, 프로토콜, 체크포인트 |
| `io.redotap.cli` | 진단 명령 |
