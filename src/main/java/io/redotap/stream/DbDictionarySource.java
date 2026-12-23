package io.redotap.stream;

import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.DictionaryLoader.DbCharsets;
import io.redotap.dict.SysDictionary;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

/** DB 에 접속해 사전을 읽는다. 부를 때마다 접속한다. */
public final class DbDictionarySource implements DictionarySource {

    private final String url;
    private final String user;
    private final String password;
    private final List<String> owners;

    public DbDictionarySource(String url, String user, String password, List<String> owners) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.owners = owners;
    }

    @Override
    public SysDictionary load(long scn) throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            SysDictionary dict = DictionaryLoader.load(conn, scn, owners);
            DictionaryLoader.loadSystemTables(conn, dict);
            return dict;
        }
    }

    @Override
    public DbCharsets charsets() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            return DictionaryLoader.charsets(conn);
        }
    }
}
