# redotap

Oracle redo 로그를 직접 읽어 변경 데이터를 Debezium 으로 내보내는 CDC 엔진이다. Java 로 구현한다.

Debezium Oracle 커넥터의 OpenLogReplicator 어댑터(`database.connection.adapter=olr`)가 쓰는 네트워크 프로토콜로 말한다. Debezium 은 수정하지 않는다.

**상태: 개발 중.** 온라인 redo 로그를 실시간으로 따라가며 Debezium 클라이언트에 보낸다. 로그 스위치를 넘어 다음 로그로 이어 읽는다. ASM 에 있는 로그를 읽는다. RAC 는 스레드들을 합쳐 읽고, 내려간 인스턴스와 조용한 인스턴스를 넘어간다. 아래 "되는 것과 안 되는 것"을 먼저 본다.

## 요구 사항

| 항목 | 값 |
|---|---|
| 실행 | JDK 21 을 권한다 (17 이상이면 돈다). 실제 redo 검증은 Temurin 21.0.13 에서 한다. 2026-12-24 전까지의 검증은 Temurin 17.0.21 에서 했다. 그 밖의 라이브러리는 필요 없다 (Oracle JDBC 는 jar 안에 들어 있다) |
| 빌드 | JDK 17 이상 (jar 는 Java 17 대상으로 만든다. 17 과 21 어느 쪽에서도 돈다), 인터넷 접속 (Maven 이 의존성을 받는다). Maven 은 `mvnw` 가 받는다 |
| 실행 위치 | Oracle 서버 위. 파일 시스템의 redo 는 파일로 직접 열고, ASM 의 redo 는 같은 서버의 ASM 인스턴스에 접속해 읽는다 |
| OS 계정 | redo 파일을 읽을 수 있는 계정 (보통 `oracle`). root 권한은 필요 없다. redo 가 전부 ASM 에 있으면 파일 권한은 필요 없다 |
| Oracle | 19c (19.20, 단일 인스턴스, 리틀 엔디안) 에서만 확인했다. redo 가 놓인 곳은 파일 시스템과 ASM (Grid 19.3, Oracle Restart) 둘 다 확인했다 |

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
  jdk/            JDK 21 을 푼 것. JAVA_HOME 이나 PATH 에 JDK 17 이상이 있으면 없어도 된다
  work/           로그, pid 파일, 체크포인트 파일 (스크립트가 만든다)
```

## DB 쪽 준비

### 보충 로깅

DB 의 최소 보충 로깅이 켜져 있어야 한다. 꺼져 있으면 서버가 기동하지 않는다. 한 행이 여러 조각으로 기록될 때 조각을 묶는 기준이 보충 로그에 있다.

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
GRANT SELECT ON SYS.V_$LOG TO <계정>;
GRANT SELECT ON SYS.V_$LOGFILE TO <계정>;
GRANT SELECT ON SYS.V_$ARCHIVED_LOG TO <계정>;
GRANT SELECT ON SYS.V_$TRANSACTION TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.USER$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.OBJ$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TAB$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.COL$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABPART$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABCOMPART$ TO <계정>;
GRANT SELECT, FLASHBACK ON SYS.TABSUBPART$ TO <계정>;
```

OpenLogReplicator 용으로 권한을 준 계정이면 사전 테이블 권한은 이미 있다. redotap 이 쓰는 것은 그 목록의 일부다 (`CCOL$`, `CDEF$`, `ECOL$`, `LOB$`, `DEFERRED_STG$`, `TS$`, XDB 테이블은 지금 읽지 않는다). `V$` 뷰 넷은 `SELECT_CATALOG_ROLE` 로도 된다. `V$LOG`, `V$LOGFILE`, `V$ARCHIVED_LOG` 는 읽을 로그 파일의 위치를 찾는 데 쓴다.

대상 테이블 자체에 대한 SELECT 권한은 redotap 에는 필요 없다 (Debezium 의 스냅샷에는 필요하다).

