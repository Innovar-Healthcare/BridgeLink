package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.junit.Test;

/**
 * A new install starts with the mail server name check on: every database's create script seeds
 * the setting as 1. Upgraded databases get no row, which the server reads as off.
 */
public class DatabaseSeedSmtpCheckServerIdentityTest {

    private static final String[] DATABASES = { "derby", "mysql", "oracle", "postgres", "sqlserver" };

    private static final Pattern SEED_ROW = Pattern.compile("INSERT\\s+INTO\\s+CONFIGURATION\\s*\\(\\s*CATEGORY\\s*,\\s*NAME\\s*,\\s*VALUE\\s*\\)\\s*VALUES\\s*\\(\\s*'core'\\s*,\\s*'smtp\\.checkserveridentity'\\s*,\\s*'1'\\s*\\)", Pattern.CASE_INSENSITIVE);

    @Test
    public void everyCreateScriptSeedsTheCheckOn() throws Exception {
        for (String database : DATABASES) {
            String script = FileUtils.readFileToString(new File("dbconf/" + database + "/" + database + "-database.sql"), StandardCharsets.UTF_8);
            assertTrue(database + "-database.sql seeds smtp.checkserveridentity as 1", SEED_ROW.matcher(script).find());
        }
    }
}
