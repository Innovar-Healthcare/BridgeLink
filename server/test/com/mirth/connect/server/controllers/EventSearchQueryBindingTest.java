/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.Map;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.server.sqlmap.extensions.CalendarTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.EventLevelTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.EventOutcomeTypeHandler;
import com.mirth.connect.server.sqlmap.extensions.MapTypeHandler;

/**
 * Checks, for every supported database, that the event log's name search sends the name a user
 * typed to the database as a bound value and never pastes it into the SQL text. The shipped event
 * query file is parsed into MyBatis with no database connection, and the SQL it would send is read
 * back for a name holding a quote. Loads no database, so it runs on every JDK.
 */
@RunWith(Parameterized.class)
public class EventSearchQueryBindingTest {

    private static final String[] SEARCH_STATEMENTS = { "Event.searchEvents", "Event.searchEventsByAsc", "Event.searchEventsCount" };

    /** A name a user could type: a quote that would end a pasted SQL string, and a marker to find. */
    private static final String MARKER = "zzmarker";
    private static final String NAME = "zz'" + MARKER;

    @Parameters(name = "{0}")
    public static Collection<Object[]> databases() {
        return Arrays.asList(new Object[][] { { "derby" }, { "mysql" }, { "postgres" }, { "oracle" }, { "sqlserver" } });
    }

    private final String database;
    private Configuration configuration;

    public EventSearchQueryBindingTest(String database) {
        this.database = database;
    }

    @Before
    public void parseEventQueryFile() throws Exception {
        String path = "dbconf/" + database + "/" + database + "-event.xml";
        configuration = new Configuration();
        configuration.getTypeAliasRegistry().registerAlias("MapTypeHandler", MapTypeHandler.class);
        configuration.getTypeHandlerRegistry().register(Calendar.class, new CalendarTypeHandler());
        configuration.getTypeHandlerRegistry().register(GregorianCalendar.class, new CalendarTypeHandler());
        configuration.getTypeHandlerRegistry().register(ServerEvent.Level.class, new EventLevelTypeHandler());
        configuration.getTypeHandlerRegistry().register(ServerEvent.Outcome.class, new EventOutcomeTypeHandler());
        try (InputStream mapper = new FileInputStream(path)) {
            new XMLMapperBuilder(mapper, configuration, path, configuration.getSqlFragments()).parse();
        }
    }

    @Test
    public void nameIsNeverPastedIntoSqlText() {
        for (String statement : SEARCH_STATEMENTS) {
            String sql = boundSql(statement).getSql();
            assertFalse(database + " " + statement + " pastes the name into its SQL: " + sql, sql.contains(MARKER));
        }
    }

    @Test
    public void nameIsSentAsBoundParameter() {
        for (String statement : SEARCH_STATEMENTS) {
            BoundSql boundSql = boundSql(statement);
            boolean bound = false;
            for (ParameterMapping mapping : boundSql.getParameterMappings()) {
                if ("name".equals(mapping.getProperty())) {
                    bound = true;
                }
            }
            assertTrue(database + " " + statement + " does not bind the name as a parameter: " + boundSql.getSql(), bound);
        }
    }

    private BoundSql boundSql(String statement) {
        return configuration.getMappedStatement(statement).getBoundSql(parameters());
    }

    /** The keys DefaultEventController.getParameters puts in, with only the name filter set. */
    private static Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<String, Object>();
        params.put("maxEventId", null);
        params.put("minEventId", null);
        params.put("offset", null);
        params.put("limit", null);
        params.put("id", null);
        params.put("name", NAME);
        params.put("levels", null);
        params.put("outcome", null);
        params.put("userId", null);
        params.put("attributeSearch", null);
        params.put("ipAddress", null);
        params.put("serverId", null);
        return params;
    }
}