### redo 가 ASM 에 있을 때

온라인 로그나 아카이브 로그의 이름이 `+` 로 시작하면 (`V$LOGFILE.MEMBER`, `V$ARCHIVED_LOG.NAME`) 그 로그는 ASM 인스턴스를 거쳐 읽는다. DB 계정으로는 읽을 수 없고 ASM 쪽 계정이 따로 있어야 한다.

- ASM 인스턴스에서 전용 계정을 만들고 SYSDBA 를 준다. ASM 의 비밀번호 파일에 등록된다.

```sql
-- Grid 환경에서 sqlplus / as sysasm
CREATE USER redotap IDENTIFIED BY "비밀번호";
GRANT SYSDBA TO redotap;
```

- 설정에 `asm.url`, `asm.user`, `asm.password` 를 적는다. 서비스 이름은 `+ASM` 이다 (`lsnrctl status` 로 확인한다).
- 온라인 로그가 ASM 에 있는데 이 설정이 없으면 기동하지 않는다 (`online logs are in ASM and asm.url is not set`).
- 읽기만 한다. 부르는 것은 `DBMS_DISKGROUP` 의 `GETFILEATTR`, `OPEN`(읽기), `READ`, `CLOSE` 넷이다.
- 읽기 호출 하나는 63블록까지다. 읽을 것이 많이 남았으면 호출 4개를 한 번에 보낸다.
- redo 를 읽는 스레드마다 ASM 접속을 하나 쓴다. 그룹이 없으면 하나, 그룹이 있으면 따라잡는 동안 그룹마다 하나가 더 생긴다.
- 로그 그룹에 멤버가 여럿이면 `V$LOGFILE` 이 주는 이름 순서로 첫 멤버를 읽고, 열 수 없으면 다음 멤버를 읽는다.

## 설정

`redotap.conf` 는 `키=값` 줄로 된 파일이다. 모르는 키가 있으면 기동하지 않는다.

