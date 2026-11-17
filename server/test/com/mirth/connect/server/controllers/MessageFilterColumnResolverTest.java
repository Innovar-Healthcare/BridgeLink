/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.Test;

import com.mirth.connect.donkey.model.channel.MetaDataColumn;
import com.mirth.connect.donkey.model.channel.MetaDataColumnType;
import com.mirth.connect.model.filters.MessageFilter;
import com.mirth.connect.model.filters.elements.MetaDataSearchElement;

public class MessageFilterColumnResolverTest {

    private static final List<MetaDataColumn> CHANNEL_COLUMNS = Arrays.asList(new MetaDataColumn("PATIENT_ID", MetaDataColumnType.STRING, "patientId"), new MetaDataColumn("ORDER_NUM", MetaDataColumnType.NUMBER, "orderNum"));

    private static Supplier<List<MetaDataColumn>> columns(List<MetaDataColumn> columns) {
        return () -> columns;
    }

    private static MessageFilter metaDataSearch(String... columnNames) {
        List<MetaDataSearchElement> elements = new ArrayList<MetaDataSearchElement>();
        for (String columnName : columnNames) {
            elements.add(new MetaDataSearchElement(columnName, "=", "x", false));
        }
        MessageFilter filter = new MessageFilter();
        filter.setMetaDataSearch(elements);
        return filter;
    }

    private static MessageFilter textSearch(String... columnNames) {
        MessageFilter filter = new MessageFilter();
        filter.setTextSearch("x");
        filter.setTextSearchMetaDataColumns(new ArrayList<String>(Arrays.asList(columnNames)));
        return filter;
    }

    @Test
    public void knownColumnsPassUnchanged() {
        MessageFilter filter = metaDataSearch("PATIENT_ID", "ORDER_NUM");

        MessageFilterColumnResolver.resolve(filter, columns(CHANNEL_COLUMNS));

        assertEquals("PATIENT_ID", filter.getMetaDataSearch().get(0).getColumnName());
        assertEquals("ORDER_NUM", filter.getMetaDataSearch().get(1).getColumnName());
    }

    @Test
    public void differentCaseResolvesToChannelSpelling() {
        MessageFilter filter = metaDataSearch("patient_id");
        filter.setTextSearchMetaDataColumns(new ArrayList<String>(Arrays.asList("Patient_Id")));

        MessageFilterColumnResolver.resolve(filter, columns(CHANNEL_COLUMNS));

        assertEquals("PATIENT_ID", filter.getMetaDataSearch().get(0).getColumnName());
        assertEquals(Collections.singletonList("PATIENT_ID"), filter.getTextSearchMetaDataColumns());
    }

    @Test
    public void unknownMetaDataSearchColumnIsRejected() {
        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(metaDataSearch("PATIENT_ID", "NOT_A_COLUMN"), columns(CHANNEL_COLUMNS)));
    }

    @Test
    public void unknownTextSearchColumnIsRejected() {
        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(textSearch("PATIENT_ID", "NOT_A_COLUMN"), columns(CHANNEL_COLUMNS)));
    }

    @Test
    public void identifierBreakoutIsRejected() {
        String[] attempts = { "PATIENT_ID\" = '' OR \"1\"=\"1", "PATIENT_ID; DROP TABLE D_M1", "PATIENT_ID ", "" };

        for (String attempt : attempts) {
            assertThrows(attempt, InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(metaDataSearch(attempt), columns(CHANNEL_COLUMNS)));
            assertThrows(attempt, InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(textSearch(attempt), columns(CHANNEL_COLUMNS)));
        }
    }

    @Test
    public void nullEntriesAreRejected() {
        MessageFilter nullElement = new MessageFilter();
        nullElement.setMetaDataSearch(new ArrayList<MetaDataSearchElement>(Collections.singletonList(null)));

        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(nullElement, columns(CHANNEL_COLUMNS)));
        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(metaDataSearch((String) null), columns(CHANNEL_COLUMNS)));
        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(textSearch((String) null), columns(CHANNEL_COLUMNS)));
    }

    @Test
    public void missingChannelRejectsAnyCustomColumn() {
        assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(metaDataSearch("PATIENT_ID"), columns(null)));
    }

    @Test
    public void nullChannelColumnEntriesAreIgnored() {
        // The no-arg constructor is the only way to get a column with a null name.
        List<MetaDataColumn> withNulls = Arrays.asList(null, new MetaDataColumn(), new MetaDataColumn("PATIENT_ID", MetaDataColumnType.STRING, null));
        MessageFilter filter = metaDataSearch("PATIENT_ID");

        MessageFilterColumnResolver.resolve(filter, columns(withNulls));

        assertEquals("PATIENT_ID", filter.getMetaDataSearch().get(0).getColumnName());
    }

    @Test
    public void channelColumnsAreNotLookedUpWithoutCustomColumns() {
        AtomicBoolean lookedUp = new AtomicBoolean(false);
        Supplier<List<MetaDataColumn>> tracking = () -> {
            lookedUp.set(true);
            return CHANNEL_COLUMNS;
        };

        MessageFilter noColumns = new MessageFilter();
        noColumns.setTextSearch("x");
        MessageFilterColumnResolver.resolve(noColumns, tracking);

        MessageFilter emptyLists = new MessageFilter();
        emptyLists.setMetaDataSearch(new ArrayList<MetaDataSearchElement>());
        emptyLists.setTextSearchMetaDataColumns(new ArrayList<String>());
        MessageFilterColumnResolver.resolve(emptyLists, tracking);

        assertFalse(lookedUp.get());
        assertNull(noColumns.getTextSearchMetaDataColumns());
    }

    @Test
    public void channelColumnsAreLookedUpOnce() {
        int[] lookups = { 0 };
        Supplier<List<MetaDataColumn>> counting = () -> {
            lookups[0]++;
            return CHANNEL_COLUMNS;
        };
        MessageFilter filter = metaDataSearch("PATIENT_ID", "ORDER_NUM");
        filter.setTextSearchMetaDataColumns(new ArrayList<String>(Arrays.asList("PATIENT_ID")));

        MessageFilterColumnResolver.resolve(filter, counting);

        assertEquals(1, lookups[0]);
    }

    @Test
    public void exceptionDoesNotEchoTheColumnName() {
        String hostile = "PATIENT_ID\"\r\nFAKE LOG LINE";

        InvalidMetaDataColumnException e = assertThrows(InvalidMetaDataColumnException.class, () -> MessageFilterColumnResolver.resolve(metaDataSearch(hostile), columns(CHANNEL_COLUMNS)));

        assertFalse(e.getMessage().contains("FAKE LOG LINE"));
        assertTrue(e.getMessage().contains("unknown metadata column"));
    }
}
