/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.commons.io.FileUtils;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.type.JdbcType;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.mirth.connect.client.core.Version;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.server.sqlmap.extensions.CalendarTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.EventLevelTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.EventOutcomeTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.MapTypeHandler;

/**
 * Runs the event log's name search against a real in-memory Derby database, loaded with the
 * shipped dbconf/derby/derby-database.sql and the shipped, unmodified dbconf/derby/derby-event.xml.
 * The statements are run directly with the same parameter map DefaultEventController builds,
 * because the controller reaches the database through the SqlConfig singleton.
 *
 * The name a user types must be matched as text, never run as SQL: a quote in it must neither
 * widen the search nor break the query.
 *
 * This class only runs on JDK 21+ (embedded Derby 10.17 cannot load on JDK 17); see
 * server.derby.test.excludes in mirth-build.xml.
 */
public class EventSearchDerbyTest {

    private static final String[] EVENT_NAMES = { "Admin Login", "Channel Deploy", "O'Brien import", "Settings Changed", "User Logout" };

    /** Closes the LIKE string, adds a condition that is always true, and reopens the string. */
    private static final String ALWAYS_TRUE_INJECTION = "x') OR 1=1 OR ('a'='a";

    private String dbName;
    private SqlSessionFactory sqlSessionFactory;

    @BeforeClass
    public static void initSerializer() {
        try {
            ObjectXMLSerializer.getInstance().init(Version.getLatest().toString());
        } catch (Exception e) {
            // Ignore if it has already been initialized
        }
    }

