package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.output.EventJson;
import io.redotap.output.MessageBuilder;
import io.redotap.output.MessageBuilder.Message;
import io.redotap.output.RowPipeline;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.Lwn;
import io.redotap.parser.LwnReader;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFile;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * redo 파일 하나를 처음부터 읽어 메시지를 만든다. 파일 끝에 닿으면 새로 쓰이기를 기다렸다가 이어 읽는다.
 * 부를 때마다 사전을 파일의 첫 SCN 시점으로 다시 읽고 파일을 처음부터 읽으므로, 다시 불러도 같은 위치가 나온다.
 */
public final class RedoFileSource implements MessageSource {

    private static final long POLL_MILLIS = 500;

    private final Path redoFile;
    private final String url;
    private final String user;
    private final String password;
    private final List<String> owners;

    public RedoFileSource(Path redoFile, String url, String user, String password, List<String> owners) {
        this.redoFile = redoFile;
        this.url = url;
        this.user = user;
        this.password = password;
        this.owners = owners;
    }

    /** redo 의 시각 원값을 epoch 나노초로 바꾼다. 원값은 DB 서버의 지역 시각이라 실행 환경의 시간대로 읽는다. */
    public static long timeNanos(long raw) {
        long t = raw;
        int second = (int) (t % 60);
        t /= 60;
        int minute = (int) (t % 60);
        t /= 60;
        int hour = (int) (t % 24);
        t /= 24;
        int day = (int) (t % 31) + 1;
        t /= 31;
        int month = (int) (t % 12) + 1;
        t /= 12;
        int year = (int) t + 1988;
        return LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.systemDefault()).toEpochSecond()
                * 1_000_000_000L;
    }

    @Override
    public void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException {
        try (RedoFile file = RedoFile.open(redoFile)) {
            SysDictionary dict;
            DictionaryLoader.DbCharsets charsets;
            try (Connection conn = DriverManager.getConnection(url, user, password)) {
                dict = DictionaryLoader.load(conn, file.header().firstScn(), owners);
                DictionaryLoader.loadSystemTables(conn, dict);
                charsets = DictionaryLoader.charsets(conn);
            }
            ValueDecoder decoder = new ValueDecoder(charsets.database(), charsets.national());
            RowPipeline rows = new RowPipeline(dict, decoder.databaseCharset(), owners);
            MessageBuilder builder = new MessageBuilder(new EventJson(file.header().dbName(), decoder));
            List<Transaction> committed = new ArrayList<>();
            TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(), tx -> {
                if (!tx.rolledBack()) {
                    committed.add(tx);
                }
            });
            long block = RedoFile.FIRST_DATA_BLOCK;
            while (true) {
                LwnReader reader = new LwnReader(file.cursor(block));
                for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                    long time = timeNanos(lwn.timestamp());
                    for (RedoRecord record : lwn.records()) {
                        assembler.add(record);
                        for (Transaction tx : committed) {
                            List<Message> messages = builder.build(tx, rows.process(tx), time);
                            if (messages.isEmpty() || from.skips(messages)) {
                                continue;
                            }
                            for (Message message : messages) {
                                sink.send(message);
                            }
                        }
                        committed.clear();
                    }
                }
                // 완성된 묶음까지만 처리했다. 다음에는 그 뒤부터 다시 읽는다.
                block = reader.nextLwnBlock();
                Thread.sleep(POLL_MILLIS);
            }
        }
    }
}
