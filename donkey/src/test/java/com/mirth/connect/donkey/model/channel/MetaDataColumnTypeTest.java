/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.donkey.model.channel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.apache.commons.beanutils.converters.BigDecimalConverter;
import org.apache.commons.beanutils.converters.BooleanConverter;
import org.apache.commons.beanutils.converters.StringConverter;
import org.apache.commons.lang3.StringUtils;
import org.junit.Test;

/**
 * IRT-2832: castValue shares one converter of each kind instead of creating one per call. These
 * tests pin its results to what a fresh converter gives (the behavior before the change), on one
 * thread and on several at once.
 */
public class MetaDataColumnTypeTest {

    private static final List<Object> STRING_INPUTS = Arrays.asList("ADT-A01", "", " padded ", 42, 12.5d, true,
            StringUtils.repeat('x', 300), new StringBuilder("sb"));
    private static final List<Object> BOOLEAN_INPUTS = Arrays.asList("true", "false", "yes", "no", "y", "n", "on",
            "off", "1", "0", "TRUE", Boolean.TRUE, Boolean.FALSE);
    private static final List<Object> NUMBER_INPUTS = Arrays.asList("0", "12", "12.50", "-3.25", 7, 7L, 2.5d,
            new BigDecimal("9999999999999999"));

    private static Object freshString(Object value) {
        String s = (String) new StringConverter().convert(String.class, value);
        return s.length() > 255 ? StringUtils.substring(s, 0, 255) : s;
    }

    private static Object freshBoolean(Object value) {
        return new BooleanConverter().convert(Boolean.class, value);
    }

    private static Object freshNumber(Object value) {
        return new BigDecimalConverter().convert(BigDecimal.class, value);
    }

    @Test
    public void nullStaysNull() throws Exception {
        for (MetaDataColumnType type : MetaDataColumnType.values()) {
            assertNull(type.castValue(null));
        }
    }

    @Test
    public void stringMatchesAFreshConverter() throws Exception {
        for (Object in : STRING_INPUTS) {
            assertEquals(String.valueOf(in), freshString(in), MetaDataColumnType.STRING.castValue(in));
        }
        assertEquals(255, ((String) MetaDataColumnType.STRING.castValue(StringUtils.repeat('x', 300))).length());
    }

    @Test
    public void booleanMatchesAFreshConverter() throws Exception {
        for (Object in : BOOLEAN_INPUTS) {
            assertEquals(String.valueOf(in), freshBoolean(in), MetaDataColumnType.BOOLEAN.castValue(in));
        }
    }

    @Test
    public void numberMatchesAFreshConverter() throws Exception {
        for (Object in : NUMBER_INPUTS) {
            assertEquals(String.valueOf(in), freshNumber(in), MetaDataColumnType.NUMBER.castValue(in));
        }
    }

    @Test
    public void badValuesStillThrow() {
        expectFailure(MetaDataColumnType.BOOLEAN, "maybe");
        expectFailure(MetaDataColumnType.NUMBER, "twelve");
        expectFailure(MetaDataColumnType.NUMBER, "10000000000000000");
        // and a good value right after a failure still converts (no state left behind)
        try {
            assertEquals(Boolean.TRUE, MetaDataColumnType.BOOLEAN.castValue("yes"));
            assertEquals(new BigDecimal("5"), MetaDataColumnType.NUMBER.castValue("5"));
        } catch (MetaDataColumnException e) {
            fail(e.toString());
        }
    }

    private static void expectFailure(MetaDataColumnType type, Object value) {
        try {
            type.castValue(value);
            fail(type + " accepted " + value);
        } catch (MetaDataColumnException expected) {
        }
    }

    @Test
    public void manyThreadsGetTheSameAnswers() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Void>> futures = new ArrayList<Future<Void>>();
            for (int t = 0; t < 8; t++) {
                futures.add(pool.submit(new Callable<Void>() {
                    @Override
                    public Void call() throws Exception {
                        for (int i = 0; i < 2000; i++) {
                            for (Object in : STRING_INPUTS) {
                                assertEquals(freshString(in), MetaDataColumnType.STRING.castValue(in));
                            }
                            for (Object in : BOOLEAN_INPUTS) {
                                assertEquals(freshBoolean(in), MetaDataColumnType.BOOLEAN.castValue(in));
                            }
                            for (Object in : NUMBER_INPUTS) {
                                assertEquals(freshNumber(in), MetaDataColumnType.NUMBER.castValue(in));
                            }
                        }
                        return null;
                    }
                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
