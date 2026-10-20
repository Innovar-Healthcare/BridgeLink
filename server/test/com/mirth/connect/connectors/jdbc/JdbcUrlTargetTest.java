/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.connectors.jdbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.apache.commons.lang3.StringUtils;
import org.junit.Test;

/**
 * The audit target recorded for a Get Tables call (IRT-2915). The rule under test: only the host
 * and port (or the SQLite file) are ever returned, and anything that cannot be parsed with
 * confidence is reduced to the driver prefix.
 */
public class JdbcUrlTargetTest {

    // ---- The default drivers' URL formats (DriverInfo.getDefaultDrivers)

    @Test
    public void postgresql_returnsHostAndPort() {
        assertEquals("db.internal:5432", JdbcUrlTarget.describe("jdbc:postgresql://db.internal:5432/appdb"));
    }

    @Test
    public void mysql_returnsHostAndPort() {
        assertEquals("db.internal:3306", JdbcUrlTarget.describe("jdbc:mysql://db.internal:3306/appdb"));
    }

    @Test
    public void sqlServer_dropsConnectionProperties() {
        assertEquals("sql01:1433", JdbcUrlTarget.describe("jdbc:sqlserver://sql01:1433;databaseName=appdb"));
    }

    @Test
    public void oracleSid_returnsHostAndPort() {
        assertEquals("ora01:1521", JdbcUrlTarget.describe("jdbc:oracle:thin:@ora01:1521:ORCL"));
    }

    @Test
    public void oracleServiceName_returnsHostAndPort() {
        assertEquals("ora01:1521", JdbcUrlTarget.describe("jdbc:oracle:thin:@//ora01:1521/orclpdb"));
    }

    @Test
    public void sqlite_returnsFilePath() {
        assertEquals("/var/lib/bridgelink/app.db", JdbcUrlTarget.describe("jdbc:sqlite:/var/lib/bridgelink/app.db"));
    }

    @Test
    public void sqlite_windowsPath() {
        assertEquals("C:\\data\\app.db", JdbcUrlTarget.describe("jdbc:sqlite:C:\\data\\app.db"));
    }

    @Test
    public void sqlite_dropsParameters() {
        assertEquals("app.db", JdbcUrlTarget.describe("jdbc:sqlite:app.db?journal_mode=WAL"));
    }

    @Test
    public void sqlite_inMemory() {
        assertEquals(":memory:", JdbcUrlTarget.describe("jdbc:sqlite::memory:"));
    }

    // ---- Credentials in the URL never reach the target

    @Test
    public void userInfo_isDropped() {
        assertEquals("db:3306", JdbcUrlTarget.describe("jdbc:mysql://admin:s3cret@db:3306/appdb"));
    }

    @Test
    public void passwordQueryParameter_isDropped() {
        assertEquals("db:5432", JdbcUrlTarget.describe("jdbc:postgresql://db:5432/appdb?user=admin&password=s3cret"));
    }

    @Test
    public void sqlServerPasswordProperty_isDropped() {
        assertEquals("sql01:1433", JdbcUrlTarget.describe("jdbc:sqlserver://sql01:1433;user=sa;password=s3cret"));
    }

    @Test
    public void oracleCredentials_areDropped() {
        assertEquals("ora01:1521", JdbcUrlTarget.describe("jdbc:oracle:thin:scott/s3cret@ora01:1521:ORCL"));
    }

    @Test
    public void oraclePasswordContainingAt_isDropped() {
        assertEquals("ora01:1521", JdbcUrlTarget.describe("jdbc:oracle:thin:scott/s3c@ret@ora01:1521:ORCL"));
    }

    @Test
    public void oracleAtInsideProperty_isNotTreatedAsHost() {
        assertEquals("ora01:1521", JdbcUrlTarget.describe("jdbc:oracle:thin:@ora01:1521/svc?oracle.net.note=a@s3cret"));
    }

    /*
     * A password containing '/' ends the apparent authority early, so what is left before the '/'
     * is the user name and part of the password. It must not be recorded as a host.
     */
    @Test
    public void passwordContainingSlash_recordsPrefixOnly() {
        assertEquals("jdbc:mysql", JdbcUrlTarget.describe("jdbc:mysql://admin:12/34@db:3306/appdb"));
    }

    @Test
    public void atInsideConnectionProperty_recordsPrefixOnly() {
        assertEquals("jdbc:mysql", JdbcUrlTarget.describe("jdbc:mysql://db:3306/appdb?user=admin@s3cret"));
    }

    @Test
    public void noUrlFormIsEverEchoedWithItsSecret() {
        String[] urls = { "jdbc:mysql://admin:s3cret@db:3306/x", "jdbc:mysql://admin:s3/cret@db:3306/x", "jdbc:postgresql://db/x?password=s3cret", "jdbc:sqlserver://db;password=s3cret", "jdbc:oracle:thin:admin/s3cret@db:1521:X", "jdbc:oracle:thin:admin/s3cret@(DESCRIPTION=(ADDRESS=(HOST=db)(PORT=1521)))", "jdbc:derby:memory:x;user=admin;password=s3cret", "jdbc:h2:mem:x;PASSWORD=s3cret", "jdbc:sqlite:x.db?password=s3cret", "jdbc:mysql://address=(host=db)(user=admin)(password=s3cret)/x", "jdbc:postgresql://s3cret@db:5432/x" };

        for (String url : urls) {
            String target = JdbcUrlTarget.describe(url);
            assertFalse(url + " -> " + target, StringUtils.containsIgnoreCase(target, "s3cret"));
            assertFalse(url + " -> " + target, StringUtils.containsIgnoreCase(target, "admin"));
        }
    }

