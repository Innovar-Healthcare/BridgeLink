/*
 * Copyright (c) 2026 Innovar Healthcare. All rights reserved
 * This project is a fork of Mirth Connect by Nextgen Healthcare.
 * It has been modified and maintained independently by Innovar Healthcare.
 */

package com.mirth.connect.plugins.datatypes.hl7v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.mirth.connect.model.datatype.SerializerProperties;
import com.sun.net.httpserver.HttpServer;
import com.mirth.connect.model.util.DefaultMetaData;

/**
 * The HL7 v2 serializer with "Use Strict Parser" on, which hands XML to the bundled HAPI
 * library. Covers two things: an XML message must not make the server read an outside file
 * through an external entity, an external DTD or an external parameter entity, while a message
 * with an inline DOCTYPE still parses; and ordinary messages in three HL7 versions keep the
 * exact output they have today, with strict validation on and off.
 *
 * Every message here is invented.
 */
public class ER7SerializerStrictParserTest {

    /*
     * The strict fromXML path inserts the HAPI namespace before the first '>' unless the text
     * up to it already contains " xmlns=". With a leading DOCTYPE that '>' belongs to the
     * DOCTYPE, so every payload opens its internal subset with this harmless entity to keep the
     * document well formed, and declares the namespace on the root element itself.
     *
     * The DOCTYPE then ends with a line break: HAPI finds the message version with a
     * single-line pattern from the first "xmlns" to the namespace URI, and on one line it would
     * read the guard as a namespace prefix and fail before any entity is reached, so a test
     * would pass without the parser ever being asked to resolve one.
     */
    private static final String NAMESPACE_GUARD = "<!ENTITY ns \" xmlns=\">";

    private static final String[] ORDINARY_MESSAGES = { "v23-adt-a01", "v251-oru-r01", "v27-oml-o21" };

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private String sentinel;
    private File sentinelFile;
    private HttpServer lookupServer;
    private final List<String> lookupRequests = Collections.synchronizedList(new ArrayList<>());
    private CapturingAppender serializerLog;
    private Logger serializerLogger;
    private Level serializerLoggerLevel;

    @Before
    public void createSentinelFile() throws Exception {
        sentinel = "XXESENTINEL" + UUID.randomUUID().toString().replace("-", "");
        sentinelFile = temporaryFolder.newFile("strict-parser-sentinel.txt");
        FileUtils.writeStringToFile(sentinelFile, sentinel, StandardCharsets.UTF_8);
    }

    /*
     * Captures what the serializer writes to its own logger, which is the line that reaches
     * mirth.log. The level is lowered to ERROR at most so the metadata error line is always
     * captured, whatever the test run's log configuration says.
     */
    @Before
    public void captureSerializerLog() {
        serializerLog = new CapturingAppender();
        serializerLog.start();
        serializerLogger = ((LoggerContext) LogManager.getContext(false)).getLogger(ER7Serializer.class.getName());
        serializerLoggerLevel = serializerLogger.getLevel();
        // Attach first: the first attach rebuilds the logger from its configuration, which would drop a level set before it
        serializerLogger.addAppender(serializerLog);
        if (!serializerLoggerLevel.isLessSpecificThan(Level.ERROR)) {
            serializerLogger.setLevel(Level.ERROR);
        }
    }

    @Test
    public void fromXmlDoesNotResolveExternalFileEntity() throws Exception {
        String xml = adtMessage("<!ENTITY xxe SYSTEM \"" + sentinelFile.toURI() + "\">", "&xxe;");

        assertSentinelNeverAppears(() -> strictSerializer(false).fromXML(xml));
    }

    @Test
    public void toXmlWithValidationDoesNotResolveExternalFileEntity() throws Exception {
        String xml = adtMessage("<!ENTITY xxe SYSTEM \"" + sentinelFile.toURI() + "\">", "&xxe;");

        assertSentinelNeverAppears(() -> strictSerializer(true).toXML(xml));
    }

