package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Test;

/**
 * Builds a new install's database from the shipped dbconf/derby/derby-database.sql, with the
 * PERSON table numbering its records from 7 instead of 1, the way a MySQL server with a changed
 * auto_increment_offset numbers them. The default admin's password must still land on the admin.
 *
 * The script is split and run statement by statement as Migrator.readStatements splits it on a
 * new install: at blank lines, with one trailing semicolon removed.
 *
 * This class only runs on JDK 21+ (embedded Derby 10.17 cannot load on JDK 17); see
 * server.derby.test.excludes in mirth-build.xml.
 */
public class AdminSeedDerbyTest {

    private static final int FIRST_PERSON_ID = 7;

    private static final Pattern PERSON_IDENTITY = Pattern.compile("(CREATE\\s+TABLE\\s+PERSON\\s*\\(\\s*ID\\s+INTEGER\\s+GENERATED\\s+ALWAYS\\s+AS\\s+IDENTITY\\s*\\(\\s*START\\s+WITH\\s+)1(\\s*\\))");

    private String dbName;

    @After
    public void dropDatabase() throws Exception {
        if (dbName != null) {
            try {
                DriverManager.getConnection(dbUrl() + ";drop=true");
            } catch (SQLException e) {
                // Derby reports a successful in-memory drop as SQLState 08006
                if (!"08006".equals(e.getSQLState())) {
                    throw e;
                }
            }
            dbName = null;
        }
    }

    @Test
    public void adminPasswordLandsOnTheAdminWhenTheAdminIsNotRecordOne() throws Exception {
        String script = FileUtils.readFileToString(new File("dbconf/derby/derby-database.sql"), StandardCharsets.UTF_8);
        Matcher identity = PERSON_IDENTITY.matcher(script);
        assertTrue("derby-database.sql numbers PERSON from 1", identity.find());
        String renumbered = script.substring(0, identity.end(1)) + FIRST_PERSON_ID + script.substring(identity.start(2));

        dbName = "adminseed_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(dbUrl() + ";create=true"); Statement statement = connection.createStatement()) {
            for (String sql : DatabaseSeedAdminPasswordTest.readStatements(renumbered)) {
                try {
                    statement.execute(sql);
                } catch (SQLException e) {
                    fail("create script statement failed with SQLState " + e.getSQLState() + ": " + sql);
                }
            }
        }

        try (Connection connection = DriverManager.getConnection(dbUrl()); Statement statement = connection.createStatement()) {
            try (ResultSet person = statement.executeQuery("SELECT ID, USERNAME FROM PERSON")) {
                assertTrue("the create script adds a person", person.next());
                assertEquals("admin", person.getString("USERNAME"));
                assertEquals("admin id", FIRST_PERSON_ID, person.getInt("ID"));
                assertFalse("the create script adds only the admin", person.next());
            }

            try (ResultSet password = statement.executeQuery("SELECT PERSON_ID FROM PERSON_PASSWORD")) {
                assertTrue("the create script saves a password", password.next());
                assertEquals("password's person id", FIRST_PERSON_ID, password.getInt("PERSON_ID"));
                assertFalse("the create script saves only one password", password.next());
            }
        }
    }

    private String dbUrl() {
        return "jdbc:derby:memory:" + dbName;
    }
}
