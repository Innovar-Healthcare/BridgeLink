/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.commons.collections4.CollectionUtils;

import com.mirth.connect.donkey.model.channel.MetaDataColumn;
import com.mirth.connect.model.filters.MessageFilter;
import com.mirth.connect.model.filters.elements.MetaDataSearchElement;

/**
 * Resolves the custom metadata column names in a {@link MessageFilter} against the columns the
 * channel defines.
 *
 * <p>
 * The message search mappers place these names into SQL as identifiers ({@code ${...}}), which
 * cannot be bound as parameters. Every referenced name is therefore matched, case-insensitively,
 * against the channel's columns and replaced with the channel's own spelling, so the text that
 * reaches SQL always comes from the channel definition and never from the caller. Any name that
 * does not match fails the whole filter before a query runs.
 */
final class MessageFilterColumnResolver {

    private MessageFilterColumnResolver() {}

    /**
     * Replaces every custom metadata column name in the filter with the channel's spelling of it.
     *
     * @param filter
     *            the filter to resolve in place
     * @param channelColumns
     *            supplies the channel's metadata columns; only called when the filter references at
     *            least one custom column, and may return null when the channel cannot be found
     * @throws InvalidMetaDataColumnException
     *             if the filter references a column the channel does not define
     */
    static void resolve(MessageFilter filter, Supplier<List<MetaDataColumn>> channelColumns) {
        List<MetaDataSearchElement> metaDataSearch = filter.getMetaDataSearch();
        List<String> textSearchColumns = filter.getTextSearchMetaDataColumns();

        if (CollectionUtils.isEmpty(metaDataSearch) && CollectionUtils.isEmpty(textSearchColumns)) {
            return;
        }

        // MetaDataColumn upper-cases its name, so upper-casing the request is enough to match.
        Map<String, String> canonicalNames = new HashMap<String, String>();
        List<MetaDataColumn> columns = channelColumns.get();

        if (columns != null) {
            for (MetaDataColumn column : columns) {
                if (column != null && column.getName() != null) {
                    canonicalNames.put(column.getName().toUpperCase(Locale.ROOT), column.getName());
                }
            }
        }

        if (CollectionUtils.isNotEmpty(metaDataSearch)) {
            for (MetaDataSearchElement element : metaDataSearch) {
                if (element == null) {
                    throw new InvalidMetaDataColumnException();
                }
                element.setColumnName(lookup(canonicalNames, element.getColumnName()));
            }
        }

        if (CollectionUtils.isNotEmpty(textSearchColumns)) {
            List<String> resolved = new ArrayList<String>(textSearchColumns.size());
            for (String column : textSearchColumns) {
                resolved.add(lookup(canonicalNames, column));
            }
            filter.setTextSearchMetaDataColumns(resolved);
        }
    }

    private static String lookup(Map<String, String> canonicalNames, String name) {
        String canonical = name == null ? null : canonicalNames.get(name.toUpperCase(Locale.ROOT));

        if (canonical == null) {
            throw new InvalidMetaDataColumnException();
        }

        return canonical;
    }
}