    @Test
    public void externalDtdIsNotRead() throws Exception {
        File dtd = temporaryFolder.newFile("strict-parser-external.dtd");
        FileUtils.writeStringToFile(dtd, "<!ENTITY xxe \"" + sentinel + "\">", StandardCharsets.UTF_8);
        String xml = "<!DOCTYPE ADT_A01 SYSTEM \"" + dtd.toURI() + "\" [" + NAMESPACE_GUARD + "]>\n" + adtBody("&xxe;");

        assertSentinelNeverAppears(() -> strictSerializer(false).fromXML(xml));
        assertSentinelNeverAppears(() -> strictSerializer(true).toXML(xml));
    }

    @Test
    public void externalParameterEntityIsNotRead() throws Exception {
        File dtd = temporaryFolder.newFile("strict-parser-parameter.dtd");
        FileUtils.writeStringToFile(dtd, "<!ENTITY xxe \"" + sentinel + "\">", StandardCharsets.UTF_8);
        String xml = adtMessage("<!ENTITY % ext SYSTEM \"" + dtd.toURI() + "\">%ext;", "&xxe;");

        assertSentinelNeverAppears(() -> strictSerializer(false).fromXML(xml));
        assertSentinelNeverAppears(() -> strictSerializer(true).toXML(xml));
    }

    @After
    public void stopLookupServer() {
        if (lookupServer != null) {
            lookupServer.stop(0);
        }
    }

    @After
    public void stopCapturingSerializerLog() {
        if (serializerLogger != null) {
            serializerLogger.removeAppender(serializerLog);
            serializerLogger.setLevel(serializerLoggerLevel);
        }
        if (serializerLog != null) {
            serializerLog.stop();
        }
    }

    /*
     * The tests above prove an outside file's content never reaches the message. That alone
     * would not notice a parser that still fetched the outside address but dropped what it got,
     * which HAPI 2.6.0 would do because it does not expand entity references. A fetch that never
     * shows in the message is still a request the sender chose, so this test serves each outside
     * reference from a local listener and asserts nothing ever asked it for anything.
     */
    @Test
    public void outsideAddressesAreNeverRequested() throws Exception {
        String base = startLookupServer();
        String entity = adtMessage("<!ENTITY xxe SYSTEM \"" + base + "entity\">", "&xxe;");
        String dtd = "<!DOCTYPE ADT_A01 SYSTEM \"" + base + "dtd\" [" + NAMESPACE_GUARD + "]>\n" + adtBody("&xxe;");
        String parameter = adtMessage("<!ENTITY % ext SYSTEM \"" + base + "parameter\">%ext;", "&xxe;");

        for (String xml : new String[] { entity, dtd, parameter }) {
            callIgnoringErrors(() -> strictSerializer(false).fromXML(xml));
            callIgnoringErrors(() -> strictSerializer(true).toXML(xml));
        }

        assertEquals("the parser requested an outside address named in the message", Collections.emptyList(), lookupRequests);
    }

    @Test
    public void inlineDoctypeStillParses() throws Exception {
        String xml = adtMessage("<!ENTITY unused \"not referenced\">", "DOE");

        String er7 = strictSerializer(false).fromXML(xml);
        assertTrue("fromXML must still convert a message whose DOCTYPE has only an internal subset, got: " + er7, er7.contains("|DOE^JANE\r"));

        String encoded = strictSerializer(true).toXML(xml);
        assertTrue("toXML with validation must still parse a message whose DOCTYPE has only an internal subset, got: " + encoded, encoded.contains("<XPN.1>DOE</XPN.1>"));
    }

    /*
     * Accepted change from HAPI 2.3 to 2.6.0 (IRT-1803): the hardened XML reader no longer
     * expands an entity declared in the message's own DOCTYPE, so the field it fills comes out
     * empty. On 2.3 the value reached the message.
     */
    @Test
    public void inlineEntityValueIsNotExpanded() throws Exception {
        String xml = adtMessage("<!ENTITY family \"INLINEFAMILY\">", "&family;");

        String er7 = strictSerializer(false).fromXML(xml);
        assertTrue("fromXML must leave an internal entity's field empty, got: " + er7, er7.contains("|^JANE\r"));
        assertFalse("fromXML must not expand an internal entity, got: " + er7, er7.contains("INLINEFAMILY"));

        String encoded = strictSerializer(true).toXML(xml);
        assertTrue("toXML with validation must still parse the message, got: " + encoded, encoded.contains("<XPN.2>JANE</XPN.2>"));
        assertFalse("toXML with validation must not expand an internal entity, got: " + encoded, encoded.contains("INLINEFAMILY"));
    }

