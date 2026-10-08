package com.mirth.commons.encryption;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Arrays;
import java.util.Objects;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

public class Digester {
    public static final int DEFAULT_SALT_SIZE = 8;
    public static final int DEFAULT_ITERATIONS = 600000;
    public static final int DEFAULT_KEY_SIZE_BITS = 256;

    private String algorithm = "PBKDF2WithHmacSHA256";
    private Provider provider;
    private Output format = Output.BASE64;

    // IRT-2628, 30-REVIEW WR-01: digest() reads initialized and saltGenerator without the
    // initialize() lock, so both are volatile and that reader sees the writes. initialize() must
    // assign saltGenerator before it calls setInitialized(true), because the volatile write of the
    // flag is what publishes the generator. A thread that saw the flag first could otherwise read
    // a null generator even with both fields volatile.
    private volatile boolean initialized = false;

    private volatile SecureRandom saltGenerator;
    private int saltSizeBytes = DEFAULT_SALT_SIZE;
    private int iterations = DEFAULT_ITERATIONS;
    private boolean usePBE = true;
    private int keySizeBits = DEFAULT_KEY_SIZE_BITS;

    private String fallbackAlgorithm;
    private int fallbackSaltSizeBytes = 8;
    private int fallbackIterations = 1000;
    private boolean fallbackUsePBE = false;
    private int fallbackKeySizeBits = 256;
    // volatile: built lazily by getFallback() and read by concurrent logins (IRT-2695)
    private volatile Digester fallbackDigester;

    // Typically shouldn't need to be changed
    private Charset charset = Charset.forName(System.getProperty("mirth.digester.charset", StandardCharsets.UTF_8.name()));

    public Digester() {}

    /**
     * Test seam for IRT-2628 (D-10): injects the salt generator at construction. The public
     * {@link #setSaltGenerator(SecureRandom)} also works as a seam, because initialize() keeps a
     * generator that is already set; production uses the no-arg constructor and lets initialize()
     * create the default {@code new SecureRandom()}.
     */
    Digester(SecureRandom saltGenerator) {
        this.saltGenerator = Objects.requireNonNull(saltGenerator, "saltGenerator");
    }

    public String getAlgorithm() {
        return algorithm;
    }

    public void setAlgorithm(String algorithm) {
        this.algorithm = algorithm;
    }

    public Provider getProvider() {
        return provider;
    }

    public void setProvider(Provider provider) {
        this.provider = provider;
    }

    public Output getFormat() {
        return format;
    }

    public void setFormat(Output format) {
        this.format = format;
    }

    public String getFallbackAlgorithm() {
        return fallbackAlgorithm;
    }

    public void setFallbackAlgorithm(String fallbackAlgorithm) {
        this.fallbackAlgorithm = fallbackAlgorithm;
    }

    public int getFallbackSaltSizeBytes() {
        return fallbackSaltSizeBytes;
    }

    public void setFallbackSaltSizeBytes(Integer fallbackSaltSizeBytes) {
        if (fallbackSaltSizeBytes != null) {
            this.fallbackSaltSizeBytes = fallbackSaltSizeBytes;
        }
    }

    public int getFallbackIterations() {
        return fallbackIterations;
    }

    public void setFallbackIterations(Integer fallbackIterations) {
        if (fallbackIterations != null) {
            this.fallbackIterations = fallbackIterations;
        }
    }

    public boolean isFallbackUsePBE() {
        return fallbackUsePBE;
    }

    public void setFallbackUsePBE(Boolean fallbackUsePBE) {
        if (fallbackUsePBE != null) {
            this.fallbackUsePBE = fallbackUsePBE;
        }
    }

    public int getFallbackKeySizeBits() {
        return fallbackKeySizeBits;
    }

    public void setFallbackKeySizeBits(Integer fallbackKeySizeBits) {
        if (fallbackKeySizeBits != null) {
            this.fallbackKeySizeBits = fallbackKeySizeBits;
        }
    }

    public SecureRandom getSaltGenerator() {
        return saltGenerator;
    }

    public void setSaltGenerator(SecureRandom saltGenerator) {
        this.saltGenerator = saltGenerator;
    }

    public int getSaltSizeBytes() {
        return saltSizeBytes;
    }

    public void setSaltSizeBytes(int saltSizeBytes) {
        this.saltSizeBytes = saltSizeBytes;
    }

    public int getIterations() {
        return iterations;
    }

    public void setIterations(int iterations) {
        this.iterations = iterations;
    }

    public boolean isUsePBE() {
        return usePBE;
    }

    public void setUsePBE(boolean usePBE) {
        this.usePBE = usePBE;
    }

    public int getKeySizeBits() {
        return keySizeBits;
    }

    public void setKeySizeBits(int keySizeBits) {
        this.keySizeBits = keySizeBits;
    }

    public Charset getCharset() {
        return charset;
    }

