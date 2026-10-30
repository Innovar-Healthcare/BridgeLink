/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 *
 * Copyright (c) NextGen Healthcare. All rights reserved.
 * https://www.nextgen.com/products-and-services/integration-engine
 *
 * Copyright (c) 2025 Innovar Healthcare. All rights reserved
 * This project is a fork of Mirth Connect by Nextgen Healthcare.
 * It has been modified and maintained independently by Innovar Healthcare.
 */


package com.mirth.connect.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;

import org.apache.commons.configuration2.PropertiesConfiguration;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.filter.Filterable;
import org.apache.velocity.runtime.RuntimeConstants;

import com.mirth.connect.client.core.ConnectServiceUtil;
import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.client.core.PropertiesConfigurationUtil;
import com.mirth.connect.donkey.server.Donkey;
import com.mirth.connect.donkey.server.DonkeyConnectionPools;
import com.mirth.connect.model.LibraryProperties;
import com.mirth.connect.model.ResourceProperties;
import com.mirth.connect.model.ResourcePropertiesList;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.UpdateSettings;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.model.util.MigrationException;
import com.mirth.connect.server.controllers.AlertController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ContextFactoryController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EngineController;
import com.mirth.connect.server.controllers.EventController;
import com.mirth.connect.server.controllers.ExtensionController;
import com.mirth.connect.server.controllers.MigrationController;
import com.mirth.connect.server.controllers.ScriptController;
import com.mirth.connect.server.controllers.UsageController;
import com.mirth.connect.server.controllers.UserController;
import com.mirth.connect.server.logging.JuliToLog4JService;
import com.mirth.connect.server.logging.LogOutputStream;
import com.mirth.connect.server.logging.MirthLog4jFilter;
import com.mirth.connect.server.util.NetworkUtil;
import com.mirth.connect.server.util.ResourceUtil;
import com.mirth.connect.server.util.SqlConfig;
import com.mirth.connect.server.util.javascript.MirthContextFactory;

/**
 * Instantiate a Mirth server that listens for commands from the CommandQueue.
 * 
 */
public class Mirth extends Thread {

    private Logger logger = LogManager.getLogger(this.getClass());
    private boolean running = false;
    private PropertiesConfiguration mirthProperties = PropertiesConfigurationUtil.create();
    private PropertiesConfiguration versionProperties = PropertiesConfigurationUtil.create();
    private com.mirth.connect.server.MirthWebServer webServer;
    private com.mirth.connect.server.CommandQueue commandQueue = com.mirth.connect.server.CommandQueue.getInstance();
    private EngineController engineController = ControllerFactory.getFactory().createEngineController();
    private ConfigurationController configurationController = ControllerFactory.getFactory().createConfigurationController();
    private UserController userController = ControllerFactory.getFactory().createUserController();
    private ExtensionController extensionController = ControllerFactory.getFactory().createExtensionController();
    private MigrationController migrationController = ControllerFactory.getFactory().createMigrationController();
    private EventController eventController = ControllerFactory.getFactory().createEventController();
    private ScriptController scriptController = ControllerFactory.getFactory().createScriptController();
    private ContextFactoryController contextFactoryController = ControllerFactory.getFactory().createContextFactoryController();
    private AlertController alertController = ControllerFactory.getFactory().createAlertController();
    private UsageController usageController = ControllerFactory.getFactory().createUsageController();

    private static List<Thread> shutdownHooks = new ArrayList<Thread>();

    /**
     * The root/Administrator startup-guard remediation message.
     *
     * NOTE: a byte-identical twin of this constant lives in
     * MirthLauncher.java (public static there, reached cross-package by RootCheckTest). The
     * launcher cannot depend on mirth-server.jar, so the two copies must be kept in sync.
     */
    static final String ROOT_CHECK_ERROR_MSG =
        "================================================================\n" +
        "ERROR: BridgeLink is running as root/Administrator.\n" +
        "\n" +
        "This is not permitted by default because it exposes the entire\n" +
        "operating system to any code executed by BridgeLink channels.\n" +
        "\n" +
        "To fix: create a dedicated service account and run BridgeLink as\n" +
        "that user:\n" +
        "  Linux:    useradd -r -s /bin/false bridgelink\n" +
        "  macOS:    sudo sysadminctl -addUser _bridgelink -roleAccount -UID 450 -shell /usr/bin/false\n" +
        "  Windows:  create a non-administrator local or domain account and run the\n" +
        "            BridgeLink service as that account\n" +
        "\n" +
        "To override (not recommended):\n" +
        "  Set server.allowRoot = true in conf/mirth.properties\n" +
        "  or use JVM flag: -Dserver.allowRoot=true\n" +
        "================================================================";