| 키 | 내용 |
|---|---|
| `port` | Debezium 이 접속하는 포트 |
| `db.url` | JDBC URL. 예: `jdbc:oracle:thin:@//localhost:1521/o19c` |
| `db.user` | DB 계정 |
| `db.password` | DB 비밀번호. 비우면 환경 변수 `REDOTAP_DB_PASSWORD` 에서 받는다. 환경 변수가 있으면 그쪽이 우선이다 |
| `asm.url` | ASM 인스턴스의 JDBC 주소. 예 `jdbc:oracle:thin:@//localhost:1521/+ASM`. redo 가 ASM 에 있을 때만 적는다 |
| `asm.user` | ASM 의 비밀번호 파일에 등록하고 SYSDBA 를 준 계정 |
| `asm.password` | ASM 계정의 비밀번호. 비우면 환경 변수 `REDOTAP_ASM_PASSWORD` 에서 받는다. 환경 변수가 있으면 그쪽이 우선이다 |
| `owners` | 내보낼 테이블의 소유자. 여럿이면 쉼표로 나눈다. `tables` 가 없으면 그 소유자의 테이블 전부가 대상이다. `tables` 가 있으면 생략해도 된다 |
| `tables` | 내보낼 테이블. `소유자.테이블` 을 쉼표로 나눠 적는다 (이름은 사전에 저장된 대로, 보통 대문자). 있으면 이 테이블들만 보내고, 나머지 테이블의 변경은 redo 에서 읽을 때 버려 메모리에도 디스크에도 두지 않는다. 커넥터의 `table.include.list` 와 같은 목록을 적는다. 목록의 테이블이 사전에 없으면 로그에 알리고 계속한다 (나중에 만들어지면 그때부터 보낸다). 이름으로 고르므로 테이블 이름을 바꾸면 대상에서 빠진다 |
| `group.<이름>` | 테이블을 묶어 커넥터 여러 개로 나눠 받을 때 쓴다. 묶음(그룹)마다 한 줄씩 `group.orders=APP.ORDERS,APP.ORDER_ITEMS` 처럼 적는다. 이름은 영문자, 숫자, `_`, `-`. 그 그룹을 받을 커넥터의 `openlogreplicator.source` 에 이 이름을 적는다. 테이블은 하나하나 적고, 한 테이블은 한 그룹에만 들 수 있다 (두 그룹에 있으면 기동하지 않는다). `tables` 와 같이 쓸 수 없다. 아래 "그룹으로 나눠 받기" 참고 |
| `groups.max` | 둘 수 있는 그룹 수 (60 이하). 그룹이 있으면 꼭 적는다. 그룹 줄이 이보다 많으면 기동하지 않는다. 그룹마다 스레드 하나가 CPU 를 쓰므로 DB 서버에서 redotap 에 내줄 코어 수에 맞춘다. 서버의 프로세서 수보다 크면 로그에 알린다 |
| `heartbeat.table` | 모든 그룹에 같이 보내는 테이블 하나 (`소유자.테이블`). 커넥터의 하트비트 테이블을 적는다. 그룹이 있을 때만 쓰고, 그룹 줄에는 이 테이블을 적지 않는다 |
| `queue.max` | 그룹이 있을 때만 쓴다. 커넥터가 느려 그 그룹이 아직 보내지 못한 것을 redotap 이 들고 기다려 주는 크기 (메모리에 있는 것과 디스크로 내린 것의 합, 그룹마다). 없으면 4G. 넘으면 들고 있던 것을 버리고 그 그룹만 redo 를 따로 다시 읽어 보낸다. 빠지는 것은 없다. 디스크가 차는 것을 막는 값이라 평소에 맞출 필요는 없다 |
| `poll.interval.ms` | 로그 끝까지 읽은 뒤 새 redo 를 다시 확인하기까지 쉬는 시간(ms). 없으면 50. 줄이면 지연이 줄고 한가할 때의 파일 읽기가 잦아진다. 1 ~ 60000 |
| `memory.max` | 힙 메모리의 상한. `512M`, `512MB`, `2G`, `2GB` 처럼 적는다 (단위가 없으면 MB, 대소문자 무관). 없으면 512M. `./redotap` 이 이 값을 JVM 의 `-Xmx` 로 넘겨 띄운다. 프로세스 전체는 힙 밖의 약 100MB 를 더 쓴다. 128M 이상 |
| `memory.swap` | 커밋 전 트랜잭션들이 메모리에서 차지하는 크기가 이 값을 넘으면, 가장 큰 트랜잭션부터 디스크로 내린다. 적는 모양은 `memory.max` 와 같다. 없으면 힙 상한의 절반. 16M 이상, `memory.max` 이하 |
| `swap.path` | 내린 트랜잭션을 두는 디렉토리. 없으면 `work/swap`. 임시 파일이라 트랜잭션이 끝나면 지우고, 읽기를 다시 시작할 때 남은 것도 전부 지운다. 동시에 열려 있는 큰 트랜잭션들의 크기만큼 공간이 필요하다 |
| `checkpoint.file` | 받는 쪽이 확인한 마지막 위치와 다시 읽기 시작할 자리를 적는 파일. 그 자리의 사전은 옆에 `<이 파일>.dict-<SCN>` 으로 둔다. 그룹이 있으면 그룹마다 `<이 파일>-<그룹 이름>` 을 따로 두고, 같이 읽는 쪽이 다시 시작할 자리를 `<이 파일>.shared` 에 둔다 |
| `checkpoint.store` | 위 상태를 두는 곳. `file` 은 파일, `table` 은 읽는 DB 의 테이블, `auto`(기본)는 DB 가 RAC 면(`cluster_database` 가 TRUE) 테이블이고 아니면 파일이다. 테이블에 두면 다른 노드에서 띄워도 같은 자리에서 이어 읽는다 |
| `checkpoint.table` | 상태를 테이블에 둘 때의 테이블 이름. 기본 `REDOTAP_CHECKPOINT`(접속 계정의 테이블). `checkpoint-table.sql` 로 미리 만든다. 행은 `checkpoint.file` 의 파일 이름으로 나뉜다. 이 테이블의 변경은 내보내지 않는다 |
| `advertise.host` | 상태를 테이블에 둘 때, 받는 쪽(커넥터)이 이 서버에 붙을 호스트. 잠금을 잡으면 `<이름>.epoch` 행의 `START_THREADS` 에 `호스트:port` 를, `START_SEQUENCE` 에 잠금을 잡은 번호를 적는다. 그 행을 읽으면 지금 일하는 쪽의 주소를 안다. 안 적으면 서버의 호스트 이름 |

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

