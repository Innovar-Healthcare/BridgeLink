package com.mirth.connect.plugins.httpauth.digest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

public class DigestAuthenticatorTest {

    private static final String REALM = "My Realm";
    private static final String URI = "/";
    private static final String METHOD = "POST";
    private static final String CLIENT_NONCE = "0a4f113b";
    private static final String NONCE_COUNT = "00000001";
    private static final byte[] ENTITY = "<request>invented body</request>".getBytes(StandardCharsets.US_ASCII);

    // Russian for "password": Cyrillic, so outside ISO-8859-1
    private static final String NON_LATIN1_PASSWORD = "\u043f\u0430\u0440\u043e\u043b\u044c";
    // "cafe" with an acute e: inside ISO-8859-1, with different bytes in UTF-8
    private static final String LATIN1_PASSWORD = "caf\u00e9";

    DigestAuthenticator authenticator;
    Connector connector;
    Channel channel;
    DigestAuthenticatorProvider provider;
    CustomMessageMap messageMap;
    DigestHttpAuthProperties props;

    @Before
    public void setup() {
        connector = Mockito.mock(Connector.class);
        channel = Mockito.mock(Channel.class);
        doReturn(channel).when(connector).getChannel();
        doReturn("Test Channel").when(channel).getName();
        provider = Mockito.mock(DigestAuthenticatorProvider.class);
        doReturn(connector).when(provider).getConnector();
        messageMap = new CustomMessageMap();
        messageMap.map = new HashMap<>();
        authenticator = new DigestAuthenticator(provider, messageMap);
        props = new DigestHttpAuthProperties();
        // The default opaque is a template; a plain value keeps the template engine out of these tests
        props.setOpaque("");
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
    public void testAsciiPasswordWithMd5AndAuthLogsIn() throws Exception {
        storeCredentials("alice", "secret");

        AuthenticationResult result = login(ascii("alice"), ascii("secret"), "MD5", "auth");
        assertEquals(AuthStatus.SUCCESS, result.getStatus());
        assertEquals("alice", result.getUsername());
    }

    @Test
    public void testAsciiPasswordWithMd5SessLogsIn() throws Exception {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), ascii("secret"), "MD5-sess", "auth").getStatus());
    }

    @Test
    public void testAsciiPasswordWithAuthIntLogsIn() throws Exception {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), ascii("secret"), "MD5", "auth-int").getStatus());
    }

    @Test
    public void testAsciiPasswordWithoutQopLogsIn() throws Exception {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), ascii("secret"), null, null).getStatus());
    }

    @Test
    public void testWrongPasswordIsRefused() throws Exception {
        storeCredentials("alice", "secret");

        assertEquals(AuthStatus.CHALLENGED, login(ascii("alice"), ascii("not-the-secret"), "MD5", "auth").getStatus());
    }

    @Test
    public void testPasswordThatCannotBeEncodedNeverMatches() throws Exception {
        // A lone surrogate cannot be encoded in UTF-8 or ISO-8859-1
        storeCredentials("alice", "\uD800abc");

        // The substitute a lenient encoder writes, as a client hashing ISO-8859-1 would send it
        assertEquals(AuthStatus.CHALLENGED, login(ascii("alice"), "?abc".getBytes(StandardCharsets.ISO_8859_1), "MD5", "auth").getStatus());
        // The UTF-8 replacement character in place of the surrogate
        assertEquals(AuthStatus.CHALLENGED, login(ascii("alice"), "\ufffdabc".getBytes(StandardCharsets.UTF_8), "MD5", "auth").getStatus());
    }

    @Test
    public void testUtf8ClientWithNonLatin1PasswordLogsIn() throws Exception {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), NON_LATIN1_PASSWORD.getBytes(StandardCharsets.UTF_8), "MD5", "auth").getStatus());
    }

    @Test
    public void testUtf8NonLatin1PasswordWithMd5SessLogsIn() throws Exception {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), NON_LATIN1_PASSWORD.getBytes(StandardCharsets.UTF_8), "MD5-sess", "auth").getStatus());
    }

    @Test
    public void testUtf8NonLatin1PasswordWithAuthIntLogsIn() throws Exception {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), NON_LATIN1_PASSWORD.getBytes(StandardCharsets.UTF_8), "MD5", "auth-int").getStatus());
    }

    @Test
    public void testQuestionMarksForNonLatin1PasswordAreRefused() throws Exception {
        storeCredentials("alice", NON_LATIN1_PASSWORD);

        assertEquals(AuthStatus.CHALLENGED, login(ascii("alice"), "??????".getBytes(StandardCharsets.ISO_8859_1), "MD5", "auth").getStatus());
    }

    @Test
    public void testLatin1PasswordHashedAsIso88591LogsIn() throws Exception {
        storeCredentials("alice", LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), LATIN1_PASSWORD.getBytes(StandardCharsets.ISO_8859_1), "MD5", "auth").getStatus());
    }

    @Test
    public void testLatin1PasswordHashedAsUtf8LogsIn() throws Exception {
        storeCredentials("alice", LATIN1_PASSWORD);

        assertEquals(AuthStatus.SUCCESS, login(ascii("alice"), LATIN1_PASSWORD.getBytes(StandardCharsets.UTF_8), "MD5", "auth").getStatus());
    }

    @Test
    public void testUtf8UsernameFindsItsEntry() throws Exception {
        // "Jose" with an acute e
        String username = "Jos\u00e9";
        storeCredentials(username, "secret");

        AuthenticationResult result = login(username.getBytes(StandardCharsets.UTF_8), ascii("secret"), "MD5", "auth");
        assertEquals(AuthStatus.SUCCESS, result.getStatus());
        assertEquals(username, result.getUsername());
    }

    @Test
    public void testChallengeOffersUtf8Charset() throws Exception {
        String header = wwwAuthenticate(authenticator.authenticate(request(null)));

        assertTrue(header, header.contains("charset=UTF-8"));
        assertFalse(header, header.contains("charset=\"UTF-8\""));
        assertTrue(header, header.contains("realm=\"" + REALM + "\""));
    }

    @Test
    public void testWireCharacterAboveFfIsRefused() throws Exception {
        // The server receives one char per header byte, so this username cannot come off the wire
        String username = "\u0416";
        storeCredentials(username, "secret");

        // Hashed over the substitute a lenient encoder would write for the username
        String nonce = challenge();
        String header = authorization(username, "?".getBytes(StandardCharsets.ISO_8859_1), ascii("secret"), "MD5", "auth", nonce);
        assertEquals(AuthStatus.CHALLENGED, authenticator.authenticate(request(header)).getStatus());
    }

    private void storeCredentials(String username, String password) {
        Map<String, String> credentials = new HashMap<>();
        credentials.put(username, password);
        props.setCredentialsMap(credentials);
    }

    /**
     * Gets a fresh nonce, then answers it the way a client would with the given username and
     * password bytes.
     */
    private AuthenticationResult login(byte[] username, byte[] password, String algorithm, String qop) throws Exception {
        String nonce = challenge();
        return authenticator.authenticate(request(authorization(username, password, algorithm, qop, nonce)));
    }

    private String challenge() {
        AuthenticationResult result = authenticator.authenticate(request(null));
        assertEquals(AuthStatus.CHALLENGED, result.getStatus());
        Matcher matcher = Pattern.compile("nonce=\"([^\"]+)\"").matcher(wwwAuthenticate(result));
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static String wwwAuthenticate(AuthenticationResult result) {
        return result.getResponseHeaders().get(HttpHeader.WWW_AUTHENTICATE.asString()).get(0);
    }

    private static RequestInfo request(String authorization) {
        Map<String, List<String>> headers = new HashMap<>();
        if (authorization != null) {
            headers.put(HttpHeader.AUTHORIZATION.asString(), Collections.singletonList(authorization));
        }
        return new RequestInfo("127.0.0.1", 50000, "127.0.0.1", 8080, "HTTP/1.1", METHOD, URI, headers, null, () -> ENTITY);
    }

    /**
     * The header a client sends after hashing these username bytes. The server receives each
     * header byte as one char of the same value, so that is how the username is written here.
     */
    private static String authorization(byte[] username, byte[] password, String algorithm, String qop, String nonce) throws NoSuchAlgorithmException {
        return authorization(new String(username, StandardCharsets.ISO_8859_1), username, password, algorithm, qop, nonce);
    }

    private static String authorization(String wireUsername, byte[] hashedUsername, byte[] password, String algorithm, String qop, String nonce) throws NoSuchAlgorithmException {
        String ha1 = md5Hex(hashedUsername, ascii(REALM), password);
        if ("MD5-sess".equals(algorithm)) {
            ha1 = md5Hex(ascii(ha1), ascii(nonce), ascii(CLIENT_NONCE));
        }

        String ha2;
        if ("auth-int".equals(qop)) {
            ha2 = md5Hex(ascii(METHOD), ascii(URI), ascii(md5Hex(ENTITY)));
        } else {
            ha2 = md5Hex(ascii(METHOD), ascii(URI));
        }

        String response;
        if (qop == null) {
            response = md5Hex(ascii(ha1), ascii(nonce), ascii(ha2));
        } else {
            response = md5Hex(ascii(ha1), ascii(nonce), ascii(NONCE_COUNT), ascii(CLIENT_NONCE), ascii(qop), ascii(ha2));
        }

        StringBuilder header = new StringBuilder("Digest ");
        header.append("username=\"").append(wireUsername).append('"');
        header.append(", realm=\"").append(REALM).append('"');
        header.append(", nonce=\"").append(nonce).append('"');
        header.append(", uri=\"").append(URI).append('"');
        header.append(", response=\"").append(response).append('"');
        if (algorithm != null) {
            header.append(", algorithm=").append(algorithm);
        }
        if (qop != null) {
            header.append(", qop=").append(qop);
            header.append(", nc=").append(NONCE_COUNT);
            header.append(", cnonce=\"").append(CLIENT_NONCE).append('"');
        }
        return header.toString();
    }

    private static String md5Hex(byte[]... parts) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("MD5");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                md.update((byte) ':');
            }
            md.update(parts[i]);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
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