    private static final String NO_NEW_PRIVS_WARNING =
        "================================================================\n" +
        "WARNING: no_new_privs is NOT set for this process.\n" +
        "\n" +
        "A malicious or compromised BridgeLink channel could attempt to\n" +
        "escalate privileges via sudo, SUID binaries, or capabilities.\n" +
        "\n" +
        "Recommended hardening - set one of:\n" +
        "\n" +
        "  systemd unit file:\n" +
        "    [Service]\n" +
        "    NoNewPrivileges=yes\n" +
        "\n" +
        "  Docker:\n" +
        "    docker run --security-opt=no-new-privileges:true ...\n" +
        "\n" +
        "  Kubernetes pod spec:\n" +
        "    securityContext:\n" +
        "      allowPrivilegeEscalation: false\n" +
        "\n" +
        "When set, the kernel prevents privilege escalation even if the\n" +
        "service account has sudo access or SUID binaries are present.\n" +
        "================================================================";

    enum RootCheckResult {
        BLOCK, WARN, OK
    }

    // Package-private (not private, like ROOT_CHECK_ERROR_MSG) so DerbyPreflightTest can
    // assert the exact verbatim IRT-1488 text - message verbatim-ness IS the requirement.
    static final String DERBY_JAVA_ERROR_MSG =
        "embedded Derby requires Java 21+ as of 26.9; upgrade Java or switch to an external database";

    // What the log adds after DERBY_JAVA_ERROR_MSG (IRT-2363). The message itself stays verbatim:
    // the host agent, the release check, the smoke harness and the container test match on it.
    static final String DERBY_JAVA_FIX_HINT =
        "To use an installed Java 21, run the BridgeLink installer again on Linux or macOS, which points"
            + " the service at it; or set INSTALL4J_JAVA_HOME_OVERRIDE to its folder in the service's"
            + " environment; on Windows, remove Java versions older than 21. See section 4 of"
            + " docs/README.txt.";

    /**
     * Pure evaluate method for the Derby/Java-21 startup preflight (JAVA-04).
     * Unconditional per D-11: no WARN state, no override flag - blocks iff the
     * configured database is Derby (case-insensitive) and the running JVM is below
     * feature version 21 (Derby 10.17 requires Java SE 21+).
     */
    static boolean derbyPreflightBlocks(String databaseType, int javaFeatureVersion) {
        return "derby".equalsIgnoreCase(databaseType) && javaFeatureVersion < 21;
    }

    /**
     * The line logged when the Derby preflight blocks: DERBY_JAVA_ERROR_MSG unchanged, then the
     * Java this server is running on and how to point it at Java 21 (IRT-2363).
     */
    static String derbyJavaErrorMessage(int javaFeatureVersion, String javaHome) {
        return DERBY_JAVA_ERROR_MSG + ". This server is running Java " + javaFeatureVersion + " from " + javaHome
            + ". " + DERBY_JAVA_FIX_HINT;
    }

    /**
     * Process exit status for an aborted startup (IRT-2353). The server does not run on the JVM's
     * main thread - MirthLauncher loads this class reflectively as a Thread and starts it - so
     * nothing in run() or startup() sets the process status, and every abort used to end at 0. A
     * systemd unit with Restart=on-failure then records Result=success, goes inactive rather than
     * failed, and is never restarted; systemd counts 0 as success whatever the unit file says, so
     * the exit code is the only lever.
     *
     * One code for every abort rather than one per cause: systemd partitions zero from non-zero
     * only, absent SuccessExitStatus=, so a per-cause code would be an external contract nothing
     * consumes. 1 is what checkDerbyJavaVersion, checkRunningAsRoot and MirthLauncher's root check
     * already use.
     */
    static final int EXIT_STARTUP_ABORTED = 1;

    /**
     * Prefix of the database startup-abort log line. Kept byte-identical to the pre-IRT-2353
     * text because operator runbooks grep for it.
     */
    static final String DATABASE_ABORT_MSG_PREFIX = "Error establishing connection to database, aborting startup. ";