- 받는 쪽이 처음 접속해 보낸 SCN 이 든 로그부터 읽는다. 쓰이고 있는 로그의 끝에 닿으면 0.5초마다 새로 쓰인 부분을 이어 읽고, 로그 스위치가 나면 다음 시퀀스의 로그로 넘어간다. 읽을 파일은 `V$LOG`, `V$LOGFILE`, `V$ARCHIVED_LOG` 에서 찾는다 (온라인 로그가 먼저, 재사용됐으면 아카이브 로그).
- 받는 쪽이 접속해 있지 않으면 읽지 않는다. 다시 접속하면 체크포인트의 시작 시퀀스부터 다시 읽고, 받는 쪽이 보낸 위치 앞의 트랜잭션은 걸러 낸다.
- 접속은 하나만 둔다 (그룹이 있으면 그룹마다 하나). 접속이 있는데 새 접속이 오면 새 접속을 받고 앞의 접속을 끊는다. 로그에 `new client ... replaces ...` 로 남는다.
- 정지할 때 따로 정리할 것은 없다.
- 다시 읽기 시작할 자리(로그 시퀀스와 그 시점의 사전)는 받는 쪽이 위치를 확인할 때마다 앞으로 간다. 그때 열려 있던 트랜잭션 중 가장 먼저 시작한 것이 든 로그까지만 간다. 그 시퀀스 이후의 로그 파일(온라인이든 아카이브든)이 남아 있어야 다시 시작할 수 있다.
- 맨 처음 시작할 때는 요청받은 위치가 든 로그부터 읽는다. 그보다 먼저 시작해 아직 열려 있는 트랜잭션이 있으면 그것이 시작한 로그부터 읽는다.
- 사전은 맨 처음 시작할 때 한 번만 DB 에서 읽는다 (읽기 시작하는 로그의 첫 SCN 시점, 플래시백 질의). 그 뒤로는 체크포인트에 저장한 사전에서 시작해 redo 의 변경을 따라간다.
- 다시 읽기 시작할 자리보다 앞선 위치를 받는 쪽이 요청하면 보내지 않고 로그에 `streaming stopped: ... is before the restart point ...` 를 남긴다.
- 처음부터 다시 받으려면 서버를 내리고 체크포인트 파일을 지운다. 그 뒤 첫 접속이 보낸 SCN 에서 새로 시작한다.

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
| `openlogreplicator.source` | 설정의 소스 이름과 같아야 함 | 그룹이 없으면 확인하지 않는다. 그룹이 있으면 그룹 이름이어야 한다 |
| 체크포인트 메시지(`chkpt`) | 보낸다 | **아직 보내지 않는다** |
| DDL 메시지(`ddl`) | 설정에 따라 보낸다 | 대상 소유자의 객체에 대한 DDL 문장을 전부 보낸다 (인덱스, 권한 부여 포함. 받는 쪽이 테이블 DDL 만 골라 쓴다) |
| 인증 | 없음 | 없음 (계획에 있다) |

