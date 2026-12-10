package io.github.q7nm.sencentra.storage;

import java.sql.SQLException;
import java.sql.Statement;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;

@Name("sencentra.SQLiteOperation")
@Label("SQLite storage operation")
@Category({ "Sencentra", "Storage" })
@Enabled(false)
@StackTrace(false)
@Threshold("0 ns")
public final class SQLiteOperationEvent extends Event {

    @Label("Operation")
    String operation;

    public static SQLiteOperationEvent start(String operation) {
        var event = new SQLiteOperationEvent();
        if (event.isEnabled()) {
            event.operation = operation;
            event.begin();
        }
        return event;
    }

    public static void beginImmediate(Statement statement) throws SQLException {
        var event = start("transaction.beginImmediate");
        try {
            statement.execute("BEGIN IMMEDIATE");
        } finally {
            event.commit();
        }
    }
}
