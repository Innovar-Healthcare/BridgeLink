/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.connectors.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;

import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EventController;

/**
 * <b>Integration tests</b> for how the HTTP Listener's Jetty connector parses chunked request
 * bodies (IRT-2544).
 *
 * <p>These tests start a real Jetty 12 server on a loopback port, configured through
 * {@link DefaultHttpConfiguration#configureReceiver} (the production code path), and write raw
 * bytes over a socket, because no HTTP client library will produce the malformed framing under
 * test.
 *
 * <p>CVE-2026-19203: Jetty up to 12.0.37 accepted a bare LF as the end of a chunk-size line, which
 * lets a request be smuggled past a front-end proxy that parses the line differently. Jetty 12.0.38
 * removed {@code LF_CHUNK_TERMINATION} from the default {@code RFC7230} compliance mode, so a bare
 * LF anywhere in chunked framing (chunk-size line, after chunk data, trailers) is now rejected with
 * HTTP 400. Core does not set an {@code HttpCompliance} mode and relies on that default.
 *
 * <p>The two rejection cases fail on Jetty 12.0.33 and pass on 12.0.40. The two acceptance cases
 * pass on both: the CRLF case shows the server itself works, so a failure in the rejection cases is
 * about framing, and the bare-LF-headers case pins that the stricter check stops at chunk framing.
 */
public class HttpListenerChunkedFramingTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final int SOCKET_TIMEOUT_MS = 10_000;
    private static final Pattern STATUS_LINE = Pattern.compile("^HTTP/1\\.1 (\\d{3})", Pattern.MULTILINE);

    /** Jetty server started by the current test; stopped in {@link #tearDown()}. */
    private Server jettyServer;

    /** Path of every request that reached the handler, recorded before its body is read. */
    private List<String> pathsSeen;

    /** Body of every request whose body the handler read without an error. */
    private List<String> bodiesRead;

    @BeforeClass
    public static void setUpClass() {
        ControllerFactory controllerFactory = mock(ControllerFactory.class);

        ConfigurationController configurationController = mock(ConfigurationController.class);
        when(controllerFactory.createConfigurationController()).thenReturn(configurationController);

        EventController eventController = mock(EventController.class);
        when(controllerFactory.createEventController()).thenReturn(eventController);

        Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                requestStaticInjection(ControllerFactory.class);
                bind(ControllerFactory.class).toInstance(controllerFactory);
            }
        }).getInstance(ControllerFactory.class);
    }

    @Before
    public void setUp() {
        pathsSeen = new CopyOnWriteArrayList<>();
        bodiesRead = new CopyOnWriteArrayList<>();
    }

    @After
    public void tearDown() throws Exception {
        if (jettyServer != null && jettyServer.isRunning()) {
            jettyServer.stop();
            jettyServer = null;
        }
    }

    /**
     * Control case: correctly framed chunked body (CRLF everywhere) is accepted and its body
     * reaches the handler intact.
     */
    @Test
    public void testChunkedBodyWithCrlfFraming_isAccepted() throws Exception {
        int port = startJettyServer();

        List<Integer> statuses = send(port,
                "POST /in HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "5\r\n" +
                "hello\r\n" +
                "0\r\n" +
                "\r\n");

        assertEquals(List.of(200), statuses);
        assertEquals(List.of("hello"), bodiesRead);
    }

    /**
     * CVE-2026-19203: a chunk-size line whose extension ends in a bare LF must be rejected, and the
     * request pipelined behind it must never reach the handler. Payload adapted from the Jetty
     * advisory (GHSA-xc35-c22g-239h).
     */
    @Test
    public void testChunkExtensionTerminatedByBareLf_isRejected() throws Exception {
        int port = startJettyServer();

        List<Integer> statuses = send(port,
                "POST / HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "3D;!\n" +
                "A".repeat(0x3D) + "\r\n" +
                "0\r\n" +
                "\r\n" +
                "GET /smuggled HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Connection: close\r\n" +
                "\r\n");

        assertEquals(List.of(400), statuses);
        assertTrue("no body should have been read, but got " + bodiesRead, bodiesRead.isEmpty());
        assertFalse("pipelined request reached the handler: " + pathsSeen, pathsSeen.contains("/smuggled"));
    }

    /**
     * The client-visible behaviour change in Jetty 12.0.38: a sender that frames a chunked body
     * with bare LF throughout now gets HTTP 400 and the message never reaches the channel. Pins the
     * strict default so a future Jetty upgrade cannot loosen it without this test noticing.
     */
    @Test
    public void testChunkedBodyWithBareLfFraming_isRejected() throws Exception {
        int port = startJettyServer();

        List<Integer> statuses = send(port,
                "POST /in HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "5\n" +
                "hello\n" +
                "0\n" +
                "\n");

        assertEquals(List.of(400), statuses);
        assertTrue("no body should have been read, but got " + bodiesRead, bodiesRead.isEmpty());
    }

    /**
     * The strict check covers chunk framing only: a bare LF ending the request line and headers is
     * still accepted, as long as the chunked body itself uses CRLF. The 26.12.0 release note tells
     * operators this, so it is pinned here.
     */
    @Test
    public void testBareLfRequestLineAndHeadersWithCrlfChunks_isAccepted() throws Exception {
        int port = startJettyServer();

        List<Integer> statuses = send(port,
                "POST /in HTTP/1.1\n" +
                "Host: localhost\n" +
                "Transfer-Encoding: chunked\n" +
                "Connection: close\n" +
                "\n" +
                "5\r\n" +
                "hello\r\n" +
                "0\r\n" +
                "\r\n");

        assertEquals(List.of(200), statuses);
        assertEquals(List.of("hello"), bodiesRead);
    }

    /**
     * Starts a real Jetty 12 server on an ephemeral loopback port, configured via
     * {@link DefaultHttpConfiguration#configureReceiver}. The handler reads the whole body before
     * answering 200, because Jetty parses chunk framing only as the body is read: a handler that
     * answered without reading would commit a 200 before the bad framing was ever seen.
     *
     * <p>The receiver reports port 0, so the operating system picks a free port at bind time and
     * parallel test JVMs cannot race for it.
     *
     * @return the port the server actually bound
     */
    private int startJettyServer() throws Exception {
        jettyServer = new Server();

        new DefaultHttpConfiguration().configureReceiver(mockReceiver(jettyServer, 0));

        jettyServer.setHandler(new Handler.Abstract() {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception {
                String path = request.getHttpURI().getPath();
                pathsSeen.add(path);
                // Throws on malformed chunk framing; Jetty then answers with the parser's 400.
                String body = Content.Source.asString(request, StandardCharsets.US_ASCII);
                bodiesRead.add(body);
                response.setStatus(200);
                callback.succeeded();
                return true;
            }
        });

        jettyServer.start();
        return ((ServerConnector) jettyServer.getConnectors()[0]).getLocalPort();
    }

    /**
     * Creates a minimal {@link HttpReceiver} mock providing only the values that
     * {@link DefaultHttpConfiguration#configureReceiver} reads.
     */
    private static HttpReceiver mockReceiver(Server server, int port) {
        HttpReceiver mockReceiver = mock(HttpReceiver.class);
        when(mockReceiver.getServer()).thenReturn(server);
        when(mockReceiver.getHost()).thenReturn(LOOPBACK);
        when(mockReceiver.getPort()).thenReturn(port);
        when(mockReceiver.getTimeout()).thenReturn(30_000);
        when(mockReceiver.getRequestHeaderSize()).thenReturn(8192);
        return mockReceiver;
    }

    /**
     * Writes {@code rawRequest} to the server unchanged and reads until the server closes the
     * connection. Every request sent ends the connection, either with {@code Connection: close} or
     * by being rejected, so EOF marks the end of the exchange.
     *
     * @return the status code of every response on the connection, in order
     */
    private static List<Integer> send(int port, String rawRequest) throws Exception {
        try (Socket socket = new Socket(LOOPBACK, port)) {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            List<Integer> statuses = new ArrayList<>();
            Matcher matcher = STATUS_LINE.matcher(response);
            while (matcher.find()) {
                statuses.add(Integer.parseInt(matcher.group(1)));
            }
            return statuses;
        }
    }
}