재접속 규칙: 받는 쪽이 보낸 위치가 어떤 트랜잭션의 가운데면, 그 트랜잭션을 `begin` 부터 같은 번호로 다시 보낸다. 그보다 앞선 트랜잭션은 보내지 않는다.

### 진단 명령

redo 파일 하나를 읽어 표준 출력으로 낸다. 서버 없이 동작을 확인할 때 쓴다. 이 명령들은 설정 파일을 읽지 않고, DB 비밀번호를 환경 변수 `REDOTAP_DB_PASSWORD` 로만 받는다. 이름이 `+` 로 시작하는 redo 는 ASM 에서 읽으며, 접속은 환경 변수 `REDOTAP_ASM_URL`, `REDOTAP_ASM_USER`, `REDOTAP_ASM_PASSWORD` 로 받는다.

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

`events` 는 파일을 쉼표로 이어 여러 개 받는다 (`a.arc,b.arc`). RAC 처럼 redo 스레드가 여럿인 DB 의 파일을 주면 스레드마다 시퀀스 순으로 이어 읽고, 레코드를 SCN 순서(같으면 스레드 번호 순)로 합쳐 메시지를 만든다. 파일 시스템의 파일만 받는다. 서버(`./redotap`)도 같은 순서로 합친다.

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

DDL 은 이렇게 나간다. 그 DDL 이 든 트랜잭션의 `begin` 과 `commit` 사이에 온다.

```json
{"scn":10365632,"tm":1798011963000000000,"xid":"0x0048.005.00000187","db":"O19C",
 "c_scn":10365632,"c_idx":2,
 "payload":[{"op":"ddl","schema":{"owner":"DBZTEST","table":"RT_TXN_TEST","obj":75116},
             "num":1,"sql":"create table rt_txn_test (id number primary key, v varchar2(200), n number)"}]}
```

### 그룹으로 나눠 받기

커넥터 하나가 처리하는 양에는 한계가 있다. 테이블을 그룹으로 나누고 그룹마다 커넥터를 하나씩 붙이면 커넥터 수만큼 나눠 받는다. 그룹 줄이 없으면 지금까지처럼 커넥터 하나에 전부 보낸다.

```properties
groups.max=2
group.orders=APP.ORDERS,APP.ORDER_ITEMS
group.pay=APP.PAYMENTS
heartbeat.table=CDC.HEARTBEAT
```

