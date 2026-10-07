/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 * 
 * http://www.mirthcorp.com
 * 
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.session.SqlSession;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mirth.commons.encryption.Digester;
import com.mirth.commons.encryption.EncryptionException;
import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.model.Credentials;
import com.mirth.connect.model.ExtendedLoginStatus;
import com.mirth.connect.model.LoginStatus;
import com.mirth.connect.model.LoginStatus.Status;
import com.mirth.connect.model.LoginStrike;
import com.mirth.connect.model.PasswordRequirements;
import com.mirth.connect.model.User;
import com.mirth.connect.server.ExtensionLoader;
import com.mirth.connect.server.mybatis.KeyValuePair;
import com.mirth.connect.server.util.DatabaseUtil;
import com.mirth.connect.server.util.LoginRequirementsChecker;
import com.mirth.connect.server.util.PasswordRequirementsChecker;
import com.mirth.connect.server.util.Pre22PasswordChecker;
import com.mirth.connect.server.util.SqlConfig;
import com.mirth.connect.server.util.StatementLock;

public class DefaultUserController extends UserController {
    public static final String VACUUM_LOCK_PERSON_STATEMENT_ID = "User.vacuumPersonTable";
    public static final String VACUUM_LOCK_PREFERENCES_STATEMENT_ID = "User.vacuumPersonPreferencesTable";
    private static final String INCORRECT_CREDENTIALS_MESSAGE = "Incorrect username or password.";
    private static final String PASSWORD_NOT_HASHED_MESSAGE = "The new password could not be hashed. The existing password is unchanged.";
    private static final String PASSWORD_NOT_STORED_MESSAGE = "The new password could not be saved. The existing password is unchanged.";
    private Logger logger = LogManager.getLogger(this.getClass());
    private ExtensionController extensionController = null;

    private static UserController instance = null;

    public DefaultUserController() {

    }

    public static UserController create() {
        synchronized (DefaultUserController.class) {
            if (instance == null) {
                instance = ExtensionLoader.getInstance().getControllerInstance(UserController.class);

                if (instance == null) {
                    instance = new DefaultUserController();
                }
            }

            return instance;
        }
    }

