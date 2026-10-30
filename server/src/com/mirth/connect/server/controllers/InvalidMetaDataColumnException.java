/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.server.controllers;

/**
 * Thrown when a message filter references a custom metadata column that the channel does not
 * define. The message is deliberately generic: the offending name is caller-supplied text and is
 * never echoed back into the exception, the response, or the log.
 */
public class InvalidMetaDataColumnException extends RuntimeException {

    public InvalidMetaDataColumnException() {
        super("Message filter references an unknown metadata column");
    }
}
