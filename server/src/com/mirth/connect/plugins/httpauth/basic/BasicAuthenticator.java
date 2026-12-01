/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 * 
 * http://www.mirthcorp.com
 * 
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.plugins.httpauth.basic;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import org.apache.commons.codec.binary.Base64;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jetty.http.HttpHeader;

import com.mirth.connect.donkey.util.MessageMaps;
import com.mirth.connect.plugins.httpauth.AuthenticationResult;
import com.mirth.connect.plugins.httpauth.Authenticator;
import com.mirth.connect.plugins.httpauth.RequestInfo;
import com.mirth.connect.server.channel.MirthMessageMaps;
import com.mirth.connect.server.util.TemplateValueReplacer;

public class BasicAuthenticator extends Authenticator {

    private BasicAuthenticatorProvider provider;
    private TemplateValueReplacer replacer = new TemplateValueReplacer();
    protected Logger logger = LogManager.getLogger(this.getClass());
    private MessageMaps messageMaps;

    public BasicAuthenticator(BasicAuthenticatorProvider provider) {
        this.provider = provider;
        this.messageMaps = new MirthMessageMaps(provider.getConnector().getChannelId());
    }

    BasicAuthenticator(BasicAuthenticatorProvider provider, MessageMaps messageMaps) {
        this.provider = provider;
        this.messageMaps = messageMaps;
    }

    @Override
    public AuthenticationResult authenticate(RequestInfo request) {
        BasicHttpAuthProperties properties = getReplacedProperties(request);
        List<String> authHeaderList = request.getHeaders().get(HttpHeader.AUTHORIZATION.asString());

        if (CollectionUtils.isNotEmpty(authHeaderList)) {
            String authHeader = StringUtils.trimToEmpty(authHeaderList.iterator().next());

            int index = authHeader.indexOf(' ');
            if (index > 0) {
                String method = authHeader.substring(0, index);
                if (StringUtils.equalsIgnoreCase(method, "Basic")) {
                    // Get the raw, colon-separated credentials from the Base64-encoded ones
                    byte[] credentialBytes = Base64.decodeBase64(StringUtils.trim(authHeader.substring(index)));
                    Map<String, String> credentialsSource = getCredentials(properties);

                    /*
                     * The header does not say which charset the client encoded the credentials in,
                     * so each charset it may have used is tried: UTF-8, which the challenge offers,
                     * then ISO-8859-1 for clients that ignore it. Each reading is the client's own
                     * bytes in a real charset, so a client still has to know the password.
                     */
                    for (String credentials : readings(credentialBytes)) {
                        // Split on ':' to get the username and password
                        int colon = credentials.indexOf(':');
                        if (colon > 0) {
                            String username = credentials.substring(0, colon);
                            String password = credentials.substring(colon + 1);

                            // Return successful result if the passwords match
                            if (StringUtils.equals(password, credentialsSource.get(username))) {
                                return AuthenticationResult.Success(username, properties.getRealm());
                            }
                        }
                    }
                }
            }
        }

        // Return authentication challenge. RFC 7617 writes the charset parameter quoted.
        return AuthenticationResult.Challenged("Basic realm=\"" + properties.getRealm() + "\", charset=\"UTF-8\"");
    }

    /**
     * Returns the readings of the decoded credentials to try, UTF-8 first. UTF-8 is decoded
     * strictly, so bytes that are not valid UTF-8 give no UTF-8 reading. ISO-8859-1 maps every
     * byte to a character, so it always gives one. ASCII credentials read the same in both and are
     * tried once.
     */
    private static List<String> readings(byte[] credentials) {
        List<String> readings = new ArrayList<String>(2);
        try {
            readings.add(StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(credentials))
                .toString());
        } catch (CharacterCodingException e) {
            // Not valid UTF-8, so the client did not send UTF-8
        }
        String latin1 = new String(credentials, StandardCharsets.ISO_8859_1);
        if (!readings.contains(latin1)) {
            readings.add(latin1);
        }
        return readings;
    }

    private BasicHttpAuthProperties getReplacedProperties(RequestInfo request) {
        BasicHttpAuthProperties properties = new BasicHttpAuthProperties((BasicHttpAuthProperties) provider.getProperties());
        String channelId = provider.getConnector().getChannelId();
        String channelName = provider.getConnector().getChannel().getName();
        Map<String, Object> map = new HashMap<String, Object>();
        request.populateMap(map);

        properties.setRealm(replacer.replaceValues(properties.getRealm(), channelId, channelName, map));

        Map<String, String> credentials = new LinkedHashMap<String, String>();
        for (Entry<String, String> entry : properties.getCredentialsMap().entrySet()) {
            String username = replacer.replaceValues(entry.getKey(), channelId, channelName, map);
            if (StringUtils.isNotBlank(username)) {
                credentials.put(username, replacer.replaceValues(entry.getValue(), channelId, channelName, map));
            }
        }
        properties.setCredentialsMap(credentials);

        properties.setCredentialsVariable(replacer.replaceValues(properties.getCredentialsVariable()));

        return properties;
    }

    protected Map<String, String> getCredentials(BasicHttpAuthProperties properties) {
        Map<String, String> credentialsSource;

        if (properties.isUseCredentialsVariable()) {
            credentialsSource = new HashMap<>();

            try {
                Map<?, ?> source = (Map<?, ?>) messageMaps.get(properties.getCredentialsVariable(), null);

                if (source != null) {
                    for (Entry<?, ?> entry : source.entrySet()) {
                        credentialsSource.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                } else {
                    logger.warn("Credentials map variable '" + properties.getCredentialsVariable() + "' not found.");
                }
            } catch (Exception e) {
                logger.warn("Error getting credentials from map '" + properties.getCredentialsVariable() + "'.", e);
            }
        } else {
            credentialsSource = properties.getCredentialsMap();
        }

        return credentialsSource;
    }
}