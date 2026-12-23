package io.redotap.dict;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 사전을 바이트로 바꾸고 되돌린다. 행 종류마다 필드의 이름과 타입을 같이 적어서,
 * 행의 모양이 다른 버전이 쓴 것을 읽으면 틀린 값으로 풀지 않고 실패한다.
 */
public final class DictionaryCodec {

    private static final String MAGIC = "redotap-dictionary-1";

    private record Kind<T extends Record>(Class<T> type, Function<SysDictionary, Collection<T>> rows,
            BiConsumer<SysDictionary, T> put) {
    }

    private static final List<Kind<?>> KINDS = List.of(
            new Kind<>(SysUser.class, SysDictionary::users, SysDictionary::put),
            new Kind<>(SysObj.class, SysDictionary::objs, SysDictionary::put),
            new Kind<>(SysTab.class, SysDictionary::tabs, SysDictionary::put),
            new Kind<>(SysCol.class, SysDictionary::cols, SysDictionary::put),
            new Kind<>(SysTabPart.class, SysDictionary::tabParts, SysDictionary::put),
            new Kind<>(SysTabComPart.class, SysDictionary::tabComParts, SysDictionary::put),
            new Kind<>(SysTabSubPart.class, SysDictionary::tabSubParts, SysDictionary::put));

    private DictionaryCodec() {
    }

    /** scn 은 이 바이트가 나타내는 시점으로 적는다. 사전이 처음 읽힌 시점과 다를 수 있다. */
    public static byte[] encode(SysDictionary dict, long scn) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(MAGIC);
            out.writeLong(scn);
            for (Kind<?> kind : KINDS) {
                write(out, kind, dict);
            }
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("cannot encode the dictionary", e);
        }
        return bytes.toByteArray();
    }

    public static SysDictionary decode(byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (!in.readUTF().equals(MAGIC)) {
                throw new IOException("not a saved dictionary");
            }
            SysDictionary dict = new SysDictionary(in.readLong());
            for (Kind<?> kind : KINDS) {
                read(in, kind, dict);
            }
            if (in.read() != -1) {
                throw new IOException("saved dictionary has trailing bytes");
            }
            return dict;
        } catch (ReflectiveOperationException e) {
            throw new IOException("cannot decode the saved dictionary", e);
        }
    }

    private static String shape(Class<? extends Record> type) {
        StringBuilder text = new StringBuilder(type.getSimpleName());
        for (RecordComponent c : type.getRecordComponents()) {
            text.append(' ').append(c.getName()).append(':').append(c.getType().getSimpleName());
        }
        return text.toString();
    }

    private static <T extends Record> void write(DataOutputStream out, Kind<T> kind, SysDictionary dict)
            throws IOException, ReflectiveOperationException {
        RecordComponent[] components = kind.type().getRecordComponents();
        Collection<T> rows = kind.rows().apply(dict);
        out.writeUTF(shape(kind.type()));
        out.writeInt(rows.size());
        for (T row : rows) {
            for (RecordComponent c : components) {
                Object value = c.getAccessor().invoke(row);
                Class<?> type = c.getType();
                if (type == long.class) {
                    out.writeLong((Long) value);
                } else if (type == int.class) {
                    out.writeInt((Integer) value);
                } else if (type == boolean.class) {
                    out.writeBoolean((Boolean) value);
                } else if (type == String.class) {
                    out.writeBoolean(value != null);
                    if (value != null) {
                        out.writeUTF((String) value);
                    }
                } else {
                    throw new IllegalStateException("unsupported field type in " + shape(kind.type()));
                }
            }
        }
    }

    private static <T extends Record> void read(DataInputStream in, Kind<T> kind, SysDictionary dict)
            throws IOException, ReflectiveOperationException {
        String shape = in.readUTF();
        if (!shape.equals(shape(kind.type()))) {
            throw new IOException("saved dictionary was written by a different version: " + shape);
        }
        RecordComponent[] components = kind.type().getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
        }
        var constructor = kind.type().getDeclaredConstructor(types);
        int count = in.readInt();
        for (int n = 0; n < count; n++) {
            Object[] values = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                if (types[i] == long.class) {
                    values[i] = in.readLong();
                } else if (types[i] == int.class) {
                    values[i] = in.readInt();
                } else if (types[i] == boolean.class) {
                    values[i] = in.readBoolean();
                } else {
                    values[i] = in.readBoolean() ? in.readUTF() : null;
                }
            }
            try {
                kind.put().accept(dict, constructor.newInstance(values));
            } catch (InvocationTargetException e) {
                throw new IOException("saved dictionary holds an invalid row", e.getCause());
            }
        }
    }
}
