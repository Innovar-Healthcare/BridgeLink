/*
 * Copyright (c) 2026 Innovar Healthcare. All rights reserved
 * This project is a fork of Mirth Connect by Nextgen Healthcare.
 * It has been modified and maintained independently by Innovar Healthcare.
 */

package com.mirth.connect.server.util;

import org.apache.commons.mail.Email;

import com.mirth.connect.model.ServerSettings;
import com.mirth.connect.server.controllers.ConfigurationController;

/**
 * Applies the server's SMTP server name check setting to an outbound email. With the setting on,
 * a mail server reached over SSL or STARTTLS must present a certificate issued for the host name
 * the email connects to.
 */
public class ServerSMTPIdentityCheck {

    /** The test email request property that carries an unsaved value of the setting. */
    public static final String TEST_EMAIL_PROPERTY = "checkServerIdentity";

    private ServerSMTPIdentityCheck() {}

    /**
     * Reads the stored setting. It is read on every call, not cached, so a change applies to the
     * next email on every server sharing the database. No stored row reads as off.
     */
    public static boolean isEnabled(ConfigurationController configurationController) {
        return "1".equals(configurationController.getProperty("core", ServerSettings.SMTP_CHECK_SERVER_IDENTITY));
    }

    /**
     * Asks the mail library to check the server's certificate name when the setting is on and the
     * encryption is SSL or STARTTLS ("TLS"), in any case. Must be called before the email's mail
     * session is first created, since commons-email copies the flag into the session only then.
     */
    public static void apply(Email email, String encryption, boolean enabled) {
        if (enabled && ("SSL".equalsIgnoreCase(encryption) || "TLS".equalsIgnoreCase(encryption))) {
            email.setSSLCheckServerIdentity(true);
        }
    }
}
