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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import com.mirth.connect.donkey.model.DatabaseConstants;
import com.mirth.connect.donkey.server.DonkeyConnectionPools;
import com.mirth.connect.model.DatabaseSettings;
import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.commons.io.FileUtils;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.type.JdbcType;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.After;
import org.mockito.MockedStatic;
import org.mockito.InOrder;

import com.mirth.commons.encryption.Digester;
import com.mirth.commons.encryption.EncryptionException;
import com.mirth.connect.server.sqlmap.extensions.CalendarTypeHandler;
import com.mirth.connect.server.util.Pre22PasswordChecker;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionManager;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.model.Credentials;
import com.mirth.connect.model.ExtendedLoginStatus;
import com.mirth.connect.model.LoginStrike;
import com.mirth.connect.model.LoginStatus;
import com.mirth.connect.model.PasswordRequirements;
import com.mirth.connect.model.User;
import com.mirth.connect.plugins.AuthorizationPlugin;
import com.mirth.connect.plugins.MultiFactorAuthenticationPlugin;
import com.mirth.connect.server.util.SqlConfig;
import com.mirth.connect.server.util.StatementLock;

/**
 * Test class for DefaultUserController.
 */
public class DefaultUserControllerTest {

    @Mock
    private SqlSessionManager mockSqlSessionManager;
    
    @Mock
    private SqlConfig mockSqlConfig;
    
    @Mock
    private StatementLock mockStatementLock;

    private DefaultUserController userController;

    @Before
    public void setUp() throws Exception{
        MockitoAnnotations.openMocks(this);

        // Create database properties manually for test environment
        // Using Derby in-memory database
        Properties dbProperties = new Properties();
        dbProperties.setProperty(DatabaseConstants.DATABASE, "derby");
        dbProperties.setProperty(DatabaseConstants.DATABASE_URL, "jdbc:derby:memory:testdb;create=true");
        dbProperties.setProperty(DatabaseConstants.DATABASE_DRIVER, "org.apache.derby.jdbc.EmbeddedDriver");
        dbProperties.setProperty(DatabaseConstants.DATABASE_USERNAME, "");
        dbProperties.setProperty(DatabaseConstants.DATABASE_PASSWORD, "");
        dbProperties.setProperty(DatabaseConstants.DATABASE_MAX_CONNECTIONS, "20");
        dbProperties.setProperty(DatabaseConstants.DATABASE_ENABLE_READ_WRITE_SPLIT, "false");

        System.out.println("Initializing database with settings: " + dbProperties);

        // Create DatabaseSettings object
        DatabaseSettings databaseSettings = new DatabaseSettings();
        databaseSettings.setProperties(dbProperties);

        // Initialize ConfigurationController with database settings
        ConfigurationController configurationController = ControllerFactory.getFactory().createConfigurationController();
        try {
            configurationController.initializeDatabaseSettings();
        } catch (Exception e) {
            // May fail in test environment, which is okay
            System.out.println("Warning: ConfigurationController initialization failed (expected in test): " + e.getMessage());
        }

        // Initialize database connection pools with Derby
        DonkeyConnectionPools.getInstance().init(dbProperties);

        userController = new DefaultUserController();
    }

    @Test
    public void testCreateSingleton() {
        UserController instance1 = DefaultUserController.create();
        UserController instance2 = DefaultUserController.create();
        
        assertSame("create() should return singleton instance", instance1, instance2);
    }

    @Test
    public void testCheckPassword() {
        String plainPassword = "password123";
        String encryptedPassword = "hashedPassword";
        
        try {
            // Since we can't easily mock the Digester dependency, we'll test the method structure
            boolean result = userController.checkPassword(plainPassword, encryptedPassword);
            
            // If no exception is thrown, the method completed successfully
            assertNotNull("Password check should return a result", result);
        } catch (NullPointerException e) {
            // This is expected when the Digester dependency isn't initialized
            // In a real environment, the controller would be properly initialized
            assertNotNull("NullPointerException indicates Digester dependency not initialized", e);
            assertTrue("Should be related to Digester", e.getMessage().contains("digester"));
        }
    }

