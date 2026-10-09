package com.mirth.commons.encryption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;

import org.apache.commons.codec.binary.Base64;
import org.apache.commons.lang3.StringUtils;
import org.junit.Test;

/**
 * Seam tests for the Digester salt generator (IRT-2628, PWD-01).
 * <p>
 * These are logic-only tests on whatever JVM runs the suite. They prove that the Digester names
 * no SecureRandom algorithm and draws its salt with nextBytes, using a generator injected through
 * the package-private constructor. They do not prove FIPS behaviour: that proof is Phase 33
 * (IRT-225) on a real Red Hat FIPS JVM.
 * <p>
 * This class lives in com.mirth.commons.encryption (not the .test subpackage) so it can reach the
 * package-private Digester(SecureRandom) constructor.
 * <p>
 * IRT-2628 review finding WR-01 found that the shared static digester initializes lazily and that
 * digest() reads initialized and saltGenerator without holding the initialize() lock. Both fields
 * are therefore volatile and initialize() assigns the generator before it sets the flag; the two
 * publication tests pin those two facts structurally. There is deliberately no multi-threaded race
 * test. The load reordering it would have to catch does not occur on x86 and is rare on aarch64,
 * so such a test passes with the bug present, the same lesson CLAUDE.md records for
 * JaxWsSaajSeamTest. A stress harness such as jcstress is not a dependency of this repo.
 */
public class DigesterRngSeamTest {

    private static final String PASSWORD = "s3cret-Pa55";

    /**
     * A generator that records nextBytes calls and fails loudly on seed generation, so any
     * regression to drawing the salt from generateSeed fails the test.
     */
    private static final class RecordingRandom extends SecureRandom {
        private static final long serialVersionUID = 1L;

        private int calls = 0;

        @Override
        public synchronized void nextBytes(byte[] bytes) {
            calls++;
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) (0x11 * (i + 1));
            }
        }

        @Override
        public byte[] generateSeed(int numBytes) {
            throw new UnsupportedOperationException("salt must be drawn with nextBytes");
        }

        int getCalls() {
            return calls;
        }
    }

    /**
     * Records the generator visible at the moment the initialized flag is published. Its name must
     * not end in Test, because ant batchtest collects nested Test classes.
     */
    private static final class PublishOrderDigester extends Digester {
        private int publishCalls = 0;
        private SecureRandom generatorAtPublish;

        @Override
        protected void setInitialized(boolean initialized) {
            if (initialized) {
                publishCalls++;
                generatorAtPublish = getSaltGenerator();
            }
            super.setInitialized(initialized);
        }
    }

    private static Digester productionShaped(Digester digester) {
        digester.setProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        return digester;
    }

    @Test
    public void digestWithInjectedRngUsesNextBytesAndVerifies_LogicOnly() throws Exception {
        RecordingRandom rng = new RecordingRandom();
        Digester digester = productionShaped(new Digester(rng));

        String digest = digester.digest(PASSWORD);
        assertFalse(StringUtils.isBlank(digest));

        byte[] decoded = Base64.decodeBase64(digest);
        for (int i = 0; i < Digester.DEFAULT_SALT_SIZE; i++) {
            assertEquals("salt byte " + i, (byte) (0x11 * (i + 1)), decoded[i]);
        }
        assertEquals(1, rng.getCalls());

        Digester independent = productionShaped(new Digester());
        assertTrue(independent.matches(PASSWORD, digest));
        assertFalse(independent.matches("wrong-Pa55", digest));
    }

    @Test
    public void injectedRngSurvivesInitialize_LogicOnly() throws Exception {
        RecordingRandom rng = new RecordingRandom();
        Digester digester = productionShaped(new Digester(rng));

        digester.initialize();

        assertSame(rng, digester.getSaltGenerator());
        assertTrue(digester.isInitialized());
    }

    @Test
    public void nullMessageNeverTouchesTheRng_LogicOnly() throws Exception {
        RecordingRandom rng = new RecordingRandom();
        Digester digester = productionShaped(new Digester(rng));

        assertNull(digester.digest(null));
        assertEquals(0, rng.getCalls());
    }

    @Test
    public void defaultSaltGeneratorIsTheJvmDefaultSecureRandom_LogicOnly() throws Exception {
        Digester digester = productionShaped(new Digester());

        digester.digest("x");

        assertNotNull(digester.getSaltGenerator());
        assertEquals(new SecureRandom().getAlgorithm(), digester.getSaltGenerator().getAlgorithm());
    }

    @Test
    public void defaultRngProducesDistinctVerifiableDigests_LogicOnly() throws Exception {
        Digester digester = productionShaped(new Digester());

        String first = digester.digest("same-Pa55");
        String second = digester.digest("same-Pa55");

        assertNotEquals(first, second);
        assertTrue(digester.matches("same-Pa55", first));
        assertTrue(digester.matches("same-Pa55", second));
    }

    @Test
    public void saltGeneratorPublicationFieldsAreVolatile_LogicOnly() throws Exception {
        for (String name : new String[] { "initialized", "saltGenerator" }) {
            Field field = Digester.class.getDeclaredField(name);
            assertTrue("Digester." + name + " must be volatile: digest() reads it without the initialize() lock (30-REVIEW WR-01)", Modifier.isVolatile(field.getModifiers()));
        }
    }

    @Test
    public void initializeAssignsSaltGeneratorBeforePublishingInitialized_LogicOnly() throws Exception {
        PublishOrderDigester digester = new PublishOrderDigester();
        productionShaped(digester);

        digester.digest(PASSWORD);

        assertEquals("initialize() must publish through setInitialized(true)", 1, digester.publishCalls);
        assertNotNull("the generator must be assigned before the flag is published (30-REVIEW WR-01)", digester.generatorAtPublish);
        assertSame(digester.generatorAtPublish, digester.getSaltGenerator());
    }
}