    /**
     * Null-safe rendering of the detail an operator needs from a database startup failure.
     * Prefers the cause, because the connection pool wraps the driver exception, but the second
     * and third retry loops in startup() rethrow that exception unwrapped and it may carry no
     * cause at all. Pre-IRT-2353 this was an unguarded e.getCause().getMessage(), which threw
     * NullPointerException from inside the catch block in exactly that case - so the abort never
     * reached its own exit, and the process died by another route, also at status 0.
     *
     * For a wrapped cause that carries a message - the common case, and the only one that used to
     * render usefully - the output is byte-identical to the old expression. A cause with a null
     * message used to render the literal "null" and now renders the exception's toString(), which
     * is the one deliberate wording change.
     */
    static String causeMessage(Throwable t) {
        Throwable detail = (t != null && t.getCause() != null && t.getCause() != t) ? t.getCause() : t;

        if (detail == null) {
            return "";
        }

        return detail.getMessage() != null ? detail.getMessage() : detail.toString();
    }

    static String databaseAbortMessage(Throwable t) {
        return DATABASE_ABORT_MSG_PREFIX + causeMessage(t);
    }

    RootCheckResult evaluateRootCheck(String osName, String userName, boolean isWindowsAdmin, boolean allowRoot) {
        boolean isPrivileged;
        if (osName.toLowerCase().contains("win")) {
            isPrivileged = isWindowsAdmin;
        } else {
            isPrivileged = "root".equals(userName);
        }

        if (isPrivileged && !allowRoot) {
            return RootCheckResult.BLOCK;
        } else if (isPrivileged && allowRoot) {
            return RootCheckResult.WARN;
        }
        return RootCheckResult.OK;
    }

