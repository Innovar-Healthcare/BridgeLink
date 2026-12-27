package com.mirth.connect.plugins.dynamiclookup.server.util;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.apache.commons.dbutils.DbUtils;

public class LookupDbUtil {
    private LookupDbUtil() {
    }

    public static boolean tableExists(Connection connection, String tableName) {
        ResultSet rs = null;
        try {
            DatabaseMetaData metaData = connection.getMetaData();
            String catalog = currentCatalog(connection);
            String schema = currentSchema(connection);

            // UPPER
            rs = metaData.getTables(catalog, schema, tableName.toUpperCase(), new String[] { "TABLE" });
            if (rs.next()) {
                return true;
            }

            DbUtils.closeQuietly(rs);

            // lower
            rs = metaData.getTables(catalog, schema, tableName.toLowerCase(), new String[] { "TABLE" });
            return rs.next();
        } catch (SQLException e) {
            throw new RuntimeException("Failed checking table existence", e);
        } finally {
            DbUtils.closeQuietly(rs);
        }
    }

    public static boolean columnExists(Connection connection, String tableName, String columnName) {
        if (!tableExists(connection, tableName)) {
            return false;
        }

        ResultSet rs = null;
        try {
            DatabaseMetaData metaData = connection.getMetaData();
            String catalog = currentCatalog(connection);
            String schema = currentSchema(connection);

            // UPPER
            rs = metaData.getColumns(catalog, schema, tableName.toUpperCase(), columnName.toUpperCase());
            if (rs.next()) {
                return true;
            }

            DbUtils.closeQuietly(rs);

            // lower
            rs = metaData.getColumns(catalog, schema, tableName.toLowerCase(), columnName.toLowerCase());
            return rs.next();
        } catch (SQLException e) {
            throw new RuntimeException("Failed checking column existence", e);
        } finally {
            DbUtils.closeQuietly(rs);
        }
    }

    /**
     * Scope JDBC metadata lookups to the connection's current database. Passing a null catalog makes
     * some drivers (e.g. MySQL Connector/J with the default {@code nullDatabaseMeansCurrent=false})
     * search every database the account can see, so a table or column that only exists in another
     * BridgeLink database on the same instance is reported as present here and a required migration
     * is skipped. Degrades to the previous behaviour if the driver cannot report the catalog.
     */
    private static String currentCatalog(Connection connection) {
        try {
            return connection.getCatalog();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String currentSchema(Connection connection) {
        try {
            return connection.getSchema();
        } catch (Throwable t) {
            return null;
        }
    }
}
