/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 * 
 * http://www.mirthcorp.com
 * 
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.api.servlets;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mirth.connect.client.core.ClientException;
import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.client.core.api.servlets.UserServletInterface;
import com.mirth.connect.model.ExtendedLoginStatus;
import com.mirth.connect.model.LoginStatus;
import com.mirth.connect.model.LoginStatus.Status;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.ServerEvent.Level;
import com.mirth.connect.model.ServerEvent.Outcome;
import com.mirth.connect.model.User;
import com.mirth.connect.server.api.CheckAuthorizedUserId;
import com.mirth.connect.server.api.DontCheckAuthorized;
import com.mirth.connect.server.api.MirthServlet;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EventController;
import com.mirth.connect.server.controllers.UserController;
import com.mirth.connect.server.util.UserSessionCache;

public class UserServlet extends MirthServlet implements UserServletInterface {

    private static final Logger logger = LogManager.getLogger(UserServlet.class);
    private static UserController userController;
    private static EventController eventController;
    private static ConfigurationController configurationController;

    public UserServlet(@Context HttpServletRequest request, @Context SecurityContext sc) {
        super(request, sc, false);
    }

    /*
     * Lets a test supply mock controllers, the same way EngineServlet and the other servlets take
     * one. Without it nothing can drive this servlet through the real invocation handler, which is
     * where the grace-period scoping actually resolves its target user (IRT-1798).
     */
    public UserServlet(@Context HttpServletRequest request, @Context SecurityContext sc, ControllerFactory controllerFactory) {
        super(request, null, sc, false, controllerFactory);
    }

    @Override
    protected void initializeControllers() {
        super.initializeControllers();
        userController = controllerFactory.createUserController();
        eventController = controllerFactory.createEventController();
        configurationController = controllerFactory.createConfigurationController();
    }