    /*
     * The ordinary-message fixtures in server/tests/ were captured from HAPI 2.3, the library
     * this repo shipped before IRT-1803. Between them they cover a repeated field, the five
     * escaped delimiters, the \X0D\ and \.br\ line break escapes, and NTE.3 and OBX.5 values with
     * leading spaces in XML input. HAPI's v2.7 structures have no ORM_O01, so the 2.7 message is
     * an OML^O21.
     *
     * One expected output differs from 2.3, an accepted HAPI 2.6.0 change (IRT-1803): in
     * v251-oru-r01-output.txt, a carriage return inside OBX.5 is written as the \X000d\ escape;
     * 2.3 wrote it raw, which split the segment in two.
     */

    @Test
    public void toXmlOutputIsUnchangedForOrdinaryMessages() throws Exception {
        for (boolean validation : new boolean[] { false, true }) {
            ER7Serializer serializer = strictSerializer(validation);
            for (String name : ORDINARY_MESSAGES) {
                assertEquals(name + " toXML, strict validation " + validation, readXml(name + "-output.xml"), serializer.toXML(readEr7(name + "-input.txt")));
            }
        }
    }

    @Test
    public void fromXmlOutputIsUnchangedForOrdinaryMessages() throws Exception {
        for (boolean validation : new boolean[] { false, true }) {
            ER7Serializer serializer = strictSerializer(validation);
            for (String name : ORDINARY_MESSAGES) {
                assertEquals(name + " fromXML, strict validation " + validation, readEr7(name + "-output.txt"), serializer.fromXML(readXml(name + "-input.xml")));
            }
        }
    }

    @Test
    public void pipeMessageRoundTripsUnchanged() throws Exception {
        for (boolean validation : new boolean[] { false, true }) {
            ER7Serializer serializer = strictSerializer(validation);
            for (String name : ORDINARY_MESSAGES) {
                String er7 = readEr7(name + "-input.txt");
                assertEquals(name + " pipe to XML to pipe, strict validation " + validation, er7, serializer.fromXML(serializer.toXML(er7)));
            }
        }
    }

    @Test
    public void strictMetadataUnchanged() throws Exception {
        for (boolean validation : new boolean[] { false, true }) {
            ER7Serializer serializer = strictSerializer(validation);

            Map<String, Object> v23 = serializer.getMetaDataFromMessage(readEr7("v23-adt-a01-input.txt"));
            assertEquals("v23 source, strict validation " + validation, "TESTFAC", v23.get(DefaultMetaData.SOURCE_VARIABLE_MAPPING));
            assertEquals("v23 type, strict validation " + validation, "ADT-A01", v23.get(DefaultMetaData.TYPE_VARIABLE_MAPPING));
            assertEquals("v23 version, strict validation " + validation, "2.3", v23.get(DefaultMetaData.VERSION_VARIABLE_MAPPING));

            Map<String, Object> v251 = serializer.getMetaDataFromMessage(readEr7("v251-oru-r01-input.txt"));
            assertEquals("v251 source, strict validation " + validation, "TESTFAC", v251.get(DefaultMetaData.SOURCE_VARIABLE_MAPPING));
            assertEquals("v251 type, strict validation " + validation, "ORU-R01", v251.get(DefaultMetaData.TYPE_VARIABLE_MAPPING));
            assertEquals("v251 version, strict validation " + validation, "2.5.1", v251.get(DefaultMetaData.VERSION_VARIABLE_MAPPING));
        }

        assertEquals("valid messages must not write a metadata error to the log", Collections.emptyList(), serializerLog.messages());
    }

