package com.mirth.connect.connectors.smtp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import java.util.Properties;

import org.apache.commons.mail.Email;
import org.apache.commons.mail.SimpleEmail;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;

/**
 * The SMTP Sender asks the mail library to check the mail server's certificate name only when
 * the server setting is on and the connection is encrypted, and reads the setting on every send.
 */
public class DefaultSmtpConfigurationTest {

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
    }

    @Test
    public void checksServerNameForSslAndStartTlsWhenSettingIsOn() throws Exception {
        storedSetting("1");
        DefaultSmtpConfiguration configuration = new DefaultSmtpConfiguration();

        assertEquals("SSL with the setting on", "true", sessionProperties(configuration, "SSL").getProperty(CHECK_SERVER_IDENTITY));
        assertEquals("STARTTLS with the setting on", "true", sessionProperties(configuration, "TLS").getProperty(CHECK_SERVER_IDENTITY));
    }

    @Test
    public void doesNotCheckServerNameWhenSettingIsOffOrMissing() throws Exception {
        DefaultSmtpConfiguration configuration = new DefaultSmtpConfiguration();

        storedSetting("0");
        assertNull("SSL with the setting off", sessionProperties(configuration, "SSL").getProperty(CHECK_SERVER_IDENTITY));
        assertNull("STARTTLS with the setting off", sessionProperties(configuration, "TLS").getProperty(CHECK_SERVER_IDENTITY));

        storedSetting(null);
        assertNull("SSL with no stored setting", sessionProperties(configuration, "SSL").getProperty(CHECK_SERVER_IDENTITY));
        assertNull("STARTTLS with no stored setting", sessionProperties(configuration, "TLS").getProperty(CHECK_SERVER_IDENTITY));
    }

    @Test
    public void settingChangesNothingWithoutEncryption() throws Exception {
        storedSetting("1");
        DefaultSmtpConfiguration configuration = new DefaultSmtpConfiguration();

        assertNull(sessionProperties(configuration, "none").getProperty(CHECK_SERVER_IDENTITY));
    }

    @Test
    public void readsSettingOnEverySendNotAtDeploy() throws Exception {
        DefaultSmtpConfiguration configuration = new DefaultSmtpConfiguration();

        storedSetting("0");
        Properties beforeChange = sessionProperties(configuration, "SSL");

        storedSetting("1");
        Properties afterChange = sessionProperties(configuration, "SSL");

        assertNull("first email, setting off", beforeChange.getProperty(CHECK_SERVER_IDENTITY));
        assertEquals("next email, after the setting was turned on", "true", afterChange.getProperty(CHECK_SERVER_IDENTITY));
    }

    private void storedSetting(String value) {
        when(configurationController.getProperty("core", SETTING)).thenReturn(value);
    }

    private Properties sessionProperties(DefaultSmtpConfiguration configuration, String encryption) throws Exception {
        SmtpDispatcherProperties props = new SmtpDispatcherProperties();
        props.setEncryption(encryption);

        Email email = new SimpleEmail();
        email.setHostName("mail.example.test");
        configuration.configureEncryption(props, email);
        return email.getMailSession().getProperties();
    }
}
