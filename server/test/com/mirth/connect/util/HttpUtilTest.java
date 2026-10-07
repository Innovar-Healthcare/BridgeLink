/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 * 
 * http://www.mirthcorp.com
 * 
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.http.ssl.SSLContexts;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.mirth.connect.donkey.model.message.ConnectorMessage;
import com.mirth.connect.donkey.util.MessageMaps;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

public class HttpUtilTest {

    private static final String FIXTURE_PATH = "/irt-2713";
    private static final String FIXTURE_BODY = "irt-2713 loopback fixture response";
    private static final String FIXTURE_ALIAS = "fixture";
    private static final char[] FIXTURE_PASSWORD = "irt-2713-test-only".toCharArray();

    private static HttpsServer fixtureServer;
    private static String fixtureUrl;
    private static SSLContext fixtureTrustContext;

    /**
     * IRT-2713: the success case of testExecuteGetRequest runs against a loopback HTTPS fixture so
     * the test needs no network. The self-signed certificate is generated here, held only in
     * in-memory keystores for the life of the forked test JVM, and never written to disk. Its SAN
     * covers the IPv4 literal 127.0.0.1 so that the DefaultHostnameVerifier installed by
     * HttpUtil.getHttpClient (hostnameVerification=true) accepts it. The client context trusts
     * exactly this one certificate.
     */
    @BeforeClass
    public static void startFixture() throws Exception {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048);
        KeyPair keyPair = keyPairGenerator.generateKeyPair();

        long now = System.currentTimeMillis();
        X500Name name = new X500Name("CN=localhost");
        JcaX509v3CertificateBuilder certificateBuilder = new JcaX509v3CertificateBuilder(name, new BigInteger(50, new SecureRandom()), new Date(now - 3600000L), new Date(now + 86400000L), name, keyPair.getPublic());
        certificateBuilder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] { new GeneralName(GeneralName.iPAddress, "127.0.0.1"), new GeneralName(GeneralName.dNSName, "localhost") }));
        X509CertificateHolder holder = certificateBuilder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate()));
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(holder);

        // Server side: key and certificate in an in-memory keystore, no client authentication
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(FIXTURE_ALIAS, keyPair.getPrivate(), FIXTURE_PASSWORD, new java.security.cert.Certificate[] { certificate });
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, FIXTURE_PASSWORD);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagerFactory.getKeyManagers(), null, null);

        // Bind to the literal loopback address only, on an ephemeral port
        fixtureServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixtureServer.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        fixtureServer.createContext(FIXTURE_PATH, exchange -> {
            byte[] body = FIXTURE_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        fixtureServer.start();
        fixtureUrl = "https://127.0.0.1:" + fixtureServer.getAddress().getPort() + FIXTURE_PATH;

        // Client side: trust exactly the fixture certificate and nothing else
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry(FIXTURE_ALIAS, certificate);
        fixtureTrustContext = SSLContexts.custom().loadTrustMaterial(trustStore, null).build();
    }

    @AfterClass
    public static void stopFixture() {
        if (fixtureServer != null) {
            fixtureServer.stop(0);
        }
    }

    @Test
    public void testExecuteGetRequest() throws Exception {
        // Test GET request to the loopback HTTPS fixture, with hostname verification on
        assertEquals(FIXTURE_BODY, HttpUtil.doExecuteGetRequest(fixtureUrl, 30000, true, MirthSSLUtil.DEFAULT_HTTPS_CLIENT_PROTOCOLS, MirthSSLUtil.DEFAULT_HTTPS_CIPHER_SUITES, fixtureTrustContext));

        // Test GET request to fake website
        try {
            HttpUtil.doExecuteGetRequest("https://www." + UUID.randomUUID().toString() + UUID.randomUUID().toString() + ".com", 30000, true, MirthSSLUtil.DEFAULT_HTTPS_CLIENT_PROTOCOLS, MirthSSLUtil.DEFAULT_HTTPS_CIPHER_SUITES, fixtureTrustContext);
            fail("Exception should have been thrown");
        } catch (Exception e) {
        }
    }

    /**
     * IRT-2713: proves the success case passes because the test explicitly trusts the fixture
     * certificate, not because some layer accepts any certificate. The JDK default trust store
     * cannot contain a per-run self-signed certificate, so the request must fail, and the failure
     * must be a TLS one. Without the cause-chain check, connection refused or a timeout would pass
     * as a trust rejection.
     */
    @Test
    public void testExecuteGetRequestRejectsUntrustedCertificate() throws Exception {
        try {
            HttpUtil.doExecuteGetRequest(fixtureUrl, 30000, true, MirthSSLUtil.DEFAULT_HTTPS_CLIENT_PROTOCOLS, MirthSSLUtil.DEFAULT_HTTPS_CIPHER_SUITES, SSLContexts.createDefault());
            fail("expected the untrusted fixture certificate to be rejected");
        } catch (Exception e) {
            assertTrue("expected an SSLException in the cause chain but got " + e.toString(), ExceptionUtils.indexOfType(e, javax.net.ssl.SSLException.class) >= 0);
        }
    }

    @Test
    public void testMapOrderPreserved() {
        final String MAP_KEY = "MyMap";

        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("First", 1);
        initial.put("Second", 2);
        initial.put("Third", 3);

        ConnectorMessage cm = new ConnectorMessage();
        cm.getSourceMap().put(MAP_KEY, initial);

        Map<?, ?> copied = HttpUtil.getTableMap(MAP_KEY, new MessageMaps(), cm);
        assertArrayEquals("Failed to preserve key order", initial.keySet().toArray(), copied.keySet().toArray());
    }
}
