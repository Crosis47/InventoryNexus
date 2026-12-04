package org.mvplugins.multiverse.inventories.profile;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

record MariaDbQueries(Connection connection, int timeoutSeconds) {

    int execute(String sql, Object... parameters) throws SQLException {
        try (var statement = prepare(sql, parameters)) {
            return statement.executeUpdate();
        }
    }

    void batch(String sql, Iterable<Object[]> rows) throws SQLException {
        try (var statement = prepare(sql, new Object[0])) {
            for (Object[] row : rows) {
                bind(statement, row);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    <T> List<T> read(String sql, Row<T> mapper, Object... parameters) throws SQLException {
        try (var statement = prepare(sql, parameters); var result = statement.executeQuery()) {
            var rows = new ArrayList<T>();
            while (result.next()) {
                rows.add(mapper.map(result));
            }
            return List.copyOf(rows);
        }
    }

    private PreparedStatement prepare(String sql, Object[] parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(timeoutSeconds);
            bind(statement, parameters);
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try {
                statement.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            statement.setObject(i + 1, parameters[i]);
        }
    }

    @FunctionalInterface
    interface Row<T> {
        T map(ResultSet result) throws SQLException;
    }
}