    @Before
    public void createEventDatabase() throws Exception {
        dbName = "eventsearch_" + UUID.randomUUID().toString().replace("-", "");
        String url = dbUrl();

        String script = FileUtils.readFileToString(new File("dbconf/derby/derby-database.sql"), StandardCharsets.UTF_8);
        try (Connection connection = DriverManager.getConnection(url + ";create=true"); Statement statement = connection.createStatement()) {
            for (String sql : script.split(";")) {
                if (!sql.trim().isEmpty()) {
                    statement.execute(sql.trim());
                }
            }
        }

        String attributes = ObjectXMLSerializer.getInstance().serialize(new HashMap<String, String>());
        try (Connection connection = DriverManager.getConnection(url); PreparedStatement insert = connection.prepareStatement("INSERT INTO EVENT (NAME, EVENT_LEVEL, OUTCOME, ATTRIBUTES, USER_ID, IP_ADDRESS, SERVER_ID, DATE_CREATED) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (String name : EVENT_NAMES) {
                insert.setString(1, name);
                insert.setString(2, ServerEvent.Level.INFORMATION.toString());
                insert.setString(3, ServerEvent.Outcome.SUCCESS.toString());
                insert.setString(4, attributes);
                insert.setInt(5, 1);
                insert.setString(6, "127.0.0.1");
                insert.setString(7, "00000000-0000-0000-0000-000000000000");
                insert.setTimestamp(8, new Timestamp(System.currentTimeMillis()));
                insert.executeUpdate();
            }
        }

        Configuration configuration = new Configuration(new Environment("eventsearch", new JdbcTransactionFactory(), new UnpooledDataSource("org.apache.derby.jdbc.EmbeddedDriver", url, (String) null, (String) null)));
        configuration.setJdbcTypeForNull(JdbcType.VARCHAR);
        configuration.getTypeAliasRegistry().registerAlias("MapTypeHandler", MapTypeHandler.class);
        configuration.getTypeHandlerRegistry().register(Calendar.class, new CalendarTypeHandler());
        configuration.getTypeHandlerRegistry().register(GregorianCalendar.class, new CalendarTypeHandler());
        configuration.getTypeHandlerRegistry().register(ServerEvent.Level.class, new EventLevelTypeHandler());
        configuration.getTypeHandlerRegistry().register(ServerEvent.Outcome.class, new EventOutcomeTypeHandler());
        try (InputStream mapper = new FileInputStream("dbconf/derby/derby-event.xml")) {
            new XMLMapperBuilder(mapper, configuration, "dbconf/derby/derby-event.xml", configuration.getSqlFragments()).parse();
        }

        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @After
    public void dropEventDatabase() throws Exception {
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
    public void quoteWithAlwaysTrueConditionMatchesNoEvents() throws Exception {
        assertEquals("descending list", new ArrayList<String>(), searchNames("Event.searchEvents", ALWAYS_TRUE_INJECTION));
        assertEquals("ascending list", new ArrayList<String>(), searchNames("Event.searchEventsByAsc", ALWAYS_TRUE_INJECTION));
        assertEquals("count", 0L, count(ALWAYS_TRUE_INJECTION));
    }

    @Test
    public void loneQuoteMatchesOnlyNamesHoldingQuoteWithoutError() throws Exception {
        List<String> expected = List.of("O'Brien import");
        assertEquals("descending list", expected, searchNames("Event.searchEvents", "'"));
        assertEquals("ascending list", expected, searchNames("Event.searchEventsByAsc", "'"));
        assertEquals("count", 1L, count("'"));

        try (Connection connection = DriverManager.getConnection(dbUrl()); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM EVENT WHERE CAST(NAME AS VARCHAR(100)) = 'O''Brien import'");
        }

        assertEquals("descending list", new ArrayList<String>(), searchNames("Event.searchEvents", "'"));
        assertEquals("ascending list", new ArrayList<String>(), searchNames("Event.searchEventsByAsc", "'"));
        assertEquals("count", 0L, count("'"));
    }

    @Test
    public void ordinarySubstringMatchesRegardlessOfCase() throws Exception {
        List<String> expected = List.of("Admin Login");

        assertEquals(expected, searchNames("Event.searchEvents", "login"));
        assertEquals(expected, searchNames("Event.searchEventsByAsc", "LOGIN"));
        assertEquals(1L, count("LoGiN"));

        List<String> descending = searchNames("Event.searchEvents", "o");
        List<String> ascending = searchNames("Event.searchEventsByAsc", "o");
        assertTrue("a common letter should match several events, got " + descending, descending.size() > 1);
        assertEquals("count must agree with the list", (long) descending.size(), count("o"));
        List<String> reversed = new ArrayList<String>(ascending);
        Collections.reverse(reversed);
        assertEquals("ascending list must hold the same events in the opposite order", descending, reversed);
    }

    @Test
    public void nameHoldingQuoteIsFoundAsPlainText() throws Exception {
        List<String> expected = List.of("O'Brien import");

        assertEquals(expected, searchNames("Event.searchEvents", "o'brien"));
        assertEquals(expected, searchNames("Event.searchEventsByAsc", "O'Brien"));
        assertEquals(1L, count("O'BRIEN"));
    }

    private List<String> searchNames(String statement, String name) {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            List<ServerEvent> events = session.selectList(statement, parameters(name));
            List<String> names = new ArrayList<String>();
            for (ServerEvent event : events) {
                names.add(event.getName());
            }
            return names;
        }
    }

    private long count(String name) {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            return session.<Long> selectOne("Event.searchEventsCount", parameters(name));
        }
    }

    /** The keys DefaultEventController.getParameters puts in, with only the name filter set. */
    private static Map<String, Object> parameters(String name) {
        Map<String, Object> params = new HashMap<String, Object>();
        params.put("maxEventId", null);
        params.put("minEventId", null);
        params.put("offset", null);
        params.put("limit", null);
        params.put("id", null);
        params.put("name", name);
        params.put("levels", null);
        params.put("outcome", null);
        params.put("userId", null);
        params.put("attributeSearch", null);
        params.put("ipAddress", null);
        params.put("serverId", null);
        return params;
    }

    private String dbUrl() {
        return "jdbc:derby:memory:" + dbName;
    }
}
