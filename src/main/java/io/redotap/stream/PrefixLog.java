package io.redotap.stream;

import java.io.PrintStream;

/** 줄마다 앞에 같은 말을 붙여 다른 로그에 적는다. 한 줄씩 적는 println 만 그렇게 한다. */
public final class PrefixLog extends PrintStream {

    private final String prefix;

    public PrefixLog(PrintStream target, String prefix) {
        super(target, true);
        this.prefix = prefix;
    }

    @Override
    public void println(String line) {
        super.println(prefix + line);
    }
}
