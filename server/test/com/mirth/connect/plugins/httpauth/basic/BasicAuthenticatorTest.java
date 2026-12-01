package com.mirth.connect.plugins.httpauth.basic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.jetty.http.HttpHeader;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import com.mirth.connect.donkey.model.message.ConnectorMessage;
import com.mirth.connect.donkey.server.channel.Channel;
import com.mirth.connect.donkey.server.channel.Connector;
import com.mirth.connect.donkey.util.MessageMaps;
import com.mirth.connect.plugins.httpauth.AuthenticationResult;
import com.mirth.connect.plugins.httpauth.AuthenticationResult.AuthStatus;
import com.mirth.connect.plugins.httpauth.RequestInfo;

public class BasicAuthenticatorTest {

    private static final String REALM = "My Realm";

    // Russian for "password": Cyrillic, so outside ISO-8859-1
    private static final String NON_LATIN1_PASSWORD = "\u043f\u0430\u0440\u043e\u043b\u044c";
    // "cafe" with an acute e: inside ISO-8859-1, with different bytes in UTF-8
    private static final String LATIN1_PASSWORD = "caf\u00e9";

    BasicAuthenticator authenticator;
    Connector connector;
    Channel channel;
    BasicAuthenticatorProvider provider;
    CustomMessageMap messageMap;
    BasicHttpAuthProperties props;

    @Before
    public void setup() {
        connector = Mockito.mock(Connector.class);
        channel = Mockito.mock(Channel.class);
        doReturn(channel).when(connector).getChannel();
        doReturn("Test Channel").when(channel).getName();
        provider = Mockito.mock(BasicAuthenticatorProvider.class);
        doReturn(connector).when(provider).getConnector();
        messageMap = new CustomMessageMap();
        messageMap.map = new HashMap<>();
        authenticator = new BasicAuthenticator(provider, messageMap);
        props = new BasicHttpAuthProperties();
        doReturn(props).when(provider).getProperties();
    }

    @Test
    public void testGetCredentailsFromMap() {
        Map<String, String> credentials = new HashMap<>();
        credentials.put("user", "name");
        credentials.put("pass", "123");
        props.setCredentialsMap(credentials);

        Map<String, String> result = authenticator.getCredentials(props);
        assertEquals(credentials, result);
    }

    @Test
    public void testGetCredentailsFromVariable() {
        Map<String, String> credentials = new HashMap<>();
        credentials.put("user", "name");
        credentials.put("pass", "123");
        messageMap.map.put("myVar", credentials);
        props.setCredentialsVariable("myVar");
        props.setUseCredentialsVariable(true);

        Map<String, String> result = authenticator.getCredentials(props);
        assertEquals(credentials, result);
    }

    @Test
    public void testGetCredentialsFromVariableWithNonStringValues() {
        Map<Object, Object> credentials = new HashMap<>();
        credentials.put("user", "name");
        credentials.put("pass", "123");
        credentials.put("numValue", 1);
        credentials.put(4, 4);
        messageMap.map.put("myVar", credentials);
        props.setCredentialsVariable("myVar");
        props.setUseCredentialsVariable(true);

        HashMap<String, String> expected = new HashMap<>();
        expected.put("user", "name");
        expected.put("pass", "123");
        expected.put("numValue", "1");
        expected.put("4", "4");
        Map<String, String> result = authenticator.getCredentials(props);
        assertEquals(expected, result);
    }

    @Test
    public void testGetCredentialsFromMapWhenBothMapAndVariableAreSet() {
        Map<Object, Object> credentialsFromVar = new HashMap<>();
        credentialsFromVar.put("user", "name");
        credentialsFromVar.put("pass", "123");
        messageMap.map.put("myVar", credentialsFromVar);
        props.setCredentialsVariable("myVar");
        Map<String, String> credentialsMap = new HashMap<>();
        credentialsMap.put("user", "name");
        credentialsMap.put("pass", "123");
        props.setCredentialsMap(credentialsMap);
        props.setUseCredentialsVariable(false);

        Map<String, String> result = authenticator.getCredentials(props);
        assertEquals(credentialsMap, result);
    }

    @Test
    public void testGetCredentialsFromVariableWhenBothMapAndVariableAreSet() {
        Map<Object, Object> credentialsFromVar = new HashMap<>();
        credentialsFromVar.put("user", "name");
        credentialsFromVar.put("pass", "123");
        messageMap.map.put("myVar", credentialsFromVar);
        props.setCredentialsVariable("myVar");
        Map<String, String> credentialsMap = new HashMap<>();
        credentialsMap.put("user", "name");
        credentialsMap.put("pass", "123");
        props.setCredentialsMap(credentialsMap);
        props.setUseCredentialsVariable(false);

        Map<String, String> result = authenticator.getCredentials(props);
        assertEquals(credentialsFromVar, result);
    }