- 커넥터는 포트 하나에 붙고 `openlogreplicator.source` 로 그룹을 고른다. 그룹이 아닌 이름으로 붙으면 거부하고 로그에 `request INFO database=... rejected: groups are ...` 를 남긴다.
- 그룹이 받는 것은 그 그룹의 테이블만 `tables` 에 적은 redotap 하나가 보내는 것과 같다. 한 트랜잭션이 여러 그룹의 테이블을 바꾸면 그룹마다 자기 테이블의 변경만 받는다 (`begin`, `commit` 도 그룹마다. 트랜잭션 번호와 커밋 SCN 은 같고 `c_idx` 는 그룹마다 따로 센다). 자기 테이블의 변경이 없는 그룹에는 그 트랜잭션을 보내지 않는다.
- 어느 그룹에도 없는 테이블은 보내지 않는다. DDL 은 그 테이블이 든 그룹으로만 간다.
- 확인받은 위치와 다시 읽기 시작할 자리는 그룹마다 따로다. 한 그룹의 커넥터가 내려가 있어도 다른 그룹은 그대로 받는다.
- redo 는 스레드 하나(`redotap-reader`)가 한 번만 읽고, 커밋된 트랜잭션을 그룹마다의 대기열에 넣는다. 행과 메시지를 만들어 보내는 것은 그룹마다의 스레드(`redotap-sender-<그룹 이름>`)다. 이 읽기는 커넥터가 없어도 기동할 때부터 돈다.
- 커넥터가 붙으면 그 그룹은 먼저 자기 위치부터 redo 를 따로 읽어 따라잡고 (로그에 `caught up at sequence ...`), 그 뒤는 대기열에서 받는다. 따라잡는 동안만 redo 를 한 줄기 더 읽는다.
- 커넥터가 끊긴 그룹의 몫은 대기열에 쌓지 않는다. 다시 붙으면 위와 같이 따라잡는다.
- 커넥터가 느려 대기열이 `queue.max` 를 넘으면 그 그룹의 대기열을 비우고 (로그에 `... MB waiting to be sent, the group reads on its own from here`), 그 그룹은 마지막으로 보낸 위치부터 따로 읽어 따라잡은 뒤 대기열로 돌아온다. 다른 그룹은 영향이 없다.
- 큰 트랜잭션은 다시 읽지 않고 모아 둔 그대로(디스크로 내렸으면 그 파일째로) 그룹에 넘긴다. 파일은 받는 그룹들이 다 보낸 뒤 지운다.
- 그룹보다 먼저 시작해 아직 열려 있는 오래된 트랜잭션이 있으면, 그것이 끝날 때까지 그 그룹은 대기열로 넘어가지 않고 따로 읽는다 (빠지는 것은 없고 그동안 읽기가 한 줄기 는다).
- 디스크로 내리는 기준(`memory.swap`)의 절반은 같이 읽는 쪽이 쓰고 (열린 트랜잭션과 대기열의 것을 합쳐 센다), 나머지 절반은 따라잡는 그룹들이 나눠 쓴다. 내린 파일은 `swap.path` 와 그 아래 그룹 이름의 디렉토리에 둔다.
- 같이 읽는 쪽이 오류로 멈추면 5초 뒤 다시 시작하고, 그동안 그룹들은 따로 읽어 계속 보낸다 (로그에 `shared reader: stopped, ...`).
- 그룹을 바꾸려면 설정 파일을 고치고 다시 띄운다. 테이블을 다른 그룹으로 옮기는 절차는 아직 확인하지 않았다.
- Kafka 쪽에서 그룹이 보이지 않게 하려면 커넥터들의 `topic.prefix` 를 같게 두고, 둘째 커넥터부터 `custom.metric.tags` 를 서로 다르게 준다. 커넥터 이름, 오프셋 저장 위치, 스키마 이력 저장 위치는 커넥터마다 달라야 한다. 커넥터의 `table.include.list` 에는 그 그룹의 테이블과 하트비트 테이블을 적는다.

## 되는 것과 안 되는 것

실제 redo 로 확인한 것:

- 붙어 있는 동안 로그 스위치를 넘어 이어 받기, 확인한 위치에서 이어받기, 여러 로그를 처음부터 따라잡기
- 아카이브 로그 읽기: 다시 띄웠을 때 온라인에서 밀려나 아카이브에만 남은 로그부터 이어 읽기
- INSERT, UPDATE, DELETE, 다건 INSERT, 부분 롤백(SAVEPOINT), 전체 롤백
- 한 블록에 안 들어가는 행, 행 이주, 파티션 테이블, 사용 안 함으로 표시한 컬럼이 있는 테이블
- 위 표의 타입, DB 문자셋 KO16MSWIN949, 국가 문자셋 AL16UTF16
- DDL 뒤에도 계속 풀기: 컬럼 추가·삭제·이름 변경·길이 변경, 테이블 생성·삭제·이름 변경·비우기, 파티션 추가·삭제·비우기
- DDL 문장을 `ddl` 메시지로 내보내기 (문장은 실행한 그대로, 소유자와 객체 이름·번호가 붙는다. redo 에 여러 조각으로 나뉘어 기록되는 긴 문장은 이어 붙여 하나로 보낸다)
- 힙보다 큰 트랜잭션: 커밋 전 트랜잭션들이 메모리에서 기준(`memory.swap`)을 넘으면 큰 것부터 디스크(`swap.path`)로 내리고, 커밋되면 파일에서 읽어 보낸다. 힙 128MB 로 약 320MB 짜리 트랜잭션(100만 행)을 처리하는 것까지 확인했다

