package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.junit.Test;

/**
 * Every database's create script gives the default admin its password by finding the admin's own
 * record, never by assuming the admin is record 1. A database that numbers records differently
 * (MySQL with a changed auto_increment_offset, as MySQL Cluster runs) otherwise saves the password
 * against a record that does not exist, and the new server has no admin who can sign in.
 *
 * The scripts are split into statements the way Migrator.readStatements splits them on a new
 * install: at blank lines, with one trailing semicolon removed.
 */
public class DatabaseSeedAdminPasswordTest {

    private static final String[] DATABASES = { "derby", "mysql", "oracle", "postgres", "sqlserver" };

    /** The databases whose PERSON ids come from an identity column or a sequence default. */
    private static final String[] LOOKUP_DATABASES = { "derby", "mysql", "postgres", "sqlserver" };

    /** The hash of the default admin password every new server starts with. */
    private static final String DEFAULT_ADMIN_PASSWORD_HASH = "b8cA3mDkavInMc2JBYa6/C3EGxDp7ppqh7FsoXx0x8+3LWK3Ed3ELg==";

    private static final Pattern PASSWORD_INSERT = Pattern.compile("^INSERT\\s+INTO\\s+PERSON_PASSWORD\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern NUMBERED_PERSON = Pattern.compile("^INSERT\\s+INTO\\s+PERSON_PASSWORD\\s*\\(\\s*PERSON_ID\\s*,\\s*PASSWORD\\s*\\)\\s*VALUES\\s*\\(\\s*\\d+\\s*,", Pattern.CASE_INSENSITIVE);

    private static final Pattern LOOKUP_BY_USERNAME = Pattern.compile("^INSERT\\s+INTO\\s+PERSON_PASSWORD\\s*\\(\\s*PERSON_ID\\s*,\\s*PASSWORD\\s*\\)\\s*SELECT\\s+ID\\s*,\\s*'" + Pattern.quote(DEFAULT_ADMIN_PASSWORD_HASH) + "'\\s+FROM\\s+PERSON\\s+WHERE\\s+USERNAME\\s*=\\s*'admin'$", Pattern.CASE_INSENSITIVE);

    private static final Pattern ORACLE_SEQUENCE = Pattern.compile("^INSERT\\s+INTO\\s+PERSON_PASSWORD\\s*\\(\\s*PERSON_ID\\s*,\\s*PASSWORD\\s*\\)\\s*VALUES\\s*\\(\\s*PERSON_SEQUENCE\\.CURRVAL\\s*,", Pattern.CASE_INSENSITIVE);

    private static final Pattern QUOTED = Pattern.compile("'([^']*)'");

    @Test
    public void everyCreateScriptSeedsExactlyOnePassword() throws Exception {
        for (String database : DATABASES) {
            assertEquals(database + "-database.sql inserts one PERSON_PASSWORD row", 1, passwordInserts(database).size());
        }
    }

    @Test
    public void noCreateScriptGivesThePasswordANumberedPerson() throws Exception {
        List<String> numbered = new ArrayList<String>();
        for (String database : DATABASES) {
            if (NUMBERED_PERSON.matcher(passwordInsert(database)).find()) {
                numbered.add(database);
            }
        }
        assertEquals("create scripts that give the admin password a PERSON_ID number", new ArrayList<String>(), numbered);
    }

    @Test
    public void scriptsWithGeneratedIdsLookTheAdminUpByUsername() throws Exception {
        List<String> notLookedUp = new ArrayList<String>();
        for (String database : LOOKUP_DATABASES) {
            if (!LOOKUP_BY_USERNAME.matcher(passwordInsert(database)).matches()) {
                notLookedUp.add(database);
            }
        }
        assertEquals("create scripts that do not find the admin by USERNAME = 'admin'", new ArrayList<String>(), notLookedUp);
    }

    @Test
    public void oracleTakesTheAdminIdFromItsSequence() throws Exception {
        assertTrue("oracle-database.sql uses PERSON_SEQUENCE.CURRVAL, the id the admin insert just took", ORACLE_SEQUENCE.matcher(passwordInsert("oracle")).find());
    }

    @Test
    public void everyCreateScriptKeepsTheDefaultAdminPassword() throws Exception {
        for (String database : DATABASES) {
            Matcher quoted = QUOTED.matcher(passwordInsert(database));
            assertTrue(database + "-database.sql quotes a password", quoted.find());
            assertEquals(database + "-database.sql default admin password hash", DEFAULT_ADMIN_PASSWORD_HASH, quoted.group(1));
        }
    }

    private static String passwordInsert(String database) throws Exception {
        List<String> inserts = passwordInserts(database);
        assertEquals(database + "-database.sql inserts one PERSON_PASSWORD row", 1, inserts.size());
        return inserts.get(0);
    }

    private static List<String> passwordInserts(String database) throws Exception {
        List<String> inserts = new ArrayList<String>();
        for (String statement : readStatements(FileUtils.readFileToString(new File("dbconf/" + database + "/" + database + "-database.sql"), StandardCharsets.UTF_8))) {
            if (PASSWORD_INSERT.matcher(statement).find()) {
                inserts.add(statement);
            }
        }
        return inserts;
    }

    /** Splits a script as Migrator.readStatements does: at blank lines, trailing semicolon removed. */
    static List<String> readStatements(String script) {
        List<String> statements = new ArrayList<String>();
        try (Scanner scanner = new Scanner(script)) {
            while (scanner.hasNextLine()) {
                StringBuilder builder = new StringBuilder();
                boolean blankLine = false;

                while (scanner.hasNextLine() && !blankLine) {
                    String line = scanner.nextLine();
                    if (line.trim().length() > 0) {
                        builder.append(line + " ");
                    } else {
                        blankLine = true;
                    }
                }

                String statement = StringUtils.removeEnd(builder.toString().trim(), ";");
                if (statement.length() > 0) {
                    statements.add(statement);
                }
            }
        }
        return statements;
    }
}
