package com.mirth.connect.server.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import javax.mail.Message;
import javax.mail.Transport;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;

/**
 * The server mail helper, which alerts, channel scripts and transformers and the commercial
 * plugins all send through, checks the mail server's certificate name only when the server
 * setting is on and the connection is encrypted.
 */
public class ServerSMTPConnectionTest {

    private static final String SETTING = "smtp.checkserveridentity";
    private static final String CHECK_SERVER_IDENTITY = "mail.smtp.ssl.checkserveridentity";

    private static ConfigurationController configurationController;

    @BeforeClass
    public static void setupClass() throws Exception {
        ControllerFactory controllerFactory = mock(ControllerFactory.class);
        configurationController = mock(ConfigurationController.class);
        when(controllerFactory.createConfigurationController()).thenReturn(configurationController);

        Injector injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                requestStaticInjection(ControllerFactory.class);
                bind(ControllerFactory.class).toInstance(controllerFactory);
            }
        });
        injector.getInstance(ControllerFactory.class);
    }

    @Before
    public void setup() {
        reset(configurationController);
        when(configurationController.getHttpsClientProtocols()).thenReturn(new String[] { "TLSv1.2" });
        when(configurationController.getHttpsCipherSuites()).thenReturn(new String[] { "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256" });
    }

    @Test
    public void checksServerNameForSslAndStartTlsWhenSettingIsOn() throws Exception {
        storedSetting("1");

        assertEquals("SSL with the setting on", "true", checkServerIdentityOnSend("SSL"));
        assertEquals("STARTTLS with the setting on", "true", checkServerIdentityOnSend("TLS"));
        // The Swing Administrator stores the encryption in lower case
        assertEquals("ssl with the setting on", "true", checkServerIdentityOnSend("ssl"));
        assertEquals("tls with the setting on", "true", checkServerIdentityOnSend("tls"));
    }

    @Test
    public void doesNotCheckServerNameWhenSettingIsOffOrMissing() throws Exception {
        storedSetting("0");
        assertNull("SSL with the setting off", checkServerIdentityOnSend("SSL"));
        assertNull("STARTTLS with the setting off", checkServerIdentityOnSend("TLS"));

        storedSetting(null);
        assertNull("SSL with no stored setting", checkServerIdentityOnSend("SSL"));
        assertNull("STARTTLS with no stored setting", checkServerIdentityOnSend("TLS"));
    }

    @Test
    public void settingChangesNothingWithoutEncryption() throws Exception {
        storedSetting("1");

        assertNull(checkServerIdentityOnSend("none"));
    }

    private void storedSetting(String value) {
        when(configurationController.getProperty("core", SETTING)).thenReturn(value);
    }

    private String checkServerIdentityOnSend(String secure) throws Exception {
        ServerSMTPConnection connection = new ServerSMTPConnection("mail.example.test", "465", 5000, false, secure, null, null, "sender@example.test");

        try (MockedStatic<Transport> transport = Mockito.mockStatic(Transport.class)) {
            connection.send("recipient@example.test", null, null, "sender@example.test", "Subject", "Body", null);

            ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
            transport.verify(() -> Transport.send(sent.capture()));
            return sent.getValue().getSession().getProperty(CHECK_SERVER_IDENTITY);
        }
    }
}