아직 안 되는 것:

| 항목 | 지금의 동작 |
|---|---|
| 재기동·재접속 | 보내던 접속은 redotap 이 멈추거나 죽을 때 리셋으로 끊긴다. Debezium 은 이것을 다시 시도할 오류로 보고 태스크를 다시 시작해 붙는다 (기다리는 시간은 커넥터의 `retriable.restart.connector.wait.ms`, 기본 10초). redotap 이 있는 서버가 통째로 죽으면 커넥터는 끊긴 것을 알지 못한다. 체크포인트의 자리부터 로그를 다시 읽는다. 받는 쪽이 오래 확인하지 않았으면 따라잡는 데 그만큼 걸린다. 대상 테이블에 변경이 없으면 확인도 없어서 그 자리가 앞으로 가지 않는다 (체크포인트 메시지가 들어가면 풀린다) |
| 맨 처음을 오래된 위치에서 시작 | 사전을 그 로그의 첫 SCN 시점으로 읽는다 (플래시백 질의). undo 가 남아 있지 않으면 ORA-01555 로 시작하지 못한다. 한 번 시작한 뒤의 재기동은 저장한 사전을 쓰므로 해당 없다 |
| 맨 처음 시작할 때 이미 열려 있던 트랜잭션 | 그때 열려 있는 가장 오래된 트랜잭션이 시작한 로그부터 읽어 통째로 잡는다. 그 로그가 지워졌거나 그 시점의 사전을 읽지 못하면 요청한 위치의 로그부터 읽고, 그보다 앞선 로그에서 시작한 트랜잭션은 통째로 빠진다 (로그에 `transactions that began before it are not captured` 로 적는다). 요청한 위치와 접속한 시점 사이에 끝난 트랜잭션 중 앞선 로그에서 시작한 것도 빠진다 |
| RAC | redo 스레드가 여럿이면 스레드마다 따로 읽어 SCN 순서로 합친다. `db.url` 은 SCAN 주소로 적는다. 그래야 redotap 이 있는 노드의 인스턴스가 내려가도 남은 인스턴스로 조회하며 그 자리에서 계속 읽는다. `asm.url` 은 redotap 이 있는 노드의 이름으로 적는다 (노드의 리스너는 localhost 에서 듣지 않는다). 인스턴스가 내려가면 DB 가 그 스레드를 닫힘으로 보여 줄 때부터 0.5초마다 확인해 가며 나머지 스레드를 계속 읽고(`redo thread N is closed`), 다시 올라오면 새 로그부터 이어 읽는다(`redo thread N is open again`). 열려 있는 인스턴스가 2초 넘게 기록을 남기지 않으면(갓 올라온 인스턴스가 약 1분 그렇다) 그 인스턴스에 현재 SCN 을 물어, 답을 받고 3초 뒤에도 새 기록이 없을 때 그 SCN 까지 나머지 스레드를 내보낸다(`redo thread N is open and writes nothing`, `redo thread N writes again`). 그동안의 지연은 약 3~5초다. 한 스레드를 10초 넘게 기다리게 되면 `waiting for redo thread N` 을 로그에 적는다. 스레드가 여럿인 DB 에서는 로그를 찾는 조회가 스레드마다 DB 접속 하나를 잡아 둔다(인스턴스가 내려가는 동안에는 새 접속이 수십 초 걸린다). 다시 시작할 상태는 테이블에 둔다(`checkpoint.store`). 테이블이 없으면 서버가 뜨지 않으니 `checkpoint-table.sql` 을 `db.user` 계정으로 먼저 돌린다. 상태를 테이블에 두면 같은 설정(`asm.url` 만 그 노드로)의 redotap 을 노드마다 띄워 둘 수 있다. 테이블의 잠금 행을 잡은 쪽만 일하고(`holding the lock`), 나머지는 포트를 열지 않고 3초마다 확인하며 기다린다(`waiting as standby`). 일하던 쪽이 죽으면 기다리던 쪽이 잠금을 잡아(`took the lock`) 테이블의 자리부터 이어 읽는다. 잠금을 잡을 때마다 번호(epoch)를 올리고 상태는 그 번호를 가진 쪽만 고칠 수 있어, 밀려난 쪽이 뒤늦게 덮어쓰지 못한다. 잠금을 잃고 20초 안에 다시 잡지 못한 쪽은 스스로 끝난다. 잠금을 잡은 쪽은 자기 주소(`advertise.host` 와 `port`)를 `<이름>.epoch` 행에 적는다. 커넥터의 `openlogreplicator.host` 는 주소 하나라 스스로 옮겨 가지 못하므로, 그 행을 읽어 커넥터 설정을 고치는 일은 밖에서 해야 한다. 아직 없는 것: 테이블 그룹과 같이 쓰기(기동을 거부한다) |
| ASM | 온라인 로그와 아카이브 로그가 ASM 에 있어도 읽는다. 파일 시스템의 로그와 섞여 있어도 된다 (이름이 `+` 로 시작하는 것만 ASM 에서 읽는다) |
| LOB(CLOB, BLOB), LONG, 사용자 정의 타입, XMLTYPE | 그 컬럼의 값을 빼고 내보낸다 |
| 압축 테이블, direct-path 로 들어간 데이터(CTAS, `INSERT /*+ APPEND */`) | 내보내지 않는다 |
| 인덱스 구성 테이블, 임시 테이블, 중첩 테이블 | 대상에서 뺀다 |
| 기본값과 함께 추가한 컬럼 | 추가 전에 있던 행에서는 그 컬럼이 NULL 로 나온다 |
| 지역 이름으로 저장된 시간대 (`Asia/Seoul` 등) | 이름으로 나간다 (`"...,Asia/Seoul"`). 오프셋은 받는 쪽의 시간대 자료로 정해지므로, Oracle 과 받는 쪽 JDK 의 시간대 자료가 다른 지역·시기에는 오프셋이 다를 수 있다 (19c 의 595개 이름 중 2000년 기준으로 `Asia/Choibalsan`, `Antarctica/Vostok` 둘이 달랐다). 표에 없는 지역 번호는 `+00:00` 으로 나온다 |
| DDL 전에 시작해 DDL 뒤에 커밋한 트랜잭션 | DDL 뒤의 구조로 풀린다 |
| DDL 과 행 변경이 한 트랜잭션에 섞인 경우 | DDL 을 먼저, 행 변경을 뒤에 보낸다 (실행 순서와 다를 수 있다) |
| 1582년 이전 날짜 중 지금 달력에 없는 날짜 | 그 값을 빼고 내보낸다 |
| 관리용 API, 인증 | 없다 |
| 최소 보충 로깅이 꺼진 DB | 서버가 기동하지 않는다 |
| Oracle 19c 외의 버전, 빅 엔디안 플랫폼 | 확인하지 않았다 |

밀린 로그를 따라잡을 때는 스레드 하나(`redotap-readahead`)가 블록을 최대 4MB 앞서 읽어 둔다. 파일과 ASM 모두 그렇고, 변경이 조금씩 들어오는 평소에는 생기지 않는다.

성능 (2026-12-24, Oracle 4코어 8GB, Debezium 커넥터 하나, 30컬럼 테이블, JSON, 조건마다 1회 측정): 초당 약 1,800건이 계속 들어올 때 (무압축) Kafka 까지의 지연 중앙값 0.79초, p99 1.44초. 쌓인 100만 건을 읽는 속도는 (lz4 압축) 초당 약 35,000건이고 이때 한계는 Debezium 의 변환 스레드였다.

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
