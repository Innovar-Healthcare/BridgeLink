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
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Collections;
import java.util.Properties;
import java.util.logging.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.server.api.ServletTestBase;
import com.mirth.connect.server.controllers.EventController;

/**
 * A Get Tables call that fails to connect must leave the JVM-wide JDBC login timeout as it found
 * it (IRT-2916).
 * <p>
 * FailingDriver accepts its own URL prefix and throws from connect(), so the call fails after the
 * servlet has set the timeout. No database or network is needed.
 */
public class DatabaseConnectorServletLoginTimeoutTest extends ServletTestBase {

    private static final String URL = "jdbc:irt2916-failing:db";

    // Not the JVM default of 0, so a restore cannot pass by coincidence
    private static final int PRIOR_LOGIN_TIMEOUT = 7;

    private FailingDriver failingDriver;
    private int originalLoginTimeout;

    @Before
    public void setUp() throws SQLException {
        EventController eventController = mock(EventController.class);
        when(controllerFactory.createEventController()).thenReturn(eventController);
        when(configurationController.getServerId()).thenReturn("server-1");

        failingDriver = new FailingDriver();
        DriverManager.registerDriver(failingDriver);

        originalLoginTimeout = DriverManager.getLoginTimeout();
        DriverManager.setLoginTimeout(PRIOR_LOGIN_TIMEOUT);
    }

    @After
    public void tearDown() throws SQLException {
        DriverManager.setLoginTimeout(originalLoginTimeout);
        DriverManager.deregisterDriver(failingDriver);
    }

    @Test
    public void failedConnect_restoresThePriorLoginTimeout() {
        DatabaseConnectorServlet servlet = new DatabaseConnectorServlet(request, sc, controllerFactory);
        try {
            servlet.getTables("channel1", "Channel 1", FailingDriver.class.getName(), URL, "user", "pass", Collections.<String> emptySet(), "", Collections.<String> emptySet());
            fail("Expected MirthApiException");
        } catch (MirthApiException e) {
            // expected: FailingDriver.connect throws
        }

        assertEquals(1, failingDriver.connectAttempts);
        assertEquals(PRIOR_LOGIN_TIMEOUT, DriverManager.getLoginTimeout());
    }

    public static class FailingDriver implements Driver {

        int connectAttempts;

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            connectAttempts++;
            throw new SQLException("Connection refused");
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith(URL);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
