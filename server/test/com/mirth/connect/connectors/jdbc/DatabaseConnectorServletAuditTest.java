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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.donkey.model.event.Event;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.ServerEvent.Level;
import com.mirth.connect.model.ServerEvent.Outcome;
import com.mirth.connect.server.api.ServletTestBase;
import com.mirth.connect.server.controllers.EventController;

/**
 * The audit event a Get Tables call writes once it finishes, recording where the server connected
 * (IRT-2915).
 * <p>
 * The getTables tests use a driver class that does not exist, so the call fails at
 * Class.forName, after the URL is resolved and before any connection is opened. No database is
 * needed, and the URL has no '$', so the template replacer returns it unchanged.
 */
public class DatabaseConnectorServletAuditTest extends ServletTestBase {

    private static final String URL = "jdbc:postgresql://db.internal:5432/appdb";

    private EventController eventController;

    @Before
    public void setUpEventController() {
        eventController = mock(EventController.class);
        when(controllerFactory.createEventController()).thenReturn(eventController);
        when(configurationController.getServerId()).thenReturn("server-1");
    }

    // ---- getTables dispatches the event from its finally block

    @Test
    public void failedCall_dispatchesOneFailureEventWithTheTarget() {
        callGetTablesExpectingFailure();

        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(eventController, times(1)).dispatchEvent(captor.capture());

        ServerEvent event = (ServerEvent) captor.getValue();
        assertEquals(DatabaseConnectorServlet.CONNECTION_EVENT_NAME, event.getName());
        assertEquals(Outcome.FAILURE, event.getOutcome());
        assertEquals(Collections.singletonMap(DatabaseConnectorServlet.TARGET_ATTRIBUTE, "db.internal:5432"), event.getAttributes());
    }

    @Test
    public void failingDispatch_doesNotReplaceTheCallsOwnException() {
        doThrow(new RuntimeException("event dispatch failed")).when(eventController).dispatchEvent(any());

        // Fails the test if the RuntimeException escapes instead of the MirthApiException
        callGetTablesExpectingFailure();
    }

    private void callGetTablesExpectingFailure() {
        DatabaseConnectorServlet servlet = new DatabaseConnectorServlet(request, sc, controllerFactory);
        try {
            servlet.getTables("channel1", "Channel 1", "no.such.Driver", URL, "user", "pass", Collections.<String> emptySet(), "", Collections.<String> emptySet());
            fail("Expected MirthApiException");
        } catch (MirthApiException e) {
            // expected: the driver class does not exist
        }
    }

    // ---- The event itself

    @Test
    public void successfulCall_recordsTargetWithSuccessOutcome() {
        ServerEvent event = DatabaseConnectorServlet.createConnectionEvent("server-1", 7, "10.0.0.9", "db.internal:5432", true);

        assertEquals(DatabaseConnectorServlet.CONNECTION_EVENT_NAME, event.getName());
        assertEquals(Outcome.SUCCESS, event.getOutcome());
        assertEquals(Level.INFORMATION, event.getLevel());
        assertEquals(7, event.getUserId());
        assertEquals("10.0.0.9", event.getIpAddress());
    }

    @Test
    public void failedCall_recordsFailureOutcome() {
        ServerEvent event = DatabaseConnectorServlet.createConnectionEvent("server-1", 7, "10.0.0.9", "db.internal:5432", false);

        assertEquals(Outcome.FAILURE, event.getOutcome());
    }

    @Test
    public void targetIsTheOnlyAttribute() {
        ServerEvent event = DatabaseConnectorServlet.createConnectionEvent("server-1", 7, "10.0.0.9", "db.internal:5432", true);

        assertEquals(Collections.singletonMap(DatabaseConnectorServlet.TARGET_ATTRIBUTE, "db.internal:5432"), event.getAttributes());
    }

    /*
     * The servlet passes the URL through JdbcUrlTarget before it reaches the event. Pin that the
     * combination never carries the credentials of a URL that contains them.
     */
    @Test
    public void urlWithCredentials_reachesTheEventAsHostAndPortOnly() {
        String target = JdbcUrlTarget.describe("jdbc:mysql://admin:s3cret@db.internal:3306/appdb?password=s3cret");
        ServerEvent event = DatabaseConnectorServlet.createConnectionEvent("server-1", 7, "10.0.0.9", target, true);

        assertEquals(Collections.singletonMap(DatabaseConnectorServlet.TARGET_ATTRIBUTE, "db.internal:3306"), event.getAttributes());
    }
}
