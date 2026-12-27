/*
 * Copyright (c) Innovar Healthcare. All rights reserved.
 * IRT-5127: Dynamic Lookup Gateway skipped required schema migrations when multiple
 * BridgeLink databases shared one MySQL instance (GitHub issue #226).
 */

package com.mirth.connect.plugins.dynamiclookup.server.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

/**
 * Regression test for issue #226: when several BridgeLink databases live on one MySQL instance, the
 * dynamic-lookup schema check used NULL catalog/schema in the JDBC metadata calls. MySQL
 * Connector/J (nullDatabaseMeansCurrent=false by default) then matched tables and columns in OTHER
 * databases, so a column that exists only in a sibling database was reported present here and the
 * required migration was skipped. The fix scopes the metadata calls to the connection's current
 * catalog/schema. These tests stand in a catalog-aware fake metadata object and assert the lookups
 * are scoped to the current catalog, not NULL.
 */
@RunWith(MockitoJUnitRunner.class)
public class LookupDbUtilTest {

    private static final String CURRENT_CATALOG = "bridgelink_app";

    @Mock
    private Connection connection;
    @Mock
    private DatabaseMetaData metaData;
    @Mock
    private ResultSet tablePresentHere;
    @Mock
    private ResultSet columnPresentOnlyElsewhere;
    @Mock
    private ResultSet columnAbsentHere;

    @Before
    public void setUp() throws Exception {
        when(connection.getMetaData()).thenReturn(metaData);
        when(connection.getCatalog()).thenReturn(CURRENT_CATALOG);
        when(connection.getSchema()).thenReturn(null);

        // The table exists in the current database (old, un-migrated copy).
        when(tablePresentHere.next()).thenReturn(true);
        // A column lookup scoped to the current database finds nothing (column not migrated here)...
        when(columnAbsentHere.next()).thenReturn(false);
        // ...but an un-scoped lookup would leak a match from a sibling database. Lenient because the
        // fixed code never issues an un-scoped lookup, so this stub models only the pre-fix path.
        lenient().when(columnPresentOnlyElsewhere.next()).thenReturn(true);

        // getTables answers by catalog: present in the current catalog, and (to model the leak)
        // also present when the catalog is NULL.
        when(metaData.getTables(any(), any(), anyString(), any())).thenReturn(tablePresentHere);

        // getColumns answers by catalog: empty when correctly scoped to the current catalog,
        // a leaked row when the catalog is NULL (the pre-fix behaviour).
        when(metaData.getColumns(any(), any(), anyString(), anyString())).thenAnswer(invocation -> {
            String catalog = invocation.getArgument(0);
            return CURRENT_CATALOG.equals(catalog) ? columnAbsentHere : columnPresentOnlyElsewhere;
        });
    }

    @Test
    public void columnExists_scopesMetadataToCurrentCatalog_soSiblingDatabaseDoesNotLeak() throws Exception {
        boolean exists = LookupDbUtil.columnExists(connection, "LOOKUP_GROUP", "VALUE_TYPE");

        // Pre-fix (NULL catalog) this returned true from a sibling database and the migration was
        // skipped. Scoped to the current catalog, the missing column is correctly reported absent.
        assertFalse("column must be reported absent in the current database", exists);

        ArgumentCaptor<String> catalog = ArgumentCaptor.forClass(String.class);
        verify(metaData, atLeastOnce()).getColumns(catalog.capture(), any(), anyString(), anyString());
        assertNotNull("getColumns must be scoped to a catalog, not NULL", catalog.getValue());
        assertEquals(CURRENT_CATALOG, catalog.getValue());
    }

    @Test
    public void tableExists_scopesMetadataToCurrentCatalog() throws Exception {
        boolean exists = LookupDbUtil.tableExists(connection, "LOOKUP_GROUP");
        assertEquals(true, exists);

        ArgumentCaptor<String> catalog = ArgumentCaptor.forClass(String.class);
        verify(metaData, atLeastOnce()).getTables(catalog.capture(), any(), anyString(), any());
        assertNotNull("getTables must be scoped to a catalog, not NULL", catalog.getValue());
        assertEquals(CURRENT_CATALOG, catalog.getValue());
    }
}
