/*
 *
 * Copyright (c) Innovar Healthcare. All rights reserved.
 *
 * https://www.innovarhealthcare.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.api.servlets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import javax.ws.rs.core.Response;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.InOrder;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.model.LoginStatus;
import com.mirth.connect.server.api.ServletTestBase;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EventController;

/**
 * Login must issue a new session ID once the caller is authenticated. Otherwise a session ID that
 * was obtained or planted before login becomes an authenticated session for whoever logs in while
 * holding it. See IRT-1819.
 * <p>
 * These tests drive the real login body through the invocation handler with mocked controllers,
 * so they prove where the ID is rotated, not that the container actually sends a new cookie. That
 * half needs a running server.
 */
public class UserServletSessionFixationTest extends ServletTestBase {

    private static final String UNKNOWN_USERNAME = "no-such-user";

    private HttpServletRequest loginRequest;
    private HttpSession loginSession;

    @BeforeClass
    public static void beforeClass() throws Exception {
        ServletTestBase.setup();

        // login() waits for the server to be ready; state it rather than rely on the mock's default of 0
        when(configurationController.getStatus()).thenReturn(ConfigurationController.STATUS_OK);

        // The login path audits a ServerEvent, so it needs an EventController to complete
        EventController eventController = mock(EventController.class);
        when(controllerFactory.createEventController()).thenReturn(eventController);

        // login() also reaches controllers through the static ControllerFactory.getFactory()
        Injector injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                requestStaticInjection(ControllerFactory.class);
                bind(ControllerFactory.class).toInstance(controllerFactory);
            }
        });
        injector.getInstance(ControllerFactory.class);

        // A credential check that passes for a user the database no longer has
        when(userController.getUser(isNull(), eq(UNKNOWN_USERNAME))).thenReturn(null);
    }

    /**
     * Fresh request and session mocks per test, so a rotation recorded by one test cannot satisfy
     * the verification in another.
     */
    @Before
    public void freshRequest() throws Exception {
        loginSession = mock(HttpSession.class);
        loginRequest = mock(HttpServletRequest.class);
        when(loginRequest.getSession()).thenReturn(loginSession);

        // No LOGIN_SERVER_URL_HEADER on the mocked request, so serverURL is null; anyString() would not match it
        when(userController.authorizeUser(anyString(), anyString(), any())).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS, ""));
    }

    private LoginStatus login(String username, String password) throws Throwable {
        UserServlet servlet = new UserServlet(loginRequest, sc, controllerFactory);
        return (LoginStatus) ih.invoke(servlet, UserServlet.class.getMethod("login", String.class, String.class), new Object[] {
                username, password });
    }

    private static void assertUnauthorized(Throwable t) {
        if (t instanceof InvocationTargetException) {
            t = t.getCause();
        }
        assertTrue("Expected MirthApiException, got " + t, t instanceof MirthApiException);
        assertEquals(Response.Status.UNAUTHORIZED.getStatusCode(), ((MirthApiException) t).getResponse().getStatus());
    }

    /**
     * Rotating after the user is written to the session would leave a window in which the old ID is
     * already authenticated, so the order is the property under test, not just the call.
     */
    @Test
    public void successfulLoginRotatesSessionIdBeforeMarkingSessionAuthenticated() throws Throwable {
        LoginStatus status = login("admin", "admin");

        assertEquals(LoginStatus.Status.SUCCESS, status.getStatus());

        InOrder order = inOrder(loginRequest, loginSession);
        order.verify(loginRequest).changeSessionId();
        order.verify(loginSession).setAttribute(eq("user"), any());
        order.verify(loginSession).setAttribute("authorized", true);
    }

    /**
     * A grace-period login is still a login, and the session it creates is just as reusable.
     */
    @Test
    public void gracePeriodLoginAlsoRotatesSessionId() throws Throwable {
        when(userController.authorizeUser(anyString(), anyString(), any())).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, "Password does not meet requirements"));

        LoginStatus status = login("admin", "admin");

        assertEquals(LoginStatus.Status.SUCCESS_GRACE_PERIOD, status.getStatus());

        InOrder order = inOrder(loginRequest, loginSession);
        order.verify(loginRequest).changeSessionId();
        order.verify(loginSession).setAttribute(eq("user"), any());
    }

    /**
     * Nothing was authenticated, so there is nothing to protect, and rotating here would let an
     * unauthenticated caller churn session IDs at will.
     */
    @Test
    public void failedLoginDoesNotRotateSessionId() throws Throwable {
        when(userController.authorizeUser(anyString(), anyString(), any())).thenReturn(new LoginStatus(LoginStatus.Status.FAIL, "Incorrect username or password."));

        try {
            login("admin", "wrong");
            fail("Expected a failed login to be refused");
        } catch (Throwable t) {
            assertUnauthorized(t);
        }

        verify(loginRequest, never()).changeSessionId();
        verify(loginSession, never()).setAttribute(eq("user"), any());
    }

    /**
     * The credential check can pass for a user that cannot be loaded, in which case login fails
     * without writing anything to the session. That must not rotate either.
     */
    @Test
    public void loginForUnknownUserDoesNotRotateSessionId() throws Throwable {
        try {
            login(UNKNOWN_USERNAME, "admin");
            fail("Expected a login with no matching user to be refused");
        } catch (Throwable t) {
            assertUnauthorized(t);
        }

        verify(loginRequest, never()).changeSessionId();
        verify(loginSession, never()).setAttribute(eq("user"), any());
    }
}