    /*
     * The strict metadata path used to hand XML to the pipe parser, which rejected it with a log
     * line quoting the first 50 characters of the message. It now recognises XML the way toXML
     * does and leaves the metadata empty, with nothing logged.
     */
    @Test
    public void xmlMessageOnStrictMetadataPathIsSkippedWithoutLogging() throws Exception {
        String family = "INVENTEDFAMILY" + randomSuffix();
        String xml = adtBody(family);

        for (boolean validation : new boolean[] { false, true }) {
            for (String message : new String[] { xml, "  \r\n " + xml }) {
                Map<String, Object> metaData = strictSerializer(validation).getMetaDataFromMessage(message);
                assertEquals("an XML message must get no metadata on the strict path, strict validation " + validation, Collections.emptyMap(), metaData);
            }
        }

        assertEquals("an XML message on the strict path must not write anything to the log", Collections.emptyList(), serializerLog.messages());
    }

    /*
     * A pipe message whose date of birth fails strict validation. HAPI's error text quotes the
     * rejected value, so the metadata error line must carry neither that text nor the exception.
     */
    @Test
    public void metadataErrorForInvalidPipeMessageDoesNotLogRejectedValue() throws Exception {
        String rejected = "INVENTEDDOB" + randomSuffix();
        String message = readEr7("v23-adt-a01-input.txt").replace("|19800101|", "|" + rejected + "|");
        assertTrue("the fixture's date of birth was not replaced", message.contains(rejected));

        assertLibraryQuotes(rejected, () -> strictSerializer(true).toXML(message));

        strictSerializer(true).getMetaDataFromMessage(message);

        assertOneMetadataErrorWithout(rejected);
    }

    /*
     * Text that is not HL7 at all. HAPI's error text quotes the first 50 characters of the
     * message, so the metadata error line must carry neither that text nor the exception.
     */
    @Test
    public void metadataErrorForNonHl7TextDoesNotLogMessageStart() throws Exception {
        String start = "INVENTEDTEXT" + randomSuffix();
        String message = start + " is invented filler that is not an HL7 message at all";

        assertLibraryQuotes(start, () -> strictSerializer(false).toXML(message));

        strictSerializer(false).getMetaDataFromMessage(message);

        assertOneMetadataErrorWithout(start);
    }

    /**
     * Strict parser on for both directions. Validation is set on both sides because the two
     * share one HAPI context, and either side with validation off turns it off for both.
     */
    private static ER7Serializer strictSerializer(boolean strictValidation) {
        HL7v2SerializationProperties serializationProperties = new HL7v2SerializationProperties();
        serializationProperties.setUseStrictParser(true);
        serializationProperties.setUseStrictValidation(strictValidation);

        HL7v2DeserializationProperties deserializationProperties = new HL7v2DeserializationProperties();
        deserializationProperties.setUseStrictParser(true);
        deserializationProperties.setUseStrictValidation(strictValidation);

        return new ER7Serializer(new SerializerProperties(serializationProperties, deserializationProperties, null));
    }

    private static String adtMessage(String declarations, String familyName) {
        return "<!DOCTYPE ADT_A01 [" + NAMESPACE_GUARD + declarations + "]>\n" + adtBody(familyName);
    }

    private static String adtBody(String familyName) {
        return "<ADT_A01 xmlns=\"urn:hl7-org:v2xml\">"
                + "<MSH><MSH.1>|</MSH.1><MSH.2>^~\\&amp;</MSH.2><MSH.3><HD.1>TESTAPP</HD.1></MSH.3>"
                + "<MSH.4><HD.1>TESTFAC</HD.1></MSH.4><MSH.7><TS.1>20260101120000</TS.1></MSH.7>"
                + "<MSH.9><CM_MSG.1>ADT</CM_MSG.1><CM_MSG.2>A01</CM_MSG.2></MSH.9><MSH.10>MSG00001</MSH.10>"
                + "<MSH.11><PT.1>P</PT.1></MSH.11><MSH.12>2.3</MSH.12></MSH>"
                + "<EVN><EVN.1>A01</EVN.1></EVN>"
                + "<PID><PID.1>1</PID.1><PID.5><XPN.1>" + familyName + "</XPN.1><XPN.2>JANE</XPN.2></PID.5></PID>"
                + "<PV1><PV1.2>I</PV1.2></PV1>"
                + "</ADT_A01>";
    }

