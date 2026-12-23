package io.redotap.common;

/** redo 파일의 내용이 기대한 형식과 다를 때 던진다. */
public class RedoFormatException extends Exception {

    private static final long serialVersionUID = 1L;

    public RedoFormatException(String message) {
        super(message);
    }
}
