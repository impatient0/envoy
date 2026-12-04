package com.impatient0.envoy.state;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import org.jdbi.v3.core.argument.AbstractArgumentFactory;
import org.jdbi.v3.core.argument.Argument;
import org.jdbi.v3.core.config.ConfigRegistry;
import org.jdbi.v3.core.mapper.ColumnMapper;
import org.jdbi.v3.core.statement.StatementContext;

/**
 * Stores and reads {@link Instant} values as UTC ISO-8601 TEXT in SQLite.
 */
final class InstantSqliteSupport {

    private InstantSqliteSupport() {}

    static final class InstantArgumentFactory extends AbstractArgumentFactory<Instant> {

        InstantArgumentFactory() {
            super(Types.VARCHAR);
        }

        @Override
        protected Argument build(Instant value, ConfigRegistry config) {
            return (position, statement, ctx) -> statement.setString(position, value.toString());
        }
    }

    static final class InstantColumnMapper implements ColumnMapper<Instant> {

        @Override
        public Instant map(ResultSet rs, int columnNumber, StatementContext ctx) throws SQLException {
            String raw = rs.getString(columnNumber);
            return raw == null ? null : Instant.parse(raw);
        }
    }
}