    /**
     * The call may return or throw; either way the sentinel file's content must not appear in
     * the result or in any message along the exception's cause chain.
     */
    private void assertSentinelNeverAppears(Callable<String> call) {
        try {
            String result = call.call();
            assertFalse("the outside file's content was read into the message: " + result, result != null && result.contains(sentinel));
        } catch (Exception e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse("the outside file's content was read into an error: " + t, String.valueOf(t.getMessage()).contains(sentinel));
            }
        }
    }

    /**
     * Starts a listener on the loopback address that records every request and answers each with
     * a declaration of the entity the payloads use, so a parser that did fetch would carry on.
     */
    private String startLookupServer() throws Exception {
        byte[] declaration = "<!ENTITY xxe \"fetched\">".getBytes(StandardCharsets.UTF_8);
        lookupServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        lookupServer.createContext("/", exchange -> {
            lookupRequests.add(exchange.getRequestURI().toString());
            exchange.sendResponseHeaders(200, declaration.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(declaration);
            }
        });
        lookupServer.start();
        return "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + lookupServer.getAddress().getPort() + "/";
    }

    /**
     * Proves the leak tests exercise a path that really carries the value: the same message
     * through toXML must fail with the value somewhere along the exception's cause chain. Without
     * this, a test could pass because HAPI happened not to reject or not to quote the value.
     */
    private static void assertLibraryQuotes(String value, Callable<String> call) {
        try {
            call.call();
        } catch (Exception e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (String.valueOf(t.getMessage()).contains(value)) {
                    return;
                }
            }
            fail("HAPI rejected the message without quoting the invented value, so this test checks nothing: " + e);
        }
        fail("HAPI accepted the message, so this test checks nothing");
    }

    /**
     * Exactly one metadata error line, and no captured event carries the value in its message or
     * in any exception's message, nor carries an exception at all.
     */
    private void assertOneMetadataErrorWithout(String value) {
        List<LogEvent> events = serializerLog.events();
        assertEquals("a failed metadata read must write exactly one line: " + serializerLog.messages(), 1, events.size());
        LogEvent event = events.get(0);
        assertEquals(Level.ERROR, event.getLevel());
        String text = event.getMessage().getFormattedMessage();
        assertTrue("unexpected metadata error line: " + text, text.startsWith("Error populating ER7 metadata"));

        for (LogEvent each : events) {
            assertFalse("the log line carried message content: " + each.getMessage().getFormattedMessage(), each.getMessage().getFormattedMessage().contains(value));
            for (Throwable t = each.getThrown(); t != null; t = t.getCause()) {
                assertFalse("the logged exception carried message content: " + t, String.valueOf(t.getMessage()).contains(value));
            }
            assertNull("the log line must not carry the exception, whose text can quote the message", each.getThrown());
        }
    }

    private static String randomSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }

    /** Records every event logged to the logger it is attached to. */
    private static class CapturingAppender extends AbstractAppender {

        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        CapturingAppender() {
            super("ER7SerializerStrictParserTestAppender", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        List<LogEvent> events() {
            synchronized (events) {
                return new ArrayList<>(events);
            }
        }

        List<String> messages() {
            List<String> messages = new ArrayList<>();
            for (LogEvent event : events()) {
                messages.add(event.getMessage().getFormattedMessage());
            }
            return messages;
        }
    }

    private static void callIgnoringErrors(Callable<String> call) {
        try {
            call.call();
        } catch (Exception e) {
            // Rejecting the message is fine; only a request to the listener fails the test.
        }
    }

    /** Pipe fixtures are stored one segment per line; the serializer's delimiter is CR. */
    private static String readEr7(String fixture) throws Exception {
        return readXml(fixture).replace("\n", "\r");
    }

    private static String readXml(String fixture) throws Exception {
        return FileUtils.readFileToString(new File("tests/test-hl7-strict-" + fixture), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