    @Test
    public void testGetEmptyMapWhenCredentialsVariableDoesNotExist() {
        props.setCredentialsVariable("doesn't exist");
        props.setUseCredentialsVariable(true);
        Map<String, String> result = authenticator.getCredentials(props);
        assertTrue(result.isEmpty());
    }

    @Test
    public void testAsciiCredentialsLogIn() {
        storeCredentials("alice", "secret");

        AuthenticationResult result = login("alice", "secret", StandardCharsets.UTF_8);
        assertEquals(AuthStatus.SUCCESS, result.getStatus());
        assertEquals("alice", result.getUsername());
    }

    @Test
    public void testWrongPasswordIsRefused() {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.CHALLENGED, login("alice", "not-the-secret", StandardCharsets.UTF_8).getStatus());
    }

    @Test
    public void testUnknownUsernameIsRefused() {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.CHALLENGED, login("bob", "secret", StandardCharsets.UTF_8).getStatus());
    }

    @Test
    public void testMissingAuthorizationIsChallenged() {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.CHALLENGED, authenticator.authenticate(request(null)).getStatus());
    }

    @Test
    public void testCredentialsWithoutColonAreChallenged() {
        storeCredentials("alice", "secret");

        String credentials = Base64.getEncoder().encodeToString("alicesecret".getBytes(StandardCharsets.UTF_8));
        assertEquals(AuthStatus.CHALLENGED, authenticator.authenticate(request("Basic " + credentials)).getStatus());
    }

    @Test
    public void testUtf8ClientWithNonLatin1PasswordLogsIn() {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login("alice", NON_LATIN1_PASSWORD, StandardCharsets.UTF_8).getStatus());
    }

    @Test
    public void testQuestionMarksForNonLatin1PasswordAreRefused() {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.CHALLENGED, login("alice", "??????", StandardCharsets.ISO_8859_1).getStatus());
    }

    @Test
    public void testLatin1PasswordSentAsUtf8LogsIn() {
        storeCredentials("alice", LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login("alice", LATIN1_PASSWORD, StandardCharsets.UTF_8).getStatus());
    }

    @Test
    public void testLatin1PasswordSentAsIso88591LogsIn() {
        storeCredentials("alice", LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login("alice", LATIN1_PASSWORD, StandardCharsets.ISO_8859_1).getStatus());
    }

    @Test
    public void testUtf8UsernameFindsItsEntry() {
        // "Jose" with an acute e
        String username = "Jos\u00e9";
        storeCredentials(username, "secret");

        AuthenticationResult result = login(username, "secret", StandardCharsets.UTF_8);
        assertEquals(AuthStatus.SUCCESS, result.getStatus());
        assertEquals(username, result.getUsername());
    }

    @Test
    public void testChallengeOffersUtf8Charset() {
        AuthenticationResult result = authenticator.authenticate(request(null));
        String header = result.getResponseHeaders().get(HttpHeader.WWW_AUTHENTICATE.asString()).get(0);

        assertEquals("Basic realm=\"" + REALM + "\", charset=\"UTF-8\"", header);
    }

    private void storeCredentials(String username, String password) {
        Map<String, String> credentials = new HashMap<>();
        credentials.put(username, password);
        props.setCredentialsMap(credentials);
    }

    /**
     * Sends the username and password the way a client that encodes credentials in the given
     * charset would.
     */
    private AuthenticationResult login(String username, String password, Charset charset) {
        String credentials = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(charset));
        return authenticator.authenticate(request("Basic " + credentials));
    }

    private static RequestInfo request(String authorization) {
        Map<String, List<String>> headers = new HashMap<>();
        if (authorization != null) {
            headers.put(HttpHeader.AUTHORIZATION.asString(), Collections.singletonList(authorization));
        }
        return new RequestInfo("127.0.0.1", 50000, "127.0.0.1", 8080, "HTTP/1.1", "POST", "/", headers, null, () -> new byte[0]);
    }

    class CustomMessageMap extends MessageMaps {
        protected Map<Object, Object> map;

        public CustomMessageMap(Map<Object, Object> map) {
            this.map = map;
        }

        public CustomMessageMap() {}

        @Override
        public Object get(String key, ConnectorMessage connectorMessage, boolean includeResponseMap) {
            return map.get(key);
        }
    }
}