    @Override
    @DontCheckAuthorized
    public LoginStatus login(String username, String password) {
        LoginStatus loginStatus = null;

        try {
            int tryCount = 0;
            int status = configurationController.getStatus();
            while (status != ConfigurationController.STATUS_INITIAL_DEPLOY && status != ConfigurationController.STATUS_OK) {
                if (tryCount >= 5) {
                    loginStatus = new LoginStatus(Status.FAIL, "Server is still starting or otherwise unavailable. Please try again shortly.");
                    break;
                }

                Thread.sleep(1000);
                status = configurationController.getStatus();
                tryCount++;
            }

            if (loginStatus == null) {
                // In case redirection is needed
                String serverURL = request.getHeader(LOGIN_SERVER_URL_HEADER);
                // Used for the second leg of multi-factor authentication
                String loginData = request.getHeader(LOGIN_DATA_HEADER);
                HttpSession session = request.getSession();
                // Set when the "Password does not meet requirements" event was already raised on
                // the first leg of a two-leg MFA login, so it isn't raised a second time below.
                boolean pendingGraceAlreadyReported = false;

                if (StringUtils.isNotBlank(loginData) && ControllerFactory.getFactory().createExtensionController().getMultiFactorAuthenticationPlugin() != null) {
                    // We're on the second leg of multi-factor authentication, so delegate to the plugin
                    loginStatus = ControllerFactory.getFactory().createExtensionController().getMultiFactorAuthenticationPlugin().authenticate(loginData);

                    /*
                     * Restore a password-policy verdict stashed by the first leg. This leg only
                     * carries the second factor, never the plaintext password, so it cannot
                     * re-derive the verdict itself. See IRT-1802.
                     *
                     * Only consume the stash on a successful second factor: a wrong OTP is an
                     * ordinary retry, not the end of this login attempt, and discarding the
                     * verdict here would silently drop it the moment the user fixes their typo.
                     */
                    if (loginStatus != null && loginStatus.getStatus() == Status.SUCCESS) {
                        String pendingGraceMessage = (String) session.getAttribute(SESSION_PENDING_GRACE_MESSAGE);
                        if (pendingGraceMessage != null) {
                            session.removeAttribute(SESSION_PENDING_GRACE_MESSAGE);
                            loginStatus = new LoginStatus(Status.SUCCESS_GRACE_PERIOD, pendingGraceMessage, loginStatus.getUpdatedUsername());
                            pendingGraceAlreadyReported = true;
                        }
                    }
                } else {
                    // Primary authentication
                    loginStatus = userController.authorizeUser(username, password, serverURL);

                    /*
                     * Clear any stash left by a different, abandoned two-leg attempt on this same
                     * session before possibly setting a fresh one below. Without this, a user who
                     * starts a two-leg login and never finishes it could leave their grace verdict
                     * behind for the next login on the same session (e.g. a shared workstation) to
                     * pick up. See IRT-1802.
                     */
                    session.removeAttribute(SESSION_PENDING_GRACE_MESSAGE);

                    if (loginStatus instanceof ExtendedLoginStatus) {
                        String pendingGraceMessage = ((ExtendedLoginStatus) loginStatus).getPendingGraceMessage();
                        if (pendingGraceMessage != null) {
                            session.setAttribute(SESSION_PENDING_GRACE_MESSAGE, pendingGraceMessage);

                            /*
                             * Raise the discovery event now rather than waiting for a second leg
                             * that may never complete: stored passwords are hashed, so this is the
                             * only way an administrator can find affected accounts, and it must not
                             * depend on the user finishing MFA. See IRT-1802.
                             */
                            String pendingUsername = StringUtils.defaultString(loginStatus.getUpdatedUsername(), username);
                            User pendingUser = null;
                            try {
                                pendingUser = userController.getUser(null, pendingUsername);
                            } catch (ControllerException e) {
                                logger.warn("Unable to resolve user id for password-requirements event: \"" + pendingUsername + "\"", e);
                            }
                            dispatchPasswordRequirementsEvent(pendingUsername, pendingUser != null ? pendingUser.getId() : null, pendingGraceMessage);
                        }
                    }
                }

                ConfigurationController configurationController = ControllerFactory.getFactory().createConfigurationController();

                /*
                 * Default is 72 hours (3 days). The default SSL connection timeout is 24 hours, but
                 * session data can remain active after that period and persist across multiple
                 * connections.
                 */
                session.setMaxInactiveInterval(configurationController.getMaxInactiveSessionInterval());

                username = StringUtils.defaultString(loginStatus.getUpdatedUsername(), username);

                User validUser = null;

                if ((loginStatus.getStatus() == LoginStatus.Status.SUCCESS) || (loginStatus.getStatus() == LoginStatus.Status.SUCCESS_GRACE_PERIOD)) {
                    validUser = userController.getUser(null, username);

                    /*
                     * There must be a user to login with and store in the session, even if an
                     * Authorization Plugin returned a LoginStatus of SUCCESS
                     */
                    if (validUser == null) {
                        loginStatus = new LoginStatus(LoginStatus.Status.FAIL, "Could not find a valid user with username: " + username);
                    } else {
                        /*
                         * Issue a new session ID now that the caller is authenticated. Without
                         * this, a session ID that was obtained or planted before login becomes an
                         * authenticated session for whoever logs in while holding it. Only the ID
                         * changes: the session and its attributes are kept, so the session
                         * reference above stays valid. This must happen before the user is
                         * written to the session. See IRT-1819.
                         */
                        request.changeSessionId();

                        // set the sessions attributes
                        session.setAttribute(SESSION_USER, validUser.getId());
                        session.setAttribute(SESSION_AUTHORIZED, true);

                        /*
                         * A grace period means the stored password no longer meets the password
                         * requirements (or has expired). Mark the session so MirthServlet can
                         * confine it to changing that password, if the server is configured to.
                         */
                        if (loginStatus.getStatus() == LoginStatus.Status.SUCCESS_GRACE_PERIOD) {
                            session.setAttribute(SESSION_GRACE_RESTRICTED, true);
                        } else {
                            session.removeAttribute(SESSION_GRACE_RESTRICTED);
                        }

                        // set the user status to logged in in the database
                        userController.loginUser(validUser);

                        // add the user's session to to session map
                        UserSessionCache.getInstance().registerSessionForUser(session, validUser);
                    }
                }

                // Manually audit the Login event with the username since the user ID has not been stored to the session yet
                ServerEvent event = new ServerEvent(configurationController.getServerId(), operation.getDisplayName());
                if (validUser != null) {
                    event.setUserId(validUser.getId());
                }
                event.setIpAddress(getRequestIpAddress());
                event.setLevel(Level.INFORMATION);

                // Set the outcome to the result of the login attempt
                event.setOutcome(((loginStatus.getStatus() == LoginStatus.Status.SUCCESS) || (loginStatus.getStatus() == LoginStatus.Status.SUCCESS_GRACE_PERIOD)) ? Outcome.SUCCESS : Outcome.FAILURE);

                Map<String, String> attributes = new HashMap<String, String>();
                attributes.put("username", username);
                event.setAttributes(attributes);

                eventController.dispatchEvent(event);

                /*
                 * Raise a distinct event when the login was allowed but the password no longer
                 * meets requirements. Because stored passwords are hashed there is no way to audit
                 * which accounts are affected, so this is the only way an administrator can find
                 * them. It is dispatched here rather than in authorizeUser because that method also
                 * runs on every Basic auth REST request, which would flood the event table. Skipped
                 * when the first leg of a two-leg MFA login already raised it for this attempt.
                 */
                if (loginStatus.getStatus() == LoginStatus.Status.SUCCESS_GRACE_PERIOD && !pendingGraceAlreadyReported) {
                    dispatchPasswordRequirementsEvent(username, validUser != null ? validUser.getId() : null, loginStatus.getMessage());
                }
            }
        } catch (Exception e) {
            throw new MirthApiException(e);
        }

        if (loginStatus.getStatus() != Status.SUCCESS && loginStatus.getStatus() != Status.SUCCESS_GRACE_PERIOD) {
            throw new MirthApiException(Response.status(Response.Status.UNAUTHORIZED).entity(loginStatus).build());
        }

        return loginStatus;
    }

