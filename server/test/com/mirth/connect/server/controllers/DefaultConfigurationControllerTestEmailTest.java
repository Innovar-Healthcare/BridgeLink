package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import java.util.Properties;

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
import com.mirth.connect.util.ConnectionTestResponse;

/**
 * The server test email follows the value sent in its request when there is one (WebAdmin's
 * unsaved checkbox), and the stored setting otherwise (the SMTP Sender's Send Test Email and the
 * Swing Administrator, which send no such value).
 */
public class DefaultConfigurationControllerTestEmailTest {

    private static final String SETTING = "smtp.checkserveridentity";
    private static final String REQUEST_PROPERTY = "checkServerIdentity";
    private static final String CHECK_SERVER_IDENTITY = "mail.smtp.ssl.checkserveridentity";

    private static ConfigurationController configurationController;

    @BeforeClass
    public static void setupClass() throws Exception {
        ControllerFactory controllerFactory = mock(ControllerFactory.class);
        configurationController = mock(ConfigurationController.class);
        when(controllerFactory.createConfigurationController()).thenReturn(configurationController);
        when(controllerFactory.createScriptController()).thenReturn(mock(ScriptController.class));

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
    public void followsStoredSettingWhenRequestSendsNoValue() throws Exception {
        storedSetting("1");
        assertEquals("stored setting on", "true", checkServerIdentityOnTestEmail(null));

        storedSetting("0");
        assertNull("stored setting off", checkServerIdentityOnTestEmail(null));

        storedSetting(null);
        assertNull("no stored setting", checkServerIdentityOnTestEmail(null));
    }

    @Test
    public void requestValueWinsOverStoredSetting() throws Exception {
        storedSetting("0");
        assertEquals("request on, stored off", "true", checkServerIdentityOnTestEmail("true"));

        storedSetting("1");
        assertNull("request off, stored on", checkServerIdentityOnTestEmail("false"));
    }

    private void storedSetting(String value) {
        when(configurationController.getProperty("core", SETTING)).thenReturn(value);
    }

    private String checkServerIdentityOnTestEmail(String requestValue) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("host", "mail.example.test");
        properties.setProperty("port", "465");
        properties.setProperty("encryption", "ssl");
        properties.setProperty("timeout", "5000");
        properties.setProperty("authentication", "false");
        properties.setProperty("toAddress", "recipient@example.test");
        properties.setProperty("fromAddress", "sender@example.test");
        if (requestValue != null) {
            properties.setProperty(REQUEST_PROPERTY, requestValue);
        }

        try (MockedStatic<Transport> transport = Mockito.mockStatic(Transport.class)) {
            ConnectionTestResponse response = new DefaultConfigurationController().sendTestEmail(properties);
            assertEquals(response.getMessage(), ConnectionTestResponse.Type.SUCCESS, response.getType());

            ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
            transport.verify(() -> Transport.send(sent.capture()));
            return sent.getValue().getSession().getProperty(CHECK_SERVER_IDENTITY);
        }
    }
}