    private boolean isWindowsAdmin() {
        try {
            Process process = new ProcessBuilder(Arrays.asList("net", "session"))
                .redirectErrorStream(true)
                .start();
            // Drain stdout using existing getNullOutputStream() helper (Java 8 compatible)
            IOUtils.copy(process.getInputStream(), getNullOutputStream());
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return false; // timeout = fail-open
            }
            return process.exitValue() == 0;
        } catch (Exception e) {
            return false; // any exception = fail-open
        }
    }

    private void checkDerbyJavaVersion() {
        // mirth.properties is the authoritative source for the database type: getDatabaseType()
        // reads the same key, and container MP_DATABASE overrides rewrite mirth.properties
        // before the JVM starts. Reading it here keeps the preflight runnable before the
        // shutdown hook is registered (exiting after registration would run shutdown()
        // against uninitialized subsystems - see IRT-1488 / 16-REVIEW WR-05).
        String dbType = mirthProperties.getString("database");

        if (derbyPreflightBlocks(dbType, Runtime.version().feature())) {
            logger.error(derbyJavaErrorMessage(Runtime.version().feature(), System.getProperty("java.home")));
            System.exit(EXIT_STARTUP_ABORTED);
        }
    }

    private void checkRunningAsRoot() {
        // JVM flag takes precedence over mirth.properties
        String sysProp = System.getProperty("server.allowRoot");
        boolean allowRoot = (sysProp != null)
            ? Boolean.parseBoolean(sysProp)
            : Boolean.parseBoolean(mirthProperties.getString("server.allowRoot", "false"));

        String osName = System.getProperty("os.name", "");
        String userName = System.getProperty("user.name", "");
        boolean windowsAdmin = osName.toLowerCase().contains("win") && isWindowsAdmin();

        RootCheckResult result = evaluateRootCheck(osName, userName, windowsAdmin, allowRoot);

        if (result == RootCheckResult.BLOCK) {
            logger.error(ROOT_CHECK_ERROR_MSG);
            System.exit(EXIT_STARTUP_ABORTED);
        } else if (result == RootCheckResult.WARN) {
            logger.warn("BridgeLink is running as root/Administrator. server.allowRoot=true is set - proceeding.");
        }
    }

    void readNoNewPrivs(Path procSelfStatus) {
        try (BufferedReader reader = Files.newBufferedReader(procSelfStatus)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("NoNewPrivs:")) {
                    int value = Integer.parseInt(line.substring("NoNewPrivs:".length()).trim());
                    if (value == 0) {
                        logger.warn(NO_NEW_PRIVS_WARNING);
                    }
                    return;
                }
            }
        } catch (Exception e) {
            logger.debug("no_new_privs check skipped (could not read " + procSelfStatus + "): " + e.getMessage());
        }
    }

    private void checkNoNewPrivs() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("linux")) {
            return; // non-Linux: silently skip
        }
        readNoNewPrivs(Paths.get("/proc/self/status"));
    }

    static {
        // Disable Threadlocals for log4j 2.x, since it messes with the server log
        System.setProperty("log4j2.enableThreadlocals", "false");
    }

    public static void main(String[] args) {
        Mirth mirth = new Mirth();
        mirth.run();
        System.exit(0);
    }

    public static OutputStream getNullOutputStream() {
        return new OutputStream() {
            public void write(int b) throws IOException {
                // ignore output
            }
        };
    }

    public static void addShutdownHook(Thread hook) {
        if (shutdownHooks.contains(hook)) {
            return;
        }

        shutdownHooks.add(hook);
    }

    public void run() {
        Thread.currentThread().setName("Main Server Thread");

        // Add the host address as a variable that log4j can output
        try {
            ThreadContext.put("hostAddress", NetworkUtil.getIpv4HostAddress());
        } catch (Exception e) {}

        initializeLogging();

        if (initResources()) {
            logger.debug("starting BridgeLink server...");

            checkRunningAsRoot();
            checkNoNewPrivs();

            // Derby/Java-21 startup preflight (JAVA-04) - must run BEFORE the shutdown
            // hook is registered below, so an abort exits cleanly (same pattern as
            // checkRunningAsRoot above)
            checkDerbyJavaVersion();

            // Initialize TLS system properties as early as possible, because otherwise they will be cached
            if (System.getProperty("jdk.tls.ephemeralDHKeySize") == null) {
                // Only allow integers from 1024-2048 as per JSSE specifications
                int keySize = NumberUtils.toInt(mirthProperties.getString("https.ephemeraldhkeysize", "2048"), 2048);
                if (keySize < 1024) {
                    keySize = 1024;
                } else if (keySize > 2048) {
                    keySize = 2048;
                }
                System.setProperty("jdk.tls.ephemeralDHKeySize", String.valueOf(keySize));
            }

            // check the ports to see if they are already in use
            boolean httpPort = !isUsingHttp() || testPort(mirthProperties.getString("http.host"), mirthProperties.getString("http.port"), "http.port");
            boolean httpsPort = testPort(mirthProperties.getString("https.host"), mirthProperties.getString("https.port"), "https.port");

            if (!httpPort || !httpsPort) {
                // testPort() already logged which port and why. Exiting in place rather than
                // returning, so a service manager sees a failed start (IRT-2353). Still above the
                // shutdown hook registration below, so no hook runs - the same as the return did.
                System.exit(EXIT_STARTUP_ABORTED);
            }

            running = true;

            // add the start command to the queue
            com.mirth.connect.server.CommandQueue.getInstance().clear();
            com.mirth.connect.server.CommandQueue.getInstance().addCommand(new com.mirth.connect.server.Command(com.mirth.connect.server.Command.Operation.START_SERVER));

            Runtime.getRuntime().addShutdownHook(new ShutdownHook());

            // pulls commands off of the command queue
            while (running) {
                com.mirth.connect.server.Command command = commandQueue.getCommand();

                if (command.getOperation().equals(com.mirth.connect.server.Command.Operation.START_SERVER)) {
                    startup();
                } else if (command.getOperation().equals(com.mirth.connect.server.Command.Operation.SHUTDOWN_SERVER)) {
                    shutdown();
                }
            }
        } else {
            logger.error("could not initialize resources");
            // IRT-2353. Also above the shutdown hook registration.
            System.exit(EXIT_STARTUP_ABORTED);
        }
    }

    /**
     * Returns true if the resources required by the server have been successfully loaded
     * 
     * @return true if the resources required by the server have been successfully loaded
     */
    public boolean initResources() {
        InputStream mirthPropertiesStream = null;

        try {
            mirthPropertiesStream = ResourceUtil.getResourceStream(this.getClass(), "mirth.properties");
            mirthProperties = PropertiesConfigurationUtil.create(mirthPropertiesStream);
        } catch (Exception e) {
            logger.error("could not load mirth.properties", e);
        } finally {
            IOUtils.closeQuietly(mirthPropertiesStream);
        }

        InputStream versionPropertiesStream = null;

        try {
            versionPropertiesStream = ResourceUtil.getResourceStream(this.getClass(), "version.properties");
            versionProperties = PropertiesConfigurationUtil.create(versionPropertiesStream);
        } catch (Exception e) {
            logger.error("could not load version.properties", e);
        } finally {
            IOUtils.closeQuietly(versionPropertiesStream);
        }

        return (!mirthProperties.isEmpty());
    }

    /**
     * Starts up the server.
     * 
     */
    public void startup() {
        try {
            ObjectXMLSerializer.getInstance().init(versionProperties.getString("mirth.version"));
        } catch (Exception e) {
        }
        Donkey.getInstance().setSerializer(ObjectXMLSerializer.getInstance());

        configurationController.initializeSecuritySettings();

        if (configurationController.isUsingDefaultKeystorePassword()) {
            logger.warn("SECURITY WARNING: Keystore passwords are still set to default values " +
                "and should be updated immediately. Log in to the BridgeLink Administrator " +
                "and follow the on-screen instructions.");
        }

        configurationController.initializeDatabaseSettings();

        // Refresh the in-memory config in case the configuration controller changed it
        configurationController.updatePropertiesConfiguration(mirthProperties);

        try {
            int maxRetry = configurationController.getDatabaseSettings().getDatabaseConnectionMaxRetry();
            int maxRetryTimeout = configurationController.getDatabaseSettings().getDatabaseConnectionMaxRetryWaitTimeInMs();
            do {
                try {
                    DonkeyConnectionPools.getInstance().init(configurationController.getDatabaseSettings().getProperties());
                    break;
                }catch(Exception e) {
                    maxRetry--;
                    if(maxRetry >= 0) {
                        try {
                            logger.error("Error establishing connection to database, retrying startup in " + maxRetryTimeout + " milliseconds", e);
                            Thread.sleep(maxRetryTimeout);
                        }catch(InterruptedException ie) {
                            //ignore
                        }
                    }else {
                        throw e;
                    }
                }

            }while(maxRetry >= 0);

            maxRetry = configurationController.getDatabaseSettings().getDatabaseConnectionMaxRetry();
            do {
                try {
                    if (!SqlConfig.getInstance().getSqlSessionManager().isManagedSessionStarted()) {
                        SqlConfig.getInstance().getSqlSessionManager().startManagedSession();
                    }
                    SqlConfig.getInstance().getSqlSessionManager().getConnection();
                    break;
                }catch(Exception e) {
                    maxRetry--;
                    if(maxRetry >= 0) {
                        try {
                            logger.error("Error establishing connection to database, retrying startup in " + maxRetryTimeout + " milliseconds", e);
                            Thread.sleep(maxRetryTimeout);
                        }catch(InterruptedException ie) {
                            //ignore
                        }
                    }else {
                        throw e;
                    }
                }

            }while(maxRetry >= 0);

            maxRetry = configurationController.getDatabaseSettings().getDatabaseConnectionMaxRetry();
            if (SqlConfig.getInstance().isSplitReadWrite()) {
                do {
                    try {
                        if (!SqlConfig.getInstance().getReadOnlySqlSessionManager().isManagedSessionStarted()) {
                            SqlConfig.getInstance().getReadOnlySqlSessionManager().startManagedSession();
                        }
                        SqlConfig.getInstance().getReadOnlySqlSessionManager().getConnection();
                        break;
                    }catch(Exception e) {
                        maxRetry--;
                        if(maxRetry >= 0) {
                            try {
                                logger.error("Error establishing connection to database, retrying startup in " + maxRetryTimeout + " milliseconds", e);
                                Thread.sleep(maxRetryTimeout);
                            }catch(InterruptedException ie) {
                                //ignore
                            }
                        }else {
                            throw e;
                        }
                    }

                }while(maxRetry >= 0);
            }

        } catch (Exception e) {
            // IRT-2353: exit non-zero so a service manager sees a failed start rather than a
            // clean stop. causeMessage is null-safe; the pool wraps the driver exception, but the
            // second and third retry loops above rethrow it unwrapped and it may have no cause.
            logger.error(databaseAbortMessage(e));
            System.exit(EXIT_STARTUP_ABORTED);
        } finally {
            if (SqlConfig.getInstance().getSqlSessionManager().isManagedSessionStarted()) {
                SqlConfig.getInstance().getSqlSessionManager().close();
            }
            if (SqlConfig.getInstance().isSplitReadWrite() && SqlConfig.getInstance().getReadOnlySqlSessionManager().isManagedSessionStarted()) {
                SqlConfig.getInstance().getReadOnlySqlSessionManager().close();
            }
        }

        // First make a check in case multiple servers are initializing at the same time
        migrationController.checkStartupLockTable();

        try {
            extensionController.removePropertiesForUninstalledExtensions();

            try {
                migrationController.migrate();
            } catch (MigrationException e) {
                logger.error("Failed to migrate database schema", e);
                stopDatabase();
                running = false;
                return;
            }

            // MIRTH-3535 disable Quartz update check
            System.setProperty("org.terracotta.quartz.skipUpdateCheck", "true");

            configurationController.migrateKeystore();
            extensionController.setDefaultExtensionStatus();
            extensionController.uninstallExtensions();
            migrationController.migrateExtensions();
            extensionController.initPlugins();
            migrationController.migrateSerializedData();
            userController.resetUserStatus();
        } finally {
            migrationController.clearStartupLockTable();
        }

        // disable the velocity logging
        Logger velocityLogger = LogManager.getLogger(RuntimeConstants.DEFAULT_RUNTIME_LOG_NAME);
        if (velocityLogger != null && velocityLogger.getLevel() == null && velocityLogger instanceof org.apache.logging.log4j.core.Logger) {
            ((org.apache.logging.log4j.core.Logger) velocityLogger).setLevel(Level.OFF);
        }

        eventController.dispatchEvent(new ServerEvent(configurationController.getServerId(), "Server startup"));

        // Start web server before starting the engine in case there is a 
        // problem starting the engine that causes it to hang
        startWebServer();

        configurationController.setStatus(ConfigurationController.STATUS_ENGINE_STARTING);
        startEngine();

        extensionController.startPlugins();

        contextFactoryController.initGlobalContextFactory();

        try {
            alertController.initAlerts();

            configurationController.setStatus(ConfigurationController.STATUS_INITIAL_DEPLOY);

            // Initialize library resources after the above status is set, so that users can login
            try {
                List<LibraryProperties> libraryResources = new ArrayList<LibraryProperties>();
                for (ResourceProperties resource : ObjectXMLSerializer.getInstance().deserialize(configurationController.getResources(), ResourcePropertiesList.class).getList()) {
                    if (resource instanceof LibraryProperties) {
                        libraryResources.add((LibraryProperties) resource);
                    }
                }

                contextFactoryController.updateResources(libraryResources, true);
            } catch (LinkageError e) {
                logger.warn("Unable to initialize library resources.", e);
            } catch (Exception e) {
                logger.warn("Unable to initialize library resources.", e);
            }

            MirthContextFactory contextFactory;
            try {
                contextFactory = contextFactoryController.getGlobalScriptContextFactory();
            } catch (LinkageError e) {
                logger.warn("Unable to initialize global script context factory.", e);
                contextFactory = contextFactoryController.getGlobalContextFactory();
            } catch (Exception e) {
                logger.warn("Unable to initialize global script context factory.", e);
                contextFactory = contextFactoryController.getGlobalContextFactory();
            }
            scriptController.compileGlobalScripts(contextFactory, false);

            engineController.startupDeploy(configurationController.isStartupDeploy());
        } catch (Exception e) {
            logger.error(e);
        }

        configurationController.setStatus(ConfigurationController.STATUS_OK);
        eventController.dispatchEvent(new ServerEvent(configurationController.getServerId(), "Server startup complete"));
        printSplashScreen();

        // schedule usage statistics to be sent at startup and every 24 hours
        Timer timer = new Timer();
        timer.schedule(new UsageSenderTask(), 0, ConnectServiceUtil.MILLIS_PER_DAY);
    }

    /**
     * Shuts down the server.
     * 
     */
    public void shutdown() {
        logger.info("shutting down mirth due to normal request");

        stopEngine();

        try {
            // check for database connection before trying to log shutdown event
            SqlConfig.getInstance().getSqlSessionManager().startManagedSession();
            SqlConfig.getInstance().getSqlSessionManager().getConnection();
            // add event after stopping the engine, but before stopping the plugins
            eventController.dispatchEvent(new ServerEvent(configurationController.getServerId(), "Server shutdown"));
        } catch (Exception e) {
            logger.debug("could not log shutdown even since database is unavailable", e);
        } finally {
            if (SqlConfig.getInstance().getSqlSessionManager().isManagedSessionStarted()) {
                SqlConfig.getInstance().getSqlSessionManager().close();
            }
        }

        stopWebServer();
        extensionController.stopPlugins();
        stopDatabase();
        running = false;
    }

    /**
     * Starts the engine.
     * 
     */
    private void startEngine() {
        logger.debug("starting engine");

        try {
            engineController.startEngine();
        } catch (Exception e) {
            logger.error(e);
        }
    }

    /**
     * Stops the engine.
     * 
     */
    private void stopEngine() {
        logger.debug("stopping engine");

        try {
            engineController.stopEngine();
        } catch (Exception e) {
            logger.error(e);
        }
    }

    /**
     * Starts the web server.
     * 
     */
    private void startWebServer() {
        logger.debug("starting jetty web server");

        try {
            webServer = new com.mirth.connect.server.MirthWebServer(mirthProperties);
            webServer.startup();
        } catch (Exception e) {
            logger.warn("Could not start web server.", e);

            try {
                if (webServer != null) {
                    webServer.stop();
                }
            } catch (Throwable e1) {
                // Ignore exception stopping
            } finally {
                webServer = null;
            }
        }
    }

    /**
     * Stops the web server.
     * 
     */
    private void stopWebServer() {
        logger.debug("stopping jetty web server");

        try {
            if (webServer != null) {
                webServer.stop();
            }
        } catch (Exception e) {
            logger.warn("Could not stop web server.", e);
        }
    }

    private void stopDatabase() {
        String database = mirthProperties.getString("database");

        if (database.equals("derby")) {
            boolean gotException = false;

            try {
                DriverManager.getConnection("jdbc:derby:;shutdown=true");
            } catch (SQLException sqle) {
                if ((sqle.getSQLState() != null) && sqle.getSQLState().equals("XJ015")) {
                    gotException = true;
                }
            }

            if (gotException) {
                System.out.println("Database shut down normally.");
            }
        }
    }

    private class ShutdownHook extends Thread {
        public void run() {
            Thread.currentThread().setName("Shutdown Hook Thread");
            shutdown();

            for (Thread thread : shutdownHooks) {
                thread.start();
            }

        }
    }

    /**
     * Displays the splash screen information, including the server version and build date, to the
     * system console.
     */
    private void printSplashScreen() {
        logger.info("BridgeLink " + versionProperties.getString("mirth.version") + " (Built on " + versionProperties.getString("mirth.date") + ") server successfully started.");
        logger.info("This product was developed by Innovar Healthcare (https://www.innovarhealthcare.com) and its contributors (c)2025-now.");
        logger.info("Running " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version") + " on " + System.getProperty("os.name") + " (" + System.getProperty("os.version") + ", " + System.getProperty("os.arch") + "), " + configurationController.getDatabaseType() + ", with charset " + Charset.defaultCharset() + ".");

        String encodingWarning = defaultEncodingMismatchWarning(Charset.defaultCharset(), System.getProperty("native.encoding"), System.getProperty("ca.uhn.hl7v2.llp.charset"));
        if (encodingWarning != null) {
            logger.warn(encodingWarning);
        }

        if (webServer != null) {
            String httpUrl = null;
            if (isUsingHttp()) {
                httpUrl = getWebServerUrl("http://", mirthProperties.getString("http.host", "0.0.0.0"), mirthProperties.getInt("http.port"), mirthProperties.getString("http.contextpath"));
            }
            String httpsUrl = getWebServerUrl("https://", mirthProperties.getString("https.host", "0.0.0.0"), mirthProperties.getInt("https.port"), mirthProperties.getString("http.contextpath"));

            logger.info("Web server running at " + (httpUrl != null ? httpUrl + " and " : "") + httpsUrl);
        }
    }

    /**
     * Builds a startup warning (or null) when the JVM default charset differs from the host's native
     * encoding. Connectors set to DEFAULT_ENCODING follow {@link Charset#defaultCharset()}, which JEP
     * 400 made UTF-8 on Java 18+ regardless of the host; on a server migrated from a Java-17-or-earlier
     * install this silently changes how those connectors decode. The {@code native.encoding} system
     * property (added in Java 17) reports the host encoding the old default would have used. Returns
     * null when the two agree, when {@code native.encoding} is unavailable, or when the operator has
     * already pinned a default encoding ({@code configuredEncoding}).
     */
    static String defaultEncodingMismatchWarning(Charset defaultCharset, String nativeEncoding, String configuredEncoding) {
        // The operator has explicitly pinned a default encoding (IRT-1913 server.defaultencoding or
        // the legacy ca.uhn.hl7v2.llp.charset, exported to this system property before startup). That
        // pinned charset overrides Charset.defaultCharset() for DEFAULT_ENCODING connectors, so there
        // is nothing to warn about - and warning would misstate what those connectors actually use.
        if (StringUtils.isNotBlank(configuredEncoding)) {
            return null;
        }

        if (StringUtils.isBlank(nativeEncoding)) {
            return null;
        }

        try {
            if (defaultCharset.equals(Charset.forName(nativeEncoding))) {
                return null;
            }
        } catch (IllegalArgumentException e) {
            // native.encoding is not a resolvable charset name; fall through and surface it verbatim.
        }

        return "JVM default charset is " + defaultCharset.name() + " but the host (native) encoding is " + nativeEncoding + ". Connectors set to DEFAULT_ENCODING will decode and encode using " + defaultCharset.name() + ". If this server was migrated from a Java-17-or-earlier install where the default differed, set an explicit Encoding on those connectors, or set server.defaultencoding (legacy alias: ca.uhn.hl7v2.llp.charset) in mirth.properties.";
    }

    private boolean isUsingHttp() {
        return mirthProperties.containsKey("http.port") && mirthProperties.getInt("http.port") > 0;
    }

    private String getWebServerUrl(String prefix, String host, int port, String contextPath) {
        if (StringUtils.equals(host, "0.0.0.0") || StringUtils.equals(host, "::")) {
            try {
                host = NetworkUtil.getIpv4HostAddress();
            } catch (Exception e) {
                host = "localhost";
            }
        } else if (StringUtils.isEmpty(host)) {
            host = "localhost";
        }

        if (!StringUtils.startsWith(contextPath, "/")) {
            contextPath = "/" + contextPath;
        }

        if (!StringUtils.endsWith(contextPath, "/")) {
            contextPath = contextPath + "/";
        }

        return prefix + host + ":" + port + contextPath;
    }

    /**
     * Test a port to see if it is already in use.
     * 
     * @param port
     *            The port to test.
     * @param name
     *            A friendly name to display in case of an error.
     * @return
     */
    private boolean testPort(String host, String port, String name) {
        ServerSocket socket = null;

        try {
            if (StringUtils.equals(host, "0.0.0.0") || StringUtils.equals(host, "::")) {
                socket = new ServerSocket(Integer.parseInt(port));
            } else {
                socket = new ServerSocket(Integer.parseInt(port), 0, InetAddress.getByName(host));
            }
        } catch (NumberFormatException ex) {
            logger.error(name + " port is invalid: " + port);
            return false;
        } catch (IOException ex) {
            logger.error(name + " port is already in use: " + port);
            return false;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException e) {
                    logger.error("Could not close test socket for " + name + ": " + port);
                    return false;
                }
            }
        }

        return true;
    }

    private void initializeLogging() {
        // Route all System.err messages to log4j error
        System.setErr(new PrintStream(new LogOutputStream()));
        // Route all java.util.logging.Logger output to log4j
        JuliToLog4JService.getInstance().start();

        // Add a custom filter to appenders to suppress SAXParser warnings introduced in 7u40 (MIRTH-3548)
        Logger rootLogger = LogManager.getRootLogger();
        if (rootLogger instanceof org.apache.logging.log4j.core.Logger) {
            for (Appender appender : ((org.apache.logging.log4j.core.Logger) rootLogger).getAppenders().values()) {
                if (appender instanceof Filterable) {
                    ((Filterable) appender).addFilter(new MirthLog4jFilter());
                }
            }
        }
    }

    private class UsageSenderTask extends TimerTask {
        @Override
        public void run() {
            boolean isSent = ConnectServiceUtil.sendStatistics(configurationController.getServerId(), configurationController.getServerVersion(), true, usageController.createUsageStats(null), configurationController.getHttpsClientProtocols(), configurationController.getHttpsCipherSuites());
            if (isSent) {
                UpdateSettings settings = new UpdateSettings();
                settings.setLastStatsTime(System.currentTimeMillis());
                try {
                    configurationController.setUpdateSettings(settings);
                } catch (ControllerException e) {
                }
            }
        }
    }
}