    // ---- Other URL shapes

    @Test
    public void failoverHosts_areAllReturned() {
        assertEquals("h1:5432,h2:5433", JdbcUrlTarget.describe("jdbc:postgresql://h1:5432,h2:5433/appdb"));
    }

    @Test
    public void hostWithoutPort() {
        assertEquals("db.internal", JdbcUrlTarget.describe("jdbc:postgresql://db.internal/appdb"));
    }

    @Test
    public void ipv6Host() {
        assertEquals("[::1]:5432", JdbcUrlTarget.describe("jdbc:postgresql://[::1]:5432/appdb"));
    }

    @Test
    public void nestedSubprotocol() {
        assertEquals("sql01:1433", JdbcUrlTarget.describe("jdbc:jtds:sqlserver://sql01:1433/appdb"));
    }

    @Test
    public void networkDerby() {
        assertEquals("db:1527", JdbcUrlTarget.describe("jdbc:derby://db:1527/appdb;create=true"));
    }

    @Test
    public void subprotocolIsLowerCasedHostIsNot() {
        assertEquals("Db:5432", JdbcUrlTarget.describe("JDBC:PostgreSQL://Db:5432/appdb"));
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("JDBC:PostgreSQL:appdb"));
    }

    // ---- Formats that are not parsed record the prefix only

    @Test
    public void oracleTnsDescriptor_recordsPrefixOnly() {
        assertEquals("jdbc:oracle", JdbcUrlTarget.describe("jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=ora01)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=orcl)))"));
    }

    @Test
    public void mysqlAddressForm_recordsPrefixOnly() {
        assertEquals("jdbc:mysql", JdbcUrlTarget.describe("jdbc:mysql://address=(host=db)(port=3306)/appdb"));
    }

    @Test
    public void sqlServerNamedInstance_recordsPrefixOnly() {
        assertEquals("jdbc:sqlserver", JdbcUrlTarget.describe("jdbc:sqlserver://sql01\\INST1:1433;databaseName=appdb"));
    }

    @Test
    public void embeddedDatabase_recordsPrefixOnly() {
        assertEquals("jdbc:derby", JdbcUrlTarget.describe("jdbc:derby:memory:appdb;create=true"));
    }

    @Test
    public void pathBeforeSlashes_isNotTreatedAsHost() {
        assertEquals("jdbc:h2", JdbcUrlTarget.describe("jdbc:h2:file:C://data//appdb"));
    }

    @Test
    public void unresolvedTemplateVariable_recordsPrefixOnly() {
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("jdbc:postgresql://${dbHost}:5432/appdb"));
    }

    // ---- Input that would corrupt the audit record

    @Test
    public void controlCharactersInHost_recordPrefixOnly() {
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("jdbc:postgresql://db\nFAKE EVENT:5432/appdb"));
    }

    @Test
    public void controlCharactersInSqlitePath_recordPrefixOnly() {
        assertEquals("jdbc:sqlite", JdbcUrlTarget.describe("jdbc:sqlite:/tmp/a\nb.db"));
    }

    @Test
    public void overlongHost_recordsPrefixOnly() {
        String host = StringUtils.repeat("a", JdbcUrlTarget.MAX_LENGTH + 1);
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("jdbc:postgresql://" + host + ":5432/appdb"));
    }

    @Test
    public void tooManyFailoverHosts_recordsPrefixOnly() {
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("jdbc:postgresql://h1,h2,h3,h4,h5,h6/appdb"));
    }

    @Test
    public void invalidPort_recordsPrefixOnly() {
        assertEquals("jdbc:postgresql", JdbcUrlTarget.describe("jdbc:postgresql://db:54x2/appdb"));
    }

    // ---- Not a JDBC URL

    @Test
    public void nullOrBlank_isUnknown() {
        assertEquals(JdbcUrlTarget.UNKNOWN, JdbcUrlTarget.describe(null));
        assertEquals(JdbcUrlTarget.UNKNOWN, JdbcUrlTarget.describe("   "));
    }

    @Test
    public void notJdbc_isUnknown() {
        assertEquals(JdbcUrlTarget.UNKNOWN, JdbcUrlTarget.describe("http://db:5432/"));
        assertEquals(JdbcUrlTarget.UNKNOWN, JdbcUrlTarget.describe("jdbc:"));
        assertEquals(JdbcUrlTarget.UNKNOWN, JdbcUrlTarget.describe("jdbc:my sql://db/x"));
    }

    @Test
    public void subprotocolOnly_isThePrefix() {
        assertEquals("jdbc:odbc", JdbcUrlTarget.describe("jdbc:odbc"));
    }
}