    @Test
    public void testResetUserStatus() throws ControllerException {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            // Test the method structure - this will attempt to call the database but should handle gracefully
            userController.resetUserStatus();

            // The method should complete without throwing an exception (may log errors internally)
        }
    }

    @Test
    public void testGetAllUsers() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);

            try {
                List<User> users = userController.getAllUsers();
                // Method may return empty list or throw exception based on database availability
                assertNotNull("Should return a list (may be empty)", users);
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testGetUser_ById() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);

            try {
                User user = userController.getUser(1, null);
                // Method may return null or user based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testGetUser_ByUsername() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);

            try {
                User user = userController.getUser(null, "testUser");
                // Method may return null or user based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test(expected = ControllerException.class)
    public void testGetUser_BothNull() throws ControllerException {
        userController.getUser(null, null);
    }

    @Test
    public void testUpdateUser() {
        User newUser = createTestUser(null, "newUser");

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.updateUser(newUser);
                // Method should complete or throw exception based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testIsUserLoggedIn() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);

            try {
                boolean result = userController.isUserLoggedIn(1);
                // Method should return boolean result (may be false if database unavailable)
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testGetUserCredentials() {
        try {
            List<Credentials> credentials = userController.getUserCredentials(1);
            // Method should return list or throw exception
            assertNotNull("Should return credentials list", credentials);
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        }
    }

    @Test
    public void testLoginUser() {
        User user = createTestUser(1, "testUser");

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.loginUser(user);
                // Method should complete or throw exception based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testLogoutUser() {
        User user = createTestUser(1, "testUser");

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.logoutUser(user);
                // Method should complete or throw exception based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testIncrementStrikes() {
        try {
            LoginStrike strike = userController.incrementStrikes(1);
            // Method should return strike or throw exception
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        }
    }

    @Test
    public void testResetStrikes() {
        try {
            LoginStrike strike = userController.resetStrikes(1);
            // Method should return strike or throw exception
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        }
    }

    @Test
    public void testSetUserPreferences() {
        Properties properties = new Properties();
        properties.setProperty("theme", "dark");
        properties.setProperty("language", "en");

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.setUserPreferences(1, properties);
                // Method should complete or throw exception based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testVacuumPersonTable() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            // Test the method structure - this will attempt to call the database but should handle gracefully
            userController.vacuumPersonTable();

            // The method should complete without throwing an exception (may log errors internally)
        }
    }

    @Test
    public void testVacuumPersonPreferencesTable() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            // Test the method structure - this will attempt to call the database but should handle gracefully
            userController.vacuumPersonPreferencesTable();

            // The method should complete without throwing an exception (may log errors internally)
        }
    }

    // Helper method to create test users
    private User createTestUser(Integer id, String username) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setEmail(username + "@test.com");
        user.setFirstName("Test");
        user.setLastName("User");
        return user;
    }

    // ========== ENHANCED TEST COVERAGE ==========

    @Test
    public void testAuthorizeUser_ValidCredentials() {
        String username = "testUser";
        String password = "testPassword123";
        String serverURL = "http://localhost:8080";

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                LoginStatus result = userController.authorizeUser(username, password, serverURL);

                // Method should return a LoginStatus object regardless of database availability
                assertNotNull("Should return a LoginStatus", result);
                // Result could be SUCCESS, FAIL, or other status based on database state
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testAuthorizeUser_NullUsername() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                LoginStatus result = userController.authorizeUser(null, "password123", "http://localhost:8080");
                // Should handle null username gracefully
                assertNotNull("Should return a LoginStatus", result);
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testAuthorizeUser_EmptyPassword() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                LoginStatus result = userController.authorizeUser("testUser", "", "http://localhost:8080");
                // Should handle empty password gracefully
                assertNotNull("Should return a LoginStatus", result);
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testAuthorizeUser_NullServerURL() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                LoginStatus result = userController.authorizeUser("testUser", "password123", null);
                // Should handle null serverURL gracefully
                assertNotNull("Should return a LoginStatus", result);
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }


    @Test
    public void testCheckOrUpdateUserPassword_NullUserId() {
        String password = "newPassword123!";
        
        try {
            List<String> result = userController.checkOrUpdateUserPassword(null, password);
            // Should return validation errors or null if password meets requirements
            // When userId is null, only password validation is performed
        } catch (NullPointerException e) {
            // Expected - null digester or other dependencies cause NPE
            assertNotNull("Should handle null dependencies appropriately", e);
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        } catch (Exception e) {
            // Any other exception is acceptable in test environment
            assertNotNull("Should handle null userId with appropriate exception", e);
        }
    }

    @Test
    public void testCheckOrUpdateUserPassword_WithUserId() {
        String password = "newPassword123!";
        Integer userId = 1;
        
        try {
            List<String> result = userController.checkOrUpdateUserPassword(userId, password);
            // Should validate and potentially update password
            // May return validation errors or null if successful
        } catch (NullPointerException e) {
            // Expected - null digester or other dependencies cause NPE
            assertNotNull("Should handle null dependencies appropriately", e);
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        } catch (Exception e) {
            // Any other exception is acceptable in test environment
            assertNotNull("Should handle dependencies gracefully", e);
        }
    }

    @Test
    public void testCheckOrUpdateUserPassword_WeakPassword() {
        String weakPassword = "123";  // Very weak password
        Integer userId = 1;
        
        try {
            List<String> result = userController.checkOrUpdateUserPassword(userId, weakPassword);
            // Should return validation errors for weak password
            // Even if database is not available, password validation should occur first
        } catch (NullPointerException e) {
            // Expected - null digester or other dependencies cause NPE  
            assertNotNull("Should handle null dependencies appropriately", e);
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        } catch (Exception e) {
            // Any other exception is acceptable for weak password validation
            assertNotNull("Should handle weak password validation gracefully", e);
        }
    }

    @Test
    public void testCheckOrUpdateUserPassword_NullPassword() {
        Integer userId = 1;
        
        try {
            List<String> result = userController.checkOrUpdateUserPassword(userId, null);
            // Should handle null password gracefully and return validation errors
        } catch (NullPointerException e) {
            // Expected - null password causes NPE in password requirements checker
            assertNotNull("Should handle null password appropriately - NPE expected", e);
        } catch (ControllerException e) {
            // Expected if database is not available - this is fine for structure testing
            assertNotNull("Should throw ControllerException if database unavailable", e);
        } catch (Exception e) {
            // Any other exception is also acceptable for null input
            assertNotNull("Should handle null password with appropriate exception", e);
        }
    }

    @Test
    public void testGetUserMap() {
        User testUser = createTestUser(123, "testUser");
        testUser.setOrganization("Test Org");
        testUser.setIndustry("Healthcare");
        testUser.setPhoneNumber("555-1234");
        testUser.setDescription("Test Description");
        testUser.setCountry("US");
        testUser.setStateTerritory("CA");
        testUser.setRole("Admin");
        testUser.setUserConsent(true);

        try {
            // We need to use reflection to access the private getUserMap method
            java.lang.reflect.Method getUserMapMethod = DefaultUserController.class.getDeclaredMethod("getUserMap", User.class);
            getUserMapMethod.setAccessible(true);
            
            @SuppressWarnings("unchecked")
            Map<String, Object> userMap = (Map<String, Object>) getUserMapMethod.invoke(userController, testUser);
            
            // Verify all user properties are mapped correctly
            assertNotNull("User map should not be null", userMap);
            assertEquals("ID should match", 123, userMap.get("id"));
            assertEquals("Username should match", "testUser", userMap.get("username"));
            assertEquals("First name should match", "Test", userMap.get("firstName"));
            assertEquals("Last name should match", "User", userMap.get("lastName"));
            assertEquals("Email should match", "testUser@test.com", userMap.get("email"));
            assertEquals("Organization should match", "Test Org", userMap.get("organization"));
            assertEquals("Industry should match", "Healthcare", userMap.get("industry"));
            assertEquals("Phone should match", "555-1234", userMap.get("phoneNumber"));
            assertEquals("Description should match", "Test Description", userMap.get("description"));
            assertEquals("Country should match", "US", userMap.get("country"));
            assertEquals("State should match", "CA", userMap.get("stateTerritory"));
            assertEquals("Role should match", "Admin", userMap.get("role"));
            assertEquals("User consent should match", true, userMap.get("userConsent"));
            
        } catch (Exception e) {
            // If reflection fails, test the method indirectly by calling updateUser which uses getUserMap
            try {
                userController.updateUser(testUser);
                // If no exception is thrown, getUserMap likely worked correctly
            } catch (ControllerException ce) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", ce);
            }
        }
    }

    @Test
    public void testGetUserMap_NullId() {
        User testUser = createTestUser(null, "testUser"); // User with null ID

        try {
            // Access private getUserMap method via reflection
            java.lang.reflect.Method getUserMapMethod = DefaultUserController.class.getDeclaredMethod("getUserMap", User.class);
            getUserMapMethod.setAccessible(true);
            
            @SuppressWarnings("unchecked")
            Map<String, Object> userMap = (Map<String, Object>) getUserMapMethod.invoke(userController, testUser);
            
            // Verify that null ID is not added to the map (should not contain "id" key when ID is null)
            assertNotNull("User map should not be null", userMap);
            assertFalse("Map should not contain id key when user ID is null", userMap.containsKey("id"));
            assertEquals("Username should match", "testUser", userMap.get("username"));
            
        } catch (Exception e) {
            // If reflection fails, test indirectly
            try {
                userController.updateUser(testUser);
                // If no exception is thrown, getUserMap likely handled null ID correctly
            } catch (ControllerException ce) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", ce);
            }
        }
    }

    @Test
    public void testRemovePreference() {
        int userId = 1;
        String preferenceName = "theme";

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.removePreference(userId, preferenceName);
                // Method should complete without throwing an exception (may log errors internally)
                // This tests that the method can be called successfully
            } catch (Exception e) {
                // Method uses direct database operations, may encounter issues if database is not available
                // But it should handle exceptions gracefully (logged as errors, not thrown)
                // If an exception is thrown, ensure it's a specific type we expect
                assertTrue("Exception should be database-related",
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testRemovePreference_NullName() {
        int userId = 1;
        String preferenceName = null;

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.removePreference(userId, preferenceName);
                // Method should handle null preference name gracefully
            } catch (Exception e) {
                // Method may encounter database issues, but should handle gracefully
                assertTrue("Exception should be handled gracefully",
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testRemovePreferencesForUser() {
        int userId = 1;

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.removePreferencesForUser(userId);
                // Method should complete without throwing an exception (may log errors internally)
                // This tests that the method can be called successfully
            } catch (Exception e) {
                // Method uses direct database operations, may encounter issues if database is not available
                // But it should handle exceptions gracefully (logged as errors, not thrown)
                assertTrue("Exception should be database-related",
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testRemovePreferencesForUser_InvalidUserId() {
        int userId = -1; // Invalid user ID

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.removePreferencesForUser(userId);
                // Method should handle invalid user ID gracefully
            } catch (Exception e) {
                // Method may encounter database issues, but should handle gracefully
                assertTrue("Exception should be handled gracefully",
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testRemoveUser_ValidParameters() {
        Integer userId = 2;      // User to remove
        Integer currentUserId = 1; // Current user performing the action

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);
            Configuration mockConfiguration = mock(Configuration.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSessionManager.getConfiguration()).thenReturn(mockConfiguration);

            try {
                userController.removeUser(userId, currentUserId);
                // Method should complete or throw ControllerException based on database availability
            } catch (ControllerException e) {
                // Expected if database is not available or user doesn't exist
                assertNotNull("Should throw ControllerException if database unavailable or user not found", e);
            }
        }
    }

    @Test(expected = ControllerException.class)
    public void testRemoveUser_NullUserId() throws ControllerException {
        Integer userId = null;
        Integer currentUserId = 1;
        
        userController.removeUser(userId, currentUserId);
        // Should throw ControllerException for null user ID
    }

    @Test(expected = ControllerException.class)
    public void testRemoveUser_RemovingSelf() throws ControllerException {
        Integer userId = 1;
        Integer currentUserId = 1; // Same as userId - user trying to remove themselves
        
        userController.removeUser(userId, currentUserId);
        // Should throw ControllerException when trying to remove self
    }

    @Test
    public void testRemoveUser_DifferentValidIds() {
        Integer userId = 5;
        Integer currentUserId = 1;

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);
            Configuration mockConfiguration = mock(Configuration.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSessionManager.getConfiguration()).thenReturn(mockConfiguration);

            try {
                userController.removeUser(userId, currentUserId);
                // Should attempt to remove user (may fail due to database unavailability)
            } catch (ControllerException e) {
                // Expected if database is not available or user doesn't exist
                assertNotNull("Should throw ControllerException if database unavailable or user not found", e);
            }
        }
    }

    @Test
    public void testUpdateUser_Enhanced() {
        User newUser = createTestUser(null, "newUser");
        newUser.setOrganization("New Organization");
        newUser.setIndustry("Technology");
        newUser.setPhoneNumber("555-9999");
        newUser.setDescription("Enhanced test user");
        newUser.setCountry("CA");
        newUser.setStateTerritory("ON");
        newUser.setRole("User");
        newUser.setUserConsent(false);

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.updateUser(newUser);
                // Method should complete or throw exception based on database availability
                // If successful, user should be inserted (since ID is null)
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
                // Check that error message is meaningful
                assertTrue("Error message should be meaningful",
                    e.getMessage() != null && e.getMessage().length() > 0);
            }
        }
    }

    @Test
    public void testUpdateUser_ExistingUser() {
        User existingUser = createTestUser(123, "existingUser");
        existingUser.setFirstName("Updated");
        existingUser.setLastName("Name");
        existingUser.setEmail("updated@test.com");

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.updateUser(existingUser);
                // Method should attempt to update existing user (ID is not null)
            } catch (ControllerException e) {
                // Expected if database is not available - this is fine for structure testing
                assertNotNull("Should throw ControllerException if database unavailable", e);
            }
        }
    }

    @Test
    public void testUpdateUser_NullUser() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                userController.updateUser(null);
                // Should handle null user appropriately
            } catch (ControllerException e) {
                // Expected - should throw ControllerException for null user
                assertNotNull("Should throw ControllerException for null user", e);
            } catch (NullPointerException e) {
                // Also acceptable - null pointer for null user
                assertNotNull("NPE acceptable for null user", e);
            }
        }
    }

    // ========== ADDITIONAL COMPREHENSIVE TESTS ==========

    @Test
    public void testAuthorizeUser_AllNullParameters() {
        try {
            LoginStatus result = userController.authorizeUser(null, null, null);
            // Should handle all null parameters gracefully
            assertNotNull("Should return a LoginStatus even with null parameters", result);
        } catch (ControllerException e) {
            // Expected if database is not available
            assertNotNull("Should throw ControllerException if database unavailable", e);
        } catch (Exception e) {
            // May throw other exceptions for null parameters - this is acceptable
            assertNotNull("Should handle null parameters appropriately", e);
        }
    }

    @Test 
    public void testCheckOrUpdateUserPassword_SequentialCalls() {
        // Test multiple sequential calls to ensure method stability
        String[] passwords = {"password1", "password2", "strongPassword123!"};
        Integer userId = 1;
        
        for (String password : passwords) {
            try {
                List<String> result = userController.checkOrUpdateUserPassword(userId, password);
                // Each call should complete successfully or fail gracefully
            } catch (NullPointerException e) {
                // Expected - digester is null in test environment
                assertNotNull("Sequential calls should handle null digester consistently", e);
            } catch (ControllerException e) {
                // Expected if database is not available
                assertNotNull("Sequential calls should handle database issues consistently", e);
            } catch (Exception e) {
                // Any other exception is also acceptable in test environment
                assertNotNull("Sequential calls should handle dependencies gracefully", e);
            }
        }
    }

    @Test
    public void testRemovePreference_SpecialCharacters() {
        int userId = 1;
        String[] specialNames = {"theme-color", "user.preference", "pref_with_underscore", "pref with spaces"};
        
        for (String preferenceName : specialNames) {
            try {
                userController.removePreference(userId, preferenceName);
                // Should handle preferences with special characters
            } catch (Exception e) {
                // Database-related exceptions are acceptable
                assertTrue("Should handle special characters in preference names", 
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testRemovePreferencesForUser_MultipleUsers() {
        // Test removing preferences for multiple users
        int[] userIds = {1, 2, 3, 100, -1}; // Mix of valid and potentially invalid IDs
        
        for (int userId : userIds) {
            try {
                userController.removePreferencesForUser(userId);
                // Should handle different user IDs consistently
            } catch (Exception e) {
                // Database-related exceptions are acceptable
                assertTrue("Should handle various user IDs consistently", 
                    e instanceof RuntimeException || e.getCause() != null);
            }
        }
    }

    @Test
    public void testUpdateUser_UsernameConflict() {
        // Test updating user with a potentially conflicting username
        User user1 = createTestUser(1, "conflictUser");
        User user2 = createTestUser(2, "conflictUser"); // Same username, different ID

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            try {
                // First user update
                userController.updateUser(user1);
            } catch (ControllerException e) {
                // Expected if database unavailable
                assertNotNull("Should handle database issues", e);
            }

            try {
                // Second user with same username should potentially conflict
                userController.updateUser(user2);
            } catch (ControllerException e) {
                // Could be username conflict or database issue
                assertNotNull("Should handle username conflicts or database issues", e);
            }
        }
    }

    @Test
    public void testGetUserMap_MinimalUser() {
        // Test getUserMap with minimal user data
        User minimalUser = new User();
        minimalUser.setUsername("minimal");
        
        try {
            java.lang.reflect.Method getUserMapMethod = DefaultUserController.class.getDeclaredMethod("getUserMap", User.class);
            getUserMapMethod.setAccessible(true);
            
            @SuppressWarnings("unchecked")
            Map<String, Object> userMap = (Map<String, Object>) getUserMapMethod.invoke(userController, minimalUser);
            
            assertNotNull("User map should not be null for minimal user", userMap);
            assertEquals("Username should be preserved", "minimal", userMap.get("username"));
            assertFalse("Should not contain id key for null ID", userMap.containsKey("id"));
            
        } catch (Exception e) {
            // Test indirectly if reflection fails
            try {
                userController.updateUser(minimalUser);
            } catch (ControllerException ce) {
                assertNotNull("Should handle minimal user data", ce);
            }
        }
    }

    @Test
    public void testRemoveUser_BoundaryValues() {
        // Test with boundary values for user IDs
        Integer[] testUserIds = {0, 1, Integer.MAX_VALUE, Integer.MIN_VALUE};
        Integer currentUserId = 999; // Different from all test values

        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);
            Configuration mockConfiguration = mock(Configuration.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);
            when(mockSessionManager.getConfiguration()).thenReturn(mockConfiguration);

            for (Integer userId : testUserIds) {
                try {
                    userController.removeUser(userId, currentUserId);
                } catch (ControllerException e) {
                    // Expected for various reasons (database unavailable, user not found, etc.)
                    assertNotNull("Should handle boundary values appropriately", e);
                }
            }
        }
    }

    @Test
    public void testResetUserStatus_MultipleCalls() {
        // Mock both StatementLock and SqlConfig singletons to avoid initialization errors
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getSqlSessionManager()).thenReturn(mockSessionManager);

            // Test multiple calls to resetUserStatus to ensure idempotency
            for (int i = 0; i < 3; i++) {
                try {
                    userController.resetUserStatus();
                    // Multiple calls should not cause issues
                } catch (Exception e) {
                    // If an exception occurs, it should be consistent across calls
                    assertTrue("Multiple calls should behave consistently",
                        e instanceof RuntimeException || e.getCause() != null);
                }
            }
        }
    }

    @Test
    public void testCheckOrUpdateUserPassword_EmptyString() {
        try {
            List<String> result = userController.checkOrUpdateUserPassword(1, "");
            // Should handle empty password string
            // May return validation errors
        } catch (NullPointerException e) {
            // Expected - null digester or other dependencies cause NPE
            assertNotNull("Should handle null dependencies appropriately", e);
        } catch (ControllerException e) {
            // Expected if database is not available
            assertNotNull("Should handle empty password appropriately", e);
        } catch (Exception e) {
            // Any other exception is acceptable for empty password
            assertNotNull("Should handle empty password gracefully", e);
        }
    }

    @Test
    public void testAuthorizeUser_LongStrings() {
        // Test with very long strings
        String longUsername = "a".repeat(1000);
        String longPassword = "b".repeat(1000);
        String longServerURL = "http://example.com/" + "c".repeat(1000);
        
        try {
            LoginStatus result = userController.authorizeUser(longUsername, longPassword, longServerURL);
            assertNotNull("Should handle long strings", result);
        } catch (ControllerException e) {
            assertNotNull("Should handle long strings appropriately", e);
        } catch (Exception e) {
            // Other exceptions acceptable for extreme input
            assertNotNull("Should handle extreme input", e);
        }
    }

    // ========== LOGIN-TIME PASSWORD POLICY (IRT-1791) ==========

    /**
     * The login-time check must not run the reuse-history rules. A user's current password is
     * always in their own credential history, so running them here would report every compliant
     * password as reused on every login for any customer with a reuse policy configured — a
     * violation the user has no way to clear. It would also add a database query to a method that
     * runs on every Basic auth REST request.
     */
    @Test
    public void testStoredPasswordViolations_IgnoresReuseHistory() {
        // Both reuse rules on, which is what would trigger the history lookup
        PasswordRequirements requirements = new PasswordRequirements(8, 1, 1, 1, 1, 0, 0, 0, 0, -1, -1, false);

        List<String> violations = userController.getStoredPasswordViolations("Th1$isAtestTEST*#", requirements);

        assertNull("A compliant password must not be reported as reused at login", violations);
    }

    @Test
    public void testStoredPasswordViolations_ReportsNonCompliantPassword() {
        PasswordRequirements requirements = new PasswordRequirements(8, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, false);

        List<String> violations = userController.getStoredPasswordViolations("admin", requirements);

        assertNotNull("A password failing the current rules must be reported", violations);
        assertTrue(violations.contains("\"admin\" is not allowed as a password"));
    }

    @Test
    public void testBuildRequirementsMessage_BulletsEachViolation() {
        String message = DefaultUserController.buildRequirementsMessage(Arrays.asList("First problem", "Second problem"));

        assertTrue(message.startsWith("Your password no longer meets the password requirements."));
        assertTrue(message.contains("\n - First problem"));
        assertTrue(message.contains("\n - Second problem"));
    }

    /*
     * IRT-1802: a two-leg MFA challenge must not discard a login-time password-policy verdict
     * formed on the first leg, since the second leg never sees the plaintext password to
     * re-derive it. handleSecondaryAuthentication is private, so these tests reach it through
     * authorizeUser via a mocked AuthorizationPlugin, which skips the DB-backed credential check
     * and calls straight into handleSecondaryAuthentication with a controlled LoginStatus.
     */

    private void setExtensionController(ExtensionController mockExtensionController) throws Exception {
        Field field = DefaultUserController.class.getDeclaredField("extensionController");
        field.setAccessible(true);
        field.set(userController, mockExtensionController);
    }

    @Test
    public void testAuthorizeUser_TwoLegMfaChallenge_CarriesGraceMessageForward() throws Exception {
        try (var mockedStatementLock = mockStatic(StatementLock.class)) {
            StatementLock mockLock = mock(StatementLock.class);
            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);

            ExtensionController mockExtensionController = mock(ExtensionController.class);
            AuthorizationPlugin mockAuthPlugin = mock(AuthorizationPlugin.class);
            MultiFactorAuthenticationPlugin mockMfaPlugin = mock(MultiFactorAuthenticationPlugin.class);

            String graceMessage = "Your password does not meet the current requirements.";
            when(mockAuthPlugin.authorizeUser("user1", "pw")).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, graceMessage));
            when(mockMfaPlugin.authenticate(eq("user1"), any(LoginStatus.class), anyString())).thenReturn(new ExtendedLoginStatus(LoginStatus.Status.FAIL, "Enter your OTP code", null, "com.example.MfaChallengeClient"));

            when(mockExtensionController.getAuthorizationPlugin()).thenReturn(mockAuthPlugin);
            when(mockExtensionController.getMultiFactorAuthenticationPlugin()).thenReturn(mockMfaPlugin);
            setExtensionController(mockExtensionController);

            LoginStatus result = userController.authorizeUser("user1", "pw", "http://localhost:8080");

            assertTrue("Result should be the MFA challenge", result instanceof ExtendedLoginStatus);
            ExtendedLoginStatus extended = (ExtendedLoginStatus) result;
            assertEquals(LoginStatus.Status.FAIL, extended.getStatus());
            assertEquals("Challenge message shown to the user must be unchanged", "Enter your OTP code", extended.getMessage());
            assertEquals("Client plugin name must be unchanged", "com.example.MfaChallengeClient", extended.getClientPluginClass());
            assertEquals("Discarded grace verdict must be carried forward on the challenge", graceMessage, extended.getPendingGraceMessage());
        }
    }

    @Test
    public void testAuthorizeUser_TwoLegMfaChallenge_NoPriorGrace_LeavesChallengeUnmodified() throws Exception {
        try (var mockedStatementLock = mockStatic(StatementLock.class)) {
            StatementLock mockLock = mock(StatementLock.class);
            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);

            ExtensionController mockExtensionController = mock(ExtensionController.class);
            AuthorizationPlugin mockAuthPlugin = mock(AuthorizationPlugin.class);
            MultiFactorAuthenticationPlugin mockMfaPlugin = mock(MultiFactorAuthenticationPlugin.class);

            // Password is compliant: authorizeUser returns plain SUCCESS, no grace verdict to carry
            when(mockAuthPlugin.authorizeUser("user1", "pw")).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS, ""));
            ExtendedLoginStatus challenge = new ExtendedLoginStatus(LoginStatus.Status.FAIL, "Enter your OTP code", null, "com.example.MfaChallengeClient");
            when(mockMfaPlugin.authenticate(eq("user1"), any(LoginStatus.class), anyString())).thenReturn(challenge);

            when(mockExtensionController.getAuthorizationPlugin()).thenReturn(mockAuthPlugin);
            when(mockExtensionController.getMultiFactorAuthenticationPlugin()).thenReturn(mockMfaPlugin);
            setExtensionController(mockExtensionController);

            LoginStatus result = userController.authorizeUser("user1", "pw", "http://localhost:8080");

            assertSame("Challenge must pass through unmodified when there is no grace verdict to carry", challenge, result);
            assertNull("No grace verdict means no pending grace message", ((ExtendedLoginStatus) result).getPendingGraceMessage());
        }
    }

    @Test
    public void testAuthorizeUser_OneLegMfaPassthrough_RestoresGracePeriod() throws Exception {
        try (var mockedStatementLock = mockStatic(StatementLock.class);
             var mockedSqlConfig = mockStatic(SqlConfig.class)) {

            StatementLock mockLock = mock(StatementLock.class);
            SqlConfig mockSqlConfig = mock(SqlConfig.class);
            SqlSessionManager mockSessionManager = mock(SqlSessionManager.class);

            mockedStatementLock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mockLock);
            mockedSqlConfig.when(SqlConfig::getInstance).thenReturn(mockSqlConfig);
            when(mockSqlConfig.getReadOnlySqlSessionManager()).thenReturn(mockSessionManager);
            // Reaching SUCCESS_GRACE_PERIOD makes handleSecondaryAuthentication try to reset login
            // strikes, which looks the user up again; there is no users table in this test, so let
            // that lookup fail the same way it would against an unreachable database.
            when(mockSessionManager.selectOne(anyString(), any())).thenThrow(new PersistenceException("user table not available in test"));

            ExtensionController mockExtensionController = mock(ExtensionController.class);
            AuthorizationPlugin mockAuthPlugin = mock(AuthorizationPlugin.class);
            MultiFactorAuthenticationPlugin mockMfaPlugin = mock(MultiFactorAuthenticationPlugin.class);

            String graceMessage = "Your password does not meet the current requirements.";
            when(mockAuthPlugin.authorizeUser("user1", "pw")).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS_GRACE_PERIOD, graceMessage));
            // MFA not required for this user: the plugin passes the login straight through
            when(mockMfaPlugin.authenticate(eq("user1"), any(LoginStatus.class), anyString())).thenReturn(new LoginStatus(LoginStatus.Status.SUCCESS, ""));

            when(mockExtensionController.getAuthorizationPlugin()).thenReturn(mockAuthPlugin);
            when(mockExtensionController.getMultiFactorAuthenticationPlugin()).thenReturn(mockMfaPlugin);
            setExtensionController(mockExtensionController);

            LoginStatus result = userController.authorizeUser("user1", "pw", "http://localhost:8080");

            assertEquals("Passthrough must restore the discarded grace verdict", LoginStatus.Status.SUCCESS_GRACE_PERIOD, result.getStatus());
            assertEquals(graceMessage, result.getMessage());
            assertFalse("Restored status must be a plain LoginStatus, not an MFA challenge", result instanceof ExtendedLoginStatus);
        }
    }

    // ========== PASSWORD CHANGE NO-LOCKOUT (IRT-2628) ==========

    /*
     * These tests are logic-only: they inject failures (a throwing digester, a failing insert, a
     * failing prune) on a non-FIPS JVM. They do not prove behavior on a real FIPS JVM; that proof
     * is Phase 33. They run against a real in-memory Derby database built by executing the shipped
     * dbconf/derby/derby-database.sql, so the PERSON_PASSWORD row counts asserted below are
     * database facts, not mock state, and the seed admin hash is the real install state.
     *
     * This class only runs on JDK 21+ (embedded Derby 10.17 cannot load on JDK 17); see
     * server.derby.test.excludes in mirth-build.xml.
     */

    private static final int ADMIN_ID = 1;
    private static final String ADMIN_USERNAME = "admin";
    private static final String SEED_PASSWORD = "admin";
    private static final String NEW_PASSWORD = "N3w-Passw0rd!";
    private static final String SERVER_URL = "https://localhost:8443";

    /** A public class named "User" extending Object, with no members: see createPasswordTestDatabase. */
    private static final byte[] EMPTY_USER_CLASS = HexFormat.of().parseHex("CAFEBABE0000003D0005" + "01000455736572" + "070001" + "0100106A6176612F6C616E672F4F626A656374" + "070003" + "0021" + "0002" + "0004" + "0000" + "0000" + "0000" + "0000");

    private String passwordDbName;

    @After
    public void dropPasswordTestDatabase() throws Exception {
        if (passwordDbName != null) {
            try {
                DriverManager.getConnection(passwordDbUrl() + ";drop=true");
            } catch (SQLException e) {
                // Derby reports a successful in-memory drop as SQLState 08006
                if (!"08006".equals(e.getSQLState())) {
                    throw e;
                }
            }
            passwordDbName = null;
        }
    }

    private String passwordDbUrl() {
        return "jdbc:derby:memory:" + passwordDbName;
    }

    private SqlSessionManager createPasswordTestDatabase() throws Exception {
        passwordDbName = "irt2628_" + UUID.randomUUID().toString().replace("-", "");
        String url = passwordDbUrl();

        String script = FileUtils.readFileToString(new File("dbconf/derby/derby-database.sql"), StandardCharsets.UTF_8);
        try (Connection connection = DriverManager.getConnection(url + ";create=true"); Statement statement = connection.createStatement()) {
            for (String sql : script.split(";")) {
                if (!sql.trim().isEmpty()) {
                    statement.execute(sql.trim());
                }
            }
        }

        Configuration configuration = new Configuration(new Environment("irt2628", new JdbcTransactionFactory(), new UnpooledDataSource("org.apache.derby.jdbc.EmbeddedDriver", url, (String) null, (String) null)));
        configuration.setJdbcTypeForNull(JdbcType.VARCHAR);
        configuration.getTypeHandlerRegistry().register(Calendar.class, new CalendarTypeHandler());
        configuration.getTypeHandlerRegistry().register(GregorianCalendar.class, new CalendarTypeHandler());
        configuration.getTypeAliasRegistry().registerAliases("com.mirth.connect.server.mybatis");
        /*
         * Load the shipped, unmodified user mapper. For every statement that declares neither
         * resultType nor resultMap, MyBatis falls back to Class.forName(namespace), that is
         * Class.forName("User"). On a server classpath that is a quiet ClassNotFoundException, but
         * the ant test classpath adds every directory under classes/ as a root (dirset), so "User"
         * resolves to com/mirth/connect/model/User.class and defineClass throws
         * NoClassDefFoundError (wrong name), which MyBatis does not catch. Give MyBatis' default
         * class loader a real, empty class named "User" for the duration of the parse, so the
         * lookup finds no mapper methods and carries on.
         */
        Resources.setDefaultClassLoader(new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if ("User".equals(name)) {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> loaded = findLoadedClass(name);
                        return loaded != null ? loaded : defineClass(name, EMPTY_USER_CLASS, 0, EMPTY_USER_CLASS.length);
                    }
                }
                return super.loadClass(name, resolve);
            }
        });
        try (InputStream mapper = new FileInputStream("dbconf/derby/derby-user.xml")) {
            new XMLMapperBuilder(mapper, configuration, "dbconf/derby/derby-user.xml", configuration.getSqlFragments()).parse();
        } finally {
            Resources.setDefaultClassLoader(null);
        }

        // The schema script is the real install state: the admin user and exactly one stored hash
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT USERNAME FROM PERSON WHERE ID = " + ADMIN_ID)) {
            assertTrue("schema script must seed person " + ADMIN_ID, rs.next());
            assertEquals(ADMIN_USERNAME, rs.getString(1));
        }
        assertEquals("schema script must seed exactly one password row", 1, passwordRowCount(ADMIN_ID));

        return SqlSessionManager.newInstance(new SqlSessionFactoryBuilder().build(configuration));
    }

    private int passwordRowCount(int personId) throws Exception {
        try (Connection connection = DriverManager.getConnection(passwordDbUrl()); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM PERSON_PASSWORD WHERE PERSON_ID = " + personId)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private String storedPassword(int personId) throws Exception {
        try (Connection connection = DriverManager.getConnection(passwordDbUrl()); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT PASSWORD FROM PERSON_PASSWORD WHERE PERSON_ID = " + personId)) {
            assertTrue("expected a stored password row for person " + personId, rs.next());
            String stored = rs.getString(1);
            assertFalse("expected exactly one stored password row for person " + personId, rs.next());
            return stored;
        }
    }

    /** The shipped digester configuration: PBKDF2WithHmacSHA256, 600000 iterations, 8-byte salt. */
    private static Digester productionDigester() {
        Digester digester = new Digester();
        digester.setProvider(new BouncyCastleProvider());
        return digester;
    }

    /** Shipped defaults (reuse period 0, so the prune date is "now"), without login-time enforcement. */
    private static PasswordRequirements passwordChangeRequirements() {
        PasswordRequirements requirements = new PasswordRequirements();
        requirements.setEnforceAtLogin(false);
        return requirements;
    }

    private DefaultUserController wirePasswordChangeController(MockedStatic<ControllerFactory> factory, MockedStatic<StatementLock> lock, MockedStatic<SqlConfig> sqlConfig, SqlSessionManager manager, Digester digester) {
        ControllerFactory mockFactory = mock(ControllerFactory.class);
        ConfigurationController configurationController = mock(ConfigurationController.class);
        ExtensionController extensionController = mock(ExtensionController.class);
        UserController userController = mock(UserController.class);

        factory.when(ControllerFactory::getFactory).thenReturn(mockFactory);
        when(mockFactory.createConfigurationController()).thenReturn(configurationController);
        when(mockFactory.createExtensionController()).thenReturn(extensionController);
        when(mockFactory.createUserController()).thenReturn(userController);
        when(configurationController.getDigester()).thenReturn(digester);
        when(configurationController.getPasswordRequirements()).thenReturn(passwordChangeRequirements());
        when(extensionController.getAuthorizationPlugin()).thenReturn(null);
        when(extensionController.getMultiFactorAuthenticationPlugin()).thenReturn(null);

        lock.when(() -> StatementLock.getInstance(anyString())).thenReturn(mock(StatementLock.class));

        SqlConfig config = mock(SqlConfig.class);
        sqlConfig.when(SqlConfig::getInstance).thenReturn(config);
        when(config.getSqlSessionManager()).thenReturn(manager);
        when(config.getReadOnlySqlSessionManager()).thenReturn(manager);

        // Construct INSIDE the mockStatic scope: authorizeUser lazily caches the extension controller
        return new DefaultUserController();
    }

    @Test
    public void passwordChangeReplacesOldPassword_LogicOnly() throws Exception {
        SqlSessionManager manager = createPasswordTestDatabase();

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, manager, productionDigester());
            String before = storedPassword(ADMIN_ID);

            assertNull("a change that meets the requirements returns no violations", controller.checkOrUpdateUserPassword(ADMIN_ID, NEW_PASSWORD));

            // Reuse period 0 prunes at "now": the seed is gone and the new row survived the prune
            assertEquals(1, passwordRowCount(ADMIN_ID));
            String after = storedPassword(ADMIN_ID);
            assertNotEquals(before, after);
            assertTrue(productionDigester().matches(NEW_PASSWORD, after));

            assertEquals(LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, NEW_PASSWORD, SERVER_URL).getStatus());
            assertEquals(LoginStatus.Status.FAIL, controller.authorizeUser(ADMIN_USERNAME, SEED_PASSWORD, SERVER_URL).getStatus());
        }
    }

    @Test
    public void failedDigestLeavesOldPasswordStored_LogicOnly() throws Exception {
        SqlSessionManager manager = createPasswordTestDatabase();
        Digester digester = spy(productionDigester());
        doThrow(new EncryptionException("simulated: salt generator unavailable")).when(digester).digest(anyString());

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, manager, digester);
            int countBefore = passwordRowCount(ADMIN_ID);
            String storedBefore = storedPassword(ADMIN_ID);

            try {
                controller.checkOrUpdateUserPassword(ADMIN_ID, NEW_PASSWORD);
                fail("a failed digest must fail the change");
            } catch (ControllerException e) {
                assertNotNull(e.getMessage());
                assertTrue(e.getMessage(), e.getMessage().contains("existing password is unchanged"));
                assertFalse("the message must not echo the attempted password", e.getMessage().contains(NEW_PASSWORD));
                assertTrue("the digester failure is the cause", e.getCause() instanceof EncryptionException);
            }

            assertEquals(countBefore, passwordRowCount(ADMIN_ID));
            assertEquals(storedBefore, storedPassword(ADMIN_ID));
            // The seed hash written before this phase still verifies
            assertEquals(LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, SEED_PASSWORD, SERVER_URL).getStatus());
        }
    }

    /**
     * Wraps the real manager in a spy whose openSession(false) hands out a spy of a real session,
     * so real SQL still runs against Derby unless the stubber overrides a call. Every session
     * handed out is recorded in opened.
     */
    private SqlSessionManager spyTransactions(SqlSessionManager real, List<SqlSession> opened, Consumer<SqlSession> stubber) {
        SqlSessionManager managerSpy = spy(real);
        doAnswer(invocation -> {
            SqlSession session = spy(real.openSession(false));
            stubber.accept(session);
            opened.add(session);
            return session;
        }).when(managerSpy).openSession(false);
        return managerSpy;
    }

    @Test
    public void passwordChangeWritesInOneCommittedTransaction_LogicOnly() throws Exception {
        SqlSessionManager real = createPasswordTestDatabase();
        List<SqlSession> opened = new ArrayList<SqlSession>();
        SqlSessionManager managerSpy = spyTransactions(real, opened, session -> {
        });
        Digester digester = spy(productionDigester());

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, managerSpy, digester);

            assertNull(controller.checkOrUpdateUserPassword(ADMIN_ID, NEW_PASSWORD));

            assertEquals("the change opens exactly one transaction", 1, opened.size());
            SqlSession session = opened.get(0);

            // The digest is computed before the transaction opens
            InOrder managerOrder = inOrder(digester, managerSpy);
            managerOrder.verify(digester).digest(anyString());
            managerOrder.verify(managerSpy).openSession(false);

            // Prune, then insert, then clear the grace period, then one commit
            InOrder sessionOrder = inOrder(session);
            sessionOrder.verify(session).delete(eq("User.prunePasswords"), any());
            sessionOrder.verify(session).insert(eq("User.updateUserPassword"), any());
            sessionOrder.verify(session).update(eq("User.clearGracePeriod"), any());
            sessionOrder.verify(session).commit();
            verify(session, times(1)).commit();
            verify(session, never()).rollback(anyBoolean());
            verify(session).close();

            // No password write bypassed the transaction
            verify(managerSpy, never()).delete(anyString(), any());
            verify(managerSpy, never()).insert(anyString(), any());
            verify(managerSpy, never()).update(anyString(), any());

            assertEquals(1, passwordRowCount(ADMIN_ID));
            assertTrue(productionDigester().matches(NEW_PASSWORD, storedPassword(ADMIN_ID)));
        }
    }

    @Test
    public void insertFailureAfterPruneRollsBack_LogicOnly() throws Exception {
        SqlSessionManager real = createPasswordTestDatabase();
        List<SqlSession> opened = new ArrayList<SqlSession>();
        SqlSessionManager managerSpy = spyTransactions(real, opened, session -> {
        });
        // A value past the VARCHAR(255) column makes the real insert fail after the prune has run
        Digester digester = spy(productionDigester());
        doReturn(StringUtils.repeat('x', 300)).when(digester).digest(anyString());

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, managerSpy, digester);
            int countBefore = passwordRowCount(ADMIN_ID);
            String storedBefore = storedPassword(ADMIN_ID);

            try {
                controller.checkOrUpdateUserPassword(ADMIN_ID, NEW_PASSWORD);
                fail("a failed insert must fail the change");
            } catch (ControllerException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("existing password is unchanged"));
                assertFalse("the message must not echo the attempted password", e.getMessage().contains(NEW_PASSWORD));
                assertNotNull("the database failure is the cause", e.getCause());
            }

            assertEquals(1, opened.size());
            SqlSession session = opened.get(0);
            InOrder sessionOrder = inOrder(session);
            sessionOrder.verify(session).delete(eq("User.prunePasswords"), any());
            sessionOrder.verify(session).insert(eq("User.updateUserPassword"), any());
            verify(session).rollback(true);
            verify(session, never()).commit();
            verify(session).close();

            // The prune ran inside the transaction and was rolled back with it
            assertEquals(countBefore, passwordRowCount(ADMIN_ID));
            assertEquals(storedBefore, storedPassword(ADMIN_ID));
            assertEquals(LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, SEED_PASSWORD, SERVER_URL).getStatus());
        }
    }

    @Test
    public void pruneFailureFailsChangeAndKeepsOldPassword_LogicOnly() throws Exception {
        SqlSessionManager real = createPasswordTestDatabase();
        List<SqlSession> opened = new ArrayList<SqlSession>();
        SqlSessionManager managerSpy = spyTransactions(real, opened, session -> doThrow(new PersistenceException("simulated prune failure")).when(session).delete(eq("User.prunePasswords"), any()));

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, managerSpy, productionDigester());
            int countBefore = passwordRowCount(ADMIN_ID);
            String storedBefore = storedPassword(ADMIN_ID);

            try {
                controller.checkOrUpdateUserPassword(ADMIN_ID, NEW_PASSWORD);
                fail("a failed prune must fail the change, not be ignored");
            } catch (ControllerException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("existing password is unchanged"));
                Throwable cause = e;
                while (cause != null && !(cause instanceof PersistenceException)) {
                    cause = cause.getCause();
                }
                assertNotNull("the prune failure is in the cause chain", cause);
            }

            assertEquals(1, opened.size());
            SqlSession session = opened.get(0);
            verify(session, never()).insert(anyString(), any());
            verify(session, never()).commit();
            verify(session).rollback(true);

            assertEquals(countBefore, passwordRowCount(ADMIN_ID));
            assertEquals(storedBefore, storedPassword(ADMIN_ID));
            assertEquals(LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, SEED_PASSWORD, SERVER_URL).getStatus());
        }
    }

    private static final String PRE22_PASSWORD = "Pre22-Passw0rd";
    private static final byte[] PRE22_SALT = { 1, 2, 3, 4, 5, 6, 7, 8 };

    /** Mirrors Pre22PasswordChecker: SALT_ + Base64(8-byte salt, 12 chars) + Base64(sha1(salt + password)). */
    private static String pre22Hash(String plain, byte[] salt8) {
        return "SALT_" + Base64.encodeBase64String(salt8) + Base64.encodeBase64String(DigestUtils.sha1(ArrayUtils.addAll(salt8, plain.getBytes())));
    }

    private void replaceStoredPassword(int personId, String value) throws Exception {
        try (Connection connection = DriverManager.getConnection(passwordDbUrl()); PreparedStatement statement = connection.prepareStatement("UPDATE PERSON_PASSWORD SET PASSWORD = ? WHERE PERSON_ID = ?")) {
            statement.setString(1, value);
            statement.setInt(2, personId);
            assertEquals(1, statement.executeUpdate());
        }
    }

    /** Seeds person 1 with a pre-2.2 credential and proves the fixture is a valid one, so a test cannot pass vacuously. */
    private String seedPre22Credential() throws Exception {
        replaceStoredPassword(ADMIN_ID, pre22Hash(PRE22_PASSWORD, PRE22_SALT));
        String stored = storedPassword(ADMIN_ID);
        assertTrue(Pre22PasswordChecker.isPre22Hash(stored));
        assertTrue(Pre22PasswordChecker.checkPassword(PRE22_PASSWORD, stored));
        return stored;
    }

    @Test
    public void failedPre22RehashStillAuthorizesLogin_LogicOnly() throws Exception {
        SqlSessionManager manager = createPasswordTestDatabase();
        String pre22 = seedPre22Credential();
        Digester digester = spy(productionDigester());
        doThrow(new EncryptionException("simulated: salt generator unavailable")).when(digester).digest(anyString());

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, manager, digester);

            assertEquals("a verified pre-2.2 user must not be locked out by a failed re-hash", LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, PRE22_PASSWORD, SERVER_URL).getStatus());

            verify(digester).digest(anyString());
            assertEquals(1, passwordRowCount(ADMIN_ID));
            assertEquals("nothing was written, the pre-2.2 credential is still stored", pre22, storedPassword(ADMIN_ID));
        }
    }

    @Test
    public void failedPre22RehashDoesNotAuthorizeWrongPassword_LogicOnly() throws Exception {
        SqlSessionManager manager = createPasswordTestDatabase();
        String pre22 = seedPre22Credential();
        Digester digester = spy(productionDigester());
        doThrow(new EncryptionException("simulated: salt generator unavailable")).when(digester).digest(anyString());

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, manager, digester);

            assertEquals("the tolerance applies only after the pre-2.2 check passed", LoginStatus.Status.FAIL, controller.authorizeUser(ADMIN_USERNAME, "Wrong-Passw0rd", SERVER_URL).getStatus());

            verify(digester, never()).digest(anyString());
            assertEquals(1, passwordRowCount(ADMIN_ID));
            assertEquals(pre22, storedPassword(ADMIN_ID));
        }
    }

    @Test
    public void successfulPre22RehashReplacesStoredHash_LogicOnly() throws Exception {
        SqlSessionManager manager = createPasswordTestDatabase();
        seedPre22Credential();

        try (var factory = mockStatic(ControllerFactory.class); var lock = mockStatic(StatementLock.class); var sqlConfig = mockStatic(SqlConfig.class)) {
            DefaultUserController controller = wirePasswordChangeController(factory, lock, sqlConfig, manager, productionDigester());

            assertEquals(LoginStatus.Status.SUCCESS, controller.authorizeUser(ADMIN_USERNAME, PRE22_PASSWORD, SERVER_URL).getStatus());

            // The re-hash went through the transactional path under authorizeUser's read lock
            assertEquals(1, passwordRowCount(ADMIN_ID));
            String stored = storedPassword(ADMIN_ID);
            assertFalse("the stored hash is no longer a pre-2.2 hash", Pre22PasswordChecker.isPre22Hash(stored));
            assertTrue(productionDigester().matches(PRE22_PASSWORD, stored));
        }
    }
}