    public void resetUserStatus() {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            SqlConfig.getInstance().getSqlSessionManager().update("User.resetUserStatus");
        } catch (PersistenceException e) {
            logger.error("Could not reset user status.");
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public List<User> getAllUsers() throws ControllerException {
        logger.debug("getting all users");

        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            return SqlConfig.getInstance().getReadOnlySqlSessionManager().selectList("User.getUser");
        } catch (PersistenceException e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public User getUser(Integer userId, String userName) throws ControllerException {
        logger.debug("getting user: " + userId);

        if (userId == null && userName == null) {
            throw new ControllerException("Error getting user: Both user ID and user name cannot be null.");
        }

        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            User user = new User();
            user.setId(userId);
            user.setUsername(userName);
            return SqlConfig.getInstance().getReadOnlySqlSessionManager().selectOne("User.getUser", user);
        } catch (PersistenceException e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public synchronized void updateUser(User user) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            User existingUserByName = getUser(null, user.getUsername());

            if (user.getId() == null) {
                if (existingUserByName != null) {
                    throw new ControllerException("Error adding user: username must be unique");
                }

                logger.debug("adding user: " + user);
                SqlConfig.getInstance().getSqlSessionManager().insert("User.insertUser", getUserMap(user));
            } else {
                if (existingUserByName != null && !user.getId().equals(existingUserByName.getId())) {
                    throw new ControllerException("Error updating user: username must be unique");
                }

                User existingUserById = getUser(user.getId(), null);
                if (existingUserById == null) {
                    throw new ControllerException("Error updating user: No user found with ID " + user.getId());
                }
                String currentUsername = existingUserById.getUsername();

                logger.debug("updating user: " + user);
                SqlConfig.getInstance().getSqlSessionManager().update("User.updateUser", getUserMap(user));

                // Notify the authorization controller if the username changed
                if (!StringUtils.equals(currentUsername, user.getUsername())) {
                    ControllerFactory.getFactory().createAuthorizationController().usernameChanged(currentUsername, user.getUsername());
                }
            }
        } catch (PersistenceException e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public List<String> checkOrUpdateUserPassword(Integer userId, String plainPassword) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            Digester digester = ControllerFactory.getFactory().createConfigurationController().getDigester();
            PasswordRequirements passwordRequirements = ControllerFactory.getFactory().createConfigurationController().getPasswordRequirements();
            List<String> responses = PasswordRequirementsChecker.getInstance().doesPasswordMeetRequirements(userId, plainPassword, passwordRequirements);
            if (responses != null) {
                return responses;
            }

            /*
             * If no userId was passed in, stop here and don't try to add the password.
             */
            if (userId == null) {
                return null;
            }

            logger.debug("updating password for user id: " + userId);

            /*
             * Compute the new hash before anything is written. If hashing fails (for example the
             * JVM cannot supply a salt generator), nothing has been pruned and the existing
             * password is still stored. See IRT-2628.
             */
            String hashedPassword;
            try {
                hashedPassword = digester.digest(plainPassword);
            } catch (EncryptionException e) {
                throw new ControllerException(PASSWORD_NOT_HASHED_MESSAGE, e);
            }

            Calendar pruneDate = PasswordRequirementsChecker.getInstance().getLastExpirationDate(passwordRequirements);

            Map<String, Object> userPasswordMap = new HashMap<String, Object>();
            userPasswordMap.put("id", userId);
            userPasswordMap.put("password", hashedPassword);
            userPasswordMap.put("passwordDate", Calendar.getInstance());

            /*
             * Prune, insert and clear the grace period in one transaction, so that a failure at
             * any step leaves the existing password stored and usable. The prune runs before the
             * insert: pruning afterwards could delete the new row on databases whose timestamps
             * have no fractional seconds. A failed prune fails the change instead of being
             * ignored. See IRT-2628.
             */
            SqlSession session = null;
            try {
                session = SqlConfig.getInstance().getSqlSessionManager().openSession(false);

                // If a null prune date is returned, do not prune
                if (pruneDate != null) {
                    Map<String, Object> userDateMap = new HashMap<String, Object>();
                    userDateMap.put("id", userId);
                    userDateMap.put("pruneDate", pruneDate);
                    session.delete("User.prunePasswords", userDateMap);
                }

                session.insert("User.updateUserPassword", userPasswordMap);
                session.update("User.clearGracePeriod", userId);
                session.commit();
            } catch (Exception e) {
                if (session != null) {
                    try {
                        session.rollback(true);
                    } catch (Exception rollbackException) {
                        e.addSuppressed(rollbackException);
                    }
                }
                throw new ControllerException(PASSWORD_NOT_STORED_MESSAGE, e);
            } finally {
                if (session != null) {
                    session.close();
                }
            }

            return null;
        } catch (PersistenceException e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public synchronized void removeUser(Integer userId, Integer currentUserId) throws ControllerException {
        logger.debug("removing user: " + userId);

        if (userId == null) {
            throw new ControllerException("Error removing user: User Id cannot be null");
        }

        if (userId.equals(currentUserId)) {
            throw new ControllerException("Error removing user: You cannot remove yourself");
        }

        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).writeLock();
        try {
            User user = new User();
            user.setId(userId);
            SqlConfig.getInstance().getSqlSessionManager().delete("User.deleteUser", user);

            if (DatabaseUtil.statementExists("User.vacuumPersonTable")) {
                vacuumPersonTable();
            }
        } catch (PersistenceException e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).writeUnlock();
        }
    }

    /**
     * When calling this method, a StatementLock writeLock should surround it
     */
    public void vacuumPersonTable() {
        SqlSession session = null;
        try {
            session = SqlConfig.getInstance().getSqlSessionManager().openSession(false);
            if (DatabaseUtil.statementExists("User.lockPersonTable")) {
                session.update("User.lockPersonTable");
            }
            session.update("User.vacuumPersonTable");
            session.commit();
        } catch (Exception e) {
            logger.error("Could not compress Person table", e);
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    /**
     * When calling this method, a StatementLock writeLock should surround it
     */
    public void vacuumPersonPreferencesTable() {
        SqlSession session = null;
        try {
            session = SqlConfig.getInstance().getSqlSessionManager().openSession(false);
            if (DatabaseUtil.statementExists("User.lockPersonPreferencesTable")) {
                session.update("User.lockPersonPreferencesTable");
            }
            session.update("User.vacuumPersonPreferencesTable");
            session.commit();
        } catch (Exception e) {
            logger.error("Could not compress Person Preference table", e);
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    public LoginStatus authorizeUser(String username, String plainPassword, String serverURL) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            // Invoke and return from the Authorization Plugin if one exists
            if (extensionController == null) {
                extensionController = ControllerFactory.getFactory().createExtensionController();
            }

            if (extensionController.getAuthorizationPlugin() != null) {
                LoginStatus loginStatus = extensionController.getAuthorizationPlugin().authorizeUser(username, plainPassword);

                /*
                 * A null return value indicates that the authorization plugin is disabled or is
                 * otherwise delegating control back to the UserController to perform
                 * authentication.
                 */
                if (loginStatus != null) {
                    return handleSecondaryAuthentication(StringUtils.defaultString(loginStatus.getUpdatedUsername(), username), loginStatus, null, serverURL);
                }
            }

            boolean authorized = false;
            Credentials credentials = null;
            LoginRequirementsChecker loginRequirementsChecker = null;
            PasswordRequirements passwordRequirements = ControllerFactory.getFactory().createConfigurationController().getPasswordRequirements();

            // Retrieve the matching User
            User validUser = getUser(null, username);

            if (validUser != null) {
                Digester digester = ControllerFactory.getFactory().createConfigurationController().getDigester();
                loginRequirementsChecker = new LoginRequirementsChecker(validUser);
                if (loginRequirementsChecker.isUserLockedOut()) {
                    if (passwordRequirements.getAllowUsernameEnumeration()) {
                        return new LoginStatus(LoginStatus.Status.FAIL_LOCKED_OUT, "User account \"" + username + "\" has been locked. You may attempt to login again in " + loginRequirementsChecker.getPrintableStrikeTimeRemaining() + ".");
                    } else {
                        return new LoginStatus(LoginStatus.Status.FAIL, INCORRECT_CREDENTIALS_MESSAGE);
                    }
                }

                loginRequirementsChecker.resetExpiredStrikes();

                // Validate the user credentials
                credentials = (Credentials) SqlConfig.getInstance().getReadOnlySqlSessionManager().selectOne("User.getLatestUserCredentials", validUser.getId());

                if (credentials != null) {
                    if (Pre22PasswordChecker.isPre22Hash(credentials.getPassword())) {
                        if (Pre22PasswordChecker.checkPassword(plainPassword, credentials.getPassword())) {
                            /*
                             * The pre-2.2 credential has been verified. Re-hashing it is an
                             * upgrade, not a condition of login, so a failure here must not lock
                             * the user out: the pre-2.2 credential stays stored and the re-hash is
                             * retried at the next login. The log line carries the user id only.
                             * See IRT-2628.
                             */
                            try {
                                checkOrUpdateUserPassword(validUser.getId(), plainPassword);
                            } catch (ControllerException | RuntimeException e) {
                                logger.error("Could not re-hash the pre-2.2 password for user id " + validUser.getId() + ". The login proceeds and the re-hash is retried at the next login.", e);
                            }
                            authorized = true;
                        }
                    } else {
                        authorized = digester.matches(plainPassword, credentials.getPassword());
                    }
                }
            }

            LoginStatus loginStatus = null;

            if (authorized) {
                // If password expiration is enabled, do checks now
                if (passwordRequirements.getExpiration() > 0) {
                    long passwordTime = credentials.getPasswordDate().getTimeInMillis();
                    long currentTime = System.currentTimeMillis();

                    // If the password is expired, do grace period checks
                    if (loginRequirementsChecker.isPasswordExpired(passwordTime, currentTime)) {
                        // Let 0 be infinite grace period, -1 be no grace period
                        if (passwordRequirements.getGracePeriod() == 0) {
                            loginStatus = new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, "Your password has expired. Please change your password now.");
                        } else if (passwordRequirements.getGracePeriod() > 0) {
                            // If there has never been a grace time, start it now
                            long gracePeriodStartTime;
                            if (validUser.getGracePeriodStart() == null) {
                                gracePeriodStartTime = currentTime;

                                Map<String, Object> gracePeriodMap = new HashMap<String, Object>();
                                gracePeriodMap.put("id", validUser.getId());
                                gracePeriodMap.put("gracePeriodStart", Calendar.getInstance());

                                SqlConfig.getInstance().getSqlSessionManager().update("User.startGracePeriod", gracePeriodMap);
                            } else {
                                gracePeriodStartTime = validUser.getGracePeriodStart().getTimeInMillis();
                            }

                            long graceTimeRemaining = loginRequirementsChecker.getGraceTimeRemaining(gracePeriodStartTime, currentTime);
                            if (graceTimeRemaining > 0) {
                                loginStatus = new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, "Your password has expired. You are required to change your password in the next " + loginRequirementsChecker.getPrintableGraceTimeRemaining(graceTimeRemaining) + ".");
                            }
                        }

                        // If there is no grace period or it has passed, FAIL_EXPIRED
                        if (loginStatus == null) {
                            loginStatus = new LoginStatus(LoginStatus.Status.FAIL_EXPIRED, "Your password has expired. Please contact an administrator to have your password reset.");
                        }

                        /*
                         * Reset the user's grace period if it isn't being used but one was
                         * previously set. This should only happen if a user is in a grace period
                         * before grace periods are disabled.
                         */
                        if ((passwordRequirements.getGracePeriod() <= 0) && (validUser.getGracePeriodStart() != null)) {
                            SqlConfig.getInstance().getSqlSessionManager().update("User.clearGracePeriod", validUser.getId());
                        }
                    }
                }
                // End of password expiration and grace period checks

                // If nothing failed (loginStatus != null), set SUCCESS now
                if (loginStatus == null) {
                    /*
                     * Password requirements are otherwise only applied when a password is set, so a
                     * password predating a policy change is never re-examined. Login is the one
                     * point where the server holds the plaintext and can evaluate it. See IRT-1791.
                     */
                    List<String> violations = null;
                    if (passwordRequirements.isEnforceAtLogin()) {
                        violations = getStoredPasswordViolations(plainPassword, passwordRequirements);
                    }

                    if (CollectionUtils.isNotEmpty(violations)) {
                        loginStatus = new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, buildRequirementsMessage(violations));
                    } else {
                        loginStatus = new LoginStatus(LoginStatus.Status.SUCCESS, "");

                        // Clear the user's grace period if one exists
                        if (validUser.getGracePeriodStart() != null) {
                            SqlConfig.getInstance().getSqlSessionManager().update("User.clearGracePeriod", validUser.getId());
                        }
                    }
                }
            } else {
                LoginStatus.Status status = LoginStatus.Status.FAIL;
                String failMessage = INCORRECT_CREDENTIALS_MESSAGE;

                if (loginRequirementsChecker != null) {
                    loginRequirementsChecker.incrementStrikes();

                    if (loginRequirementsChecker.isLockoutEnabled()) {
                        if (passwordRequirements.getAllowUsernameEnumeration()) {
                            return new LoginStatus(LoginStatus.Status.FAIL_LOCKED_OUT, "User account \"" + username + "\" has been locked. You may attempt to login again in " + loginRequirementsChecker.getPrintableStrikeTimeRemaining() + ".");
                        } else {
                            return new LoginStatus(LoginStatus.Status.FAIL, INCORRECT_CREDENTIALS_MESSAGE);
                        }
                    }
                }

                loginStatus = new LoginStatus(status, failMessage);
            }

            return handleSecondaryAuthentication(username, loginStatus, loginRequirementsChecker, serverURL);
        } catch (Exception e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    /**
     * Evaluates an already-stored password against the current requirements. Returns the list of
     * violations, or null if the password still meets them.
     * <p>
     * A null user id is passed deliberately. The checker runs its reuse-history checks when given a
     * real id and either reuse policy is enabled, and at login the user's current password is by
     * definition in their own credential history — so a real id would report the password as reused
     * on every login, a violation the user cannot act on. Passing null is the checker's documented
     * way to skip those checks, and it also keeps this call free of database access, which matters
     * because authorizeUser runs on every Basic auth REST request.
     */
    protected List<String> getStoredPasswordViolations(String plainPassword, PasswordRequirements passwordRequirements) {
        return PasswordRequirementsChecker.getInstance().doesPasswordMeetRequirements(null, plainPassword, passwordRequirements);
    }

    /**
     * Formats requirement violations the way the clients already render them for the set-password
     * path: a header followed by one bullet per violation.
     */
    public static String buildRequirementsMessage(List<String> violations) {
        StringBuilder builder = new StringBuilder("Your password no longer meets the password requirements. Please change it now:");

        for (String violation : violations) {
            builder.append("\n - ").append(violation);
        }

        return builder.toString();
    }

    public boolean checkPassword(String plainPassword, String encryptedPassword) {
        Digester digester = ControllerFactory.getFactory().createConfigurationController().getDigester();
        return digester.matches(plainPassword, encryptedPassword);
    }

    public void loginUser(User user) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            Map<String, Object> params = new HashMap<String, Object>();
            params.put("id", user.getId());
            params.put("lastLogin", Calendar.getInstance());

            SqlConfig.getInstance().getSqlSessionManager().update("User.loginUser", params);
        } catch (Exception e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public void logoutUser(User user) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            SqlConfig.getInstance().getSqlSessionManager().update("User.logoutUser", user.getId());
        } catch (Exception e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    public boolean isUserLoggedIn(Integer userId) throws ControllerException {
        StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readLock();
        try {
            return (Boolean) SqlConfig.getInstance().getReadOnlySqlSessionManager().selectOne("User.isUserLoggedIn", userId);
        } catch (Exception e) {
            throw new ControllerException(e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PERSON_STATEMENT_ID).readUnlock();
        }
    }

    private Map<String, Object> getUserMap(User user) {
        Map<String, Object> parameterMap = new HashMap<String, Object>();

        if (user.getId() != null) {
            parameterMap.put("id", user.getId());
        }

        parameterMap.put("username", user.getUsername());
        parameterMap.put("firstName", user.getFirstName());
        parameterMap.put("lastName", user.getLastName());
        parameterMap.put("organization", user.getOrganization());
        parameterMap.put("industry", user.getIndustry());
        parameterMap.put("email", user.getEmail());
        parameterMap.put("phoneNumber", user.getPhoneNumber());
        parameterMap.put("description", user.getDescription());
        parameterMap.put("country",user.getCountry());
        parameterMap.put("stateTerritory",user.getStateTerritory());
        parameterMap.put("role",user.getRole());
        parameterMap.put("userConsent", user.getUserConsent());
        return parameterMap;
    }

    @Override
    public List<Credentials> getUserCredentials(Integer userId) throws ControllerException {
        try {
            return SqlConfig.getInstance().getReadOnlySqlSessionManager().selectList("User.getUserCredentials", userId);
        } catch (Exception e) {
            throw new ControllerException(e);
        }
    }

    @Override
    public LoginStrike incrementStrikes(Integer userId) throws ControllerException {
        try {
            SqlConfig.getInstance().getSqlSessionManager().update("User.incrementStrikes", userId);

            User updatedUser = getUser(userId, null);
            if (updatedUser != null) {
                return new LoginStrike(updatedUser.getStrikeCount() != null ? updatedUser.getStrikeCount() : 0, updatedUser.getLastStrikeTime());
            }
            return null;
        } catch (Exception e) {
            throw new ControllerException(e);
        }
    }

    @Override
    public LoginStrike resetStrikes(Integer userId) throws ControllerException {
        try {
            SqlConfig.getInstance().getSqlSessionManager().update("User.resetStrikes", userId);

            User updatedUser = getUser(userId, null);
            if (updatedUser != null) {
                return new LoginStrike(updatedUser.getStrikeCount() != null ? updatedUser.getStrikeCount() : 0, updatedUser.getLastStrikeTime());
            }
            return null;
        } catch (Exception e) {
            throw new ControllerException(e);
        }
    }

    @Override
    public void setUserPreferences(Integer userId, Properties properties) throws ControllerException {
        for (String property : properties.stringPropertyNames()) {
            setUserPreference(userId, property, properties.getProperty(property));
        }
    }

    @Override
    public void setUserPreference(Integer userId, String name, String value) {
        logger.debug("storing preference: user id=" + userId + ", name=" + name);

        StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).writeLock();
        try {
            Map<String, Object> parameterMap = new HashMap<String, Object>();
            parameterMap.put("person_id", userId);
            parameterMap.put("name", name);
            parameterMap.put("value", value);

            if (getUserPreference(userId, name) == null) {
                SqlConfig.getInstance().getSqlSessionManager().insert("User.insertPreference", parameterMap);
            } else {
                SqlConfig.getInstance().getSqlSessionManager().insert("User.updatePreference", parameterMap);
            }

            if (DatabaseUtil.statementExists("User.vacuumPersonPreferencesTable")) {
                vacuumPersonPreferencesTable();
            }
        } catch (Exception e) {
            logger.error("Could not store preference: user id=" + userId + ", name=" + name, e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).writeUnlock();
        }
    }

    @Override
    public Properties getUserPreferences(Integer userId, Set<String> names) {
        logger.debug("retrieving preferences: user id=" + userId);
        Properties properties = new Properties();

        StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readLock();
        try {
            List<KeyValuePair> result = SqlConfig.getInstance().getReadOnlySqlSessionManager().selectList("User.selectPreferencesForUser", userId);

            for (KeyValuePair pair : result) {
                if (CollectionUtils.isEmpty(names) || names.contains(pair.getKey())) {
                    properties.setProperty(pair.getKey(), StringUtils.defaultString(pair.getValue()));
                }
            }
        } catch (Exception e) {
            logger.error("Could not retrieve preferences: user id=" + userId, e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readUnlock();
        }

        return properties;
    }

    @Override
    public String getUserPreference(Integer userId, String name) {
        logger.debug("retrieving preference: user id=" + userId + ", name=" + name);

        StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readLock();
        try {
            Map<String, Object> parameterMap = new HashMap<String, Object>();
            parameterMap.put("person_id", userId);
            parameterMap.put("name", name);
            return (String) SqlConfig.getInstance().getReadOnlySqlSessionManager().selectOne("User.selectPreference", parameterMap);
        } catch (Exception e) {
            logger.warn("Could not retrieve preference: user id=" + userId + ", name=" + name, e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readUnlock();
        }

        return null;
    }

    public void removePreferencesForUser(int id) {
        logger.debug("deleting all preferences: user id=" + id);

        StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readLock();
        try {
            Map<String, Object> parameterMap = new HashMap<String, Object>();
            parameterMap.put("person_id", id);
            SqlConfig.getInstance().getSqlSessionManager().delete("User.deletePreference", parameterMap);
        } catch (Exception e) {
            logger.error("Could not delete preferences: user id=" + id);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readUnlock();
        }
    }

    @Override
    public void removePreference(int id, String name) {
        logger.debug("deleting preference: user id=" + id + ", name=" + name);

        StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readLock();
        try {
            Map<String, Object> parameterMap = new HashMap<String, Object>();
            parameterMap.put("category", id);
            parameterMap.put("name", name);
            SqlConfig.getInstance().getSqlSessionManager().delete("User.deletePreference", parameterMap);
        } catch (Exception e) {
            logger.error("Could not delete preference: user id=" + id + ", name=" + name, e);
        } finally {
            StatementLock.getInstance(VACUUM_LOCK_PREFERENCES_STATEMENT_ID).readUnlock();
        }
    }

    private LoginStatus handleSecondaryAuthentication(String username, LoginStatus loginStatus, LoginRequirementsChecker loginRequirementsChecker, String serverURL) {
        if (loginStatus != null && extensionController.getMultiFactorAuthenticationPlugin() != null && (loginStatus.getStatus() == Status.SUCCESS || loginStatus.getStatus() == Status.SUCCESS_GRACE_PERIOD)) {
            LoginStatus priorStatus = loginStatus;
            loginStatus = extensionController.getMultiFactorAuthenticationPlugin().authenticate(username, loginStatus, serverURL);

            /*
             * The plugin returns its own status rather than modifying the one it was given, so a
             * grace period established above would be dropped for anyone using multi-factor auth.
             * Restore it only when the plugin has finished and simply passed the login through: an
             * ExtendedLoginStatus means it is mid-flow and is driving the client itself.
             */
            if (priorStatus.getStatus() == Status.SUCCESS_GRACE_PERIOD && loginStatus != null) {
                if (loginStatus.getStatus() == Status.SUCCESS && !(loginStatus instanceof ExtendedLoginStatus)) {
                    loginStatus = new LoginStatus(Status.SUCCESS_GRACE_PERIOD, priorStatus.getMessage(), loginStatus.getUpdatedUsername());
                } else if (loginStatus instanceof ExtendedLoginStatus) {
                    /*
                     * Two-leg MFA: this request only reaches the challenge stage, not a completed
                     * login, and the second leg never sees the plaintext password to re-derive the
                     * verdict. Carry it forward on the challenge itself so the servlet can stash it
                     * in the session and restore it once the second leg completes. See IRT-1802.
                     */
                    loginStatus = new ExtendedLoginStatus((ExtendedLoginStatus) loginStatus, priorStatus.getMessage());
                }
            }
        }

        // Only reset strikes if the final status is successful 
        if (loginStatus.getStatus() == Status.SUCCESS || loginStatus.getStatus() == Status.SUCCESS_GRACE_PERIOD) {
            if (loginRequirementsChecker == null) {
                try {
                    loginRequirementsChecker = new LoginRequirementsChecker(getUser(null, username));
                } catch (ControllerException e) {
                    logger.warn("Unable to reset strikes for user \"" + username + "\": Could not find user.", e);
                }
            }

            if (loginRequirementsChecker != null) {
                loginRequirementsChecker.resetStrikes();
            }
        }

        return loginStatus;
    }
}