    public void setCharset(Charset charset) {
        this.charset = charset;
    }

    public boolean isInitialized() {
        return initialized;
    }

    protected void setInitialized(boolean initialized) {
        this.initialized = initialized;
    }

    public synchronized void initialize() throws EncryptionException {
        if (!isInitialized()) {
            if (saltGenerator == null) {
                saltGenerator = new SecureRandom();
            }

            // Must stay the last write in this block (see the comment on the fields).
            setInitialized(true);
        }
    }

    public String digest(final String message) throws EncryptionException {
        if (message == null) {
            return null;
        }

        try {
            if (!isInitialized()) {
                initialize();
            }

            byte[] salt = new byte[saltSizeBytes];
            saltGenerator.nextBytes(salt);
            byte[] digest = digest(message, salt);

            if (format == Output.HEXADECIMAL) {
                return Hex.encodeHexString(digest);
            } else {
                return new String(Base64.encodeBase64Chunked(digest), charset);
            }
        } catch (Exception e) {
            throw new EncryptionException(e);
        }
    }

    private byte[] digest(final String message, final byte[] salt) throws Exception {
        byte[] digestBytes;

        if (StringUtils.startsWithIgnoreCase(algorithm, "Argon2")) {
            int mode = Argon2Parameters.ARGON2_id;
            if (StringUtils.equalsIgnoreCase(algorithm, "Argon2i")) {
                mode = Argon2Parameters.ARGON2_i;
            } else if (StringUtils.equalsIgnoreCase(algorithm, "Argon2d")) {
                mode = Argon2Parameters.ARGON2_d;
            }

            Argon2Parameters.Builder builder = (new Argon2Parameters.Builder(mode)).withVersion(Argon2Parameters.ARGON2_VERSION_13).withIterations(iterations).withMemoryAsKB(12288).withParallelism(1).withSalt(salt);
            Argon2BytesGenerator gen = new Argon2BytesGenerator();
            gen.init(builder.build());
            digestBytes = new byte[32];
            gen.generateBytes(message.getBytes(charset), digestBytes);
        } else if (usePBE) {
            SecretKeyFactory keyFactory = SecretKeyFactory.getInstance(algorithm, provider);
            KeySpec keySpec = new PBEKeySpec(message.toCharArray(), salt, iterations, keySizeBits);
            digestBytes = keyFactory.generateSecret(keySpec).getEncoded();
        } else {
            MessageDigest messageDigest = MessageDigest.getInstance(algorithm, provider);
            messageDigest.reset();
            messageDigest.update(salt);
            messageDigest.update(message.getBytes(charset));

            digestBytes = messageDigest.digest();

            for (int i = 0; i < iterations - 1; i++) {
                messageDigest.reset();
                digestBytes = messageDigest.digest(digestBytes);
            }
        }

        return ArrayUtils.addAll(salt, digestBytes);
    }

    public boolean matches(final String message, final String digest) throws EncryptionException {
        boolean matches = false;
        EncryptionException firstCause = null;
        try {
            matches = doMatches(message, digest);
        } catch (EncryptionException e) {
            firstCause = e;
        }

        Digester fallback = matches ? null : getFallback();
        if (fallback != null) {
            // Try fallback algorithm
            try {
                matches = fallback.matches(message, digest);
            } catch (EncryptionException e) {
                throw firstCause != null ? firstCause : e;
            }
        }

        return matches;
    }

    private boolean doMatches(final String message, final String digest) throws EncryptionException {
        try {
            byte[] digestBytes = null;

            if (format == Output.HEXADECIMAL) {
                digestBytes = Hex.decodeHex(digest.toCharArray());
            } else {
                digestBytes = Base64.decodeBase64(digest.getBytes(charset));
            }

            return matches(message, digestBytes);
        } catch (Exception e) {
            throw new EncryptionException(e);
        }
    }

    private boolean matches(final String message, final byte[] digest) throws Exception {
        byte[] salt = new byte[saltSizeBytes];
        System.arraycopy(digest, 0, salt, 0, saltSizeBytes);
        return Arrays.equals(digest(message, salt), digest);
    }

    private Digester getFallback() {
        Digester fallback = fallbackDigester;
        if (fallback == null && fallbackAlgorithm != null) {
            // Configure fully before publishing, so a concurrent caller never sees a half-built
            // digester (IRT-2695). Two threads may each build one; both are equivalent.
            fallback = new Digester();
            fallback.setProvider(provider);
            fallback.setAlgorithm(fallbackAlgorithm);
            fallback.setSaltSizeBytes(fallbackSaltSizeBytes);
            fallback.setIterations(fallbackIterations);
            fallback.setUsePBE(fallbackUsePBE);
            fallback.setKeySizeBits(fallbackKeySizeBits);
            fallback.setFormat(format);
            fallbackDigester = fallback;
        }
        return fallback;
    }
}