    private void dispatchPasswordRequirementsEvent(String username, Integer userId, String details) {
        ServerEvent passwordEvent = new ServerEvent(configurationController.getServerId(), "Password does not meet requirements");
        if (userId != null) {
            passwordEvent.setUserId(userId);
        }
        passwordEvent.setIpAddress(getRequestIpAddress());
        passwordEvent.setLevel(Level.INFORMATION);
        passwordEvent.setOutcome(Outcome.SUCCESS);

        Map<String, String> passwordAttributes = new HashMap<String, String>();
        passwordAttributes.put("username", username);
        passwordAttributes.put("details", details);
        passwordEvent.setAttributes(passwordAttributes);

        eventController.dispatchEvent(passwordEvent);
    }

    @Override
    @DontCheckAuthorized
    public void logout() {
        // Audit the logout request but don't block it
        isUserAuthorized();

        HttpSession session = request.getSession();

        // save the session id before removing them from the session
        Integer userId = (Integer) session.getAttribute(SESSION_USER);

        // remove the sessions attributes
        session.removeAttribute(SESSION_USER);
        session.removeAttribute(SESSION_AUTHORIZED);

        // invalidate the current sessions
        session.invalidate();

        // set the user status to logged out in the database
        User user = new User();
        user.setId(userId);

        try {
            userController.logoutUser(user);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }
    
    @Override
    @DontCheckAuthorized
    public void inactivityLogout() {
    	logout();
    }

    @Override
    public void createUser(User user) {
    	if (StringUtils.isBlank(user.getUsername())) {
    		throw new MirthApiException(Response.status(Response.Status.BAD_REQUEST).entity("username cannot be blank.").build());
    	}

        try {
            userController.updateUser(user);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @DontCheckAuthorized
    public List<User> getAllUsers() {
        try {
            if (!isUserAuthorized()) {
                List<User> users = new ArrayList<User>();
                users.add(userController.getUser(getCurrentUserId(), null));
                return users;
            }
            return userController.getAllUsers();
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @DontCheckAuthorized
    public User getUser(String userIdOrName) {
        parameterMap.put("userIdOrName", userIdOrName);

        try {
            String str = userIdOrName;
            Integer userId = null;
            User user = null;

            try {
                userId = Integer.parseInt(str);
                user = userController.getUser(userId, null);
            } catch (NumberFormatException e) {
            }

            if (user != null) {
                if (!isUserAuthorized() && !isCurrentUser(userId)) {
                    throw new MirthApiException(Response.Status.FORBIDDEN);
                }
                return user;
            }

            // Try to query by name instead
            user = userController.getUser(null, str);

            if (user != null) {
                userId = user.getId();
                if (!isUserAuthorized() && !isCurrentUser(userId)) {
                    throw new MirthApiException(Response.Status.FORBIDDEN);
                }
                return user;
            }

            if (!isUserAuthorized()) {
                throw new MirthApiException(Response.Status.FORBIDDEN);
            }
            throw new MirthApiException(Response.Status.NOT_FOUND);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    public User getCurrentUser() {
        try {
            return userController.getUser(getCurrentUserId(), null);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId
    public void updateUser(Integer userId, User user) {
    	if (StringUtils.isBlank(user.getUsername())) {
    		throw new MirthApiException(Response.status(Response.Status.BAD_REQUEST).entity("username cannot be blank.").build());
    	}
    	
        try {
            userController.updateUser(user);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    public List<String> checkUserPassword(String plainPassword) {
        try {
            return userController.checkOrUpdateUserPassword(null, plainPassword);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId
    public List<String> updateUserPassword(Integer userId, String plainPassword) {
        try {
            List<String> responses = userController.checkOrUpdateUserPassword(userId, plainPassword);

            /*
             * The password now meets requirements, so lift any restriction placed on this session
             * at login. The database grace period is cleared by checkOrUpdateUserPassword, but the
             * session flag is separate state and would otherwise persist for the life of the
             * session, leaving the user unable to do anything after a successful change.
             */
            if (CollectionUtils.isEmpty(responses) && isCurrentUser(userId)) {
                request.getSession().removeAttribute(SESSION_GRACE_RESTRICTED);
            }

            return responses;
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    public void removeUser(Integer userId) {
        try {
            userController.removeUser(userId, getCurrentUserId());
            UserSessionCache.getInstance().invalidateAllSessionsForUser(userId);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    public boolean isUserLoggedIn(Integer userId) {
        try {
            return userController.isUserLoggedIn(userId);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId(auditCurrentUser = false)
    public Properties getUserPreferences(Integer userId, Set<String> names) {
        try {
            return userController.getUserPreferences(userId, names);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId(auditCurrentUser = false)
    public String getUserPreference(Integer userId, String name) {
        try {
            return userController.getUserPreference(userId, name);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId(auditCurrentUser = false)
    public void setUserPreferences(Integer userId, Properties properties) {
        try {
            userController.setUserPreferences(userId, properties);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId(auditCurrentUser = false)
    public void setUserPreference(Integer userId, String name, String value) {
        try {
            userController.setUserPreference(userId, name, value);
        } catch (ControllerException e) {
            throw new MirthApiException(e);
        }
    }

    @Override
    @CheckAuthorizedUserId(auditCurrentUser = false)
    public void setUserNotificationAcknowledged(Integer userId) throws ClientException {
    	// This will dispatch an event because the auditAuthorizationRequest() will be called 
    }
}