/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.connectors.jdbc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

/**
 * Reduces a JDBC connection URL to the part that is safe to write into an audit event: the host
 * and port the driver connects to, or the database file for SQLite (IRT-2915).
 * <p>
 * A JDBC URL can carry credentials in several driver-specific places ({@code user:pass@host},
 * {@code ;password=...}, {@code ?password=...}, Oracle's {@code user/pass@host}), which is why the
 * full URL is excluded from audit. This class never returns any part of the URL other than the
 * host and port, or the SQLite file path, and only when that part consists entirely of a
 * restricted character set. Anything it cannot parse with confidence is reduced to the driver
 * prefix alone (for example {@code jdbc:oracle}), so an unrecognised format records less, never
 * more.
 */
public class JdbcUrlTarget {

    static final String UNKNOWN = "unknown";

    static final int MAX_LENGTH = 255;

    private static final int MAX_HOSTS = 5;

    private static final Pattern SUBPROTOCOL_PATTERN = Pattern.compile("[A-Za-z0-9-]+");

    /**
     * At most one nested subprotocol, as in {@code jdbc:jtds:sqlserver://}. A longer chain such as
     * {@code file:C://} is a path, not an authority.
     */
    private static final Pattern NESTED_SUBPROTOCOL_PATTERN = Pattern.compile("([A-Za-z0-9-]{2,}:)?");

    /** A host name or IPv4 address, with an optional port. */
    private static final Pattern HOST_PORT_PATTERN = Pattern.compile("[A-Za-z0-9._-]+(:[0-9]{1,5})?");

    /** A bracketed IPv6 address, with an optional port. */
    private static final Pattern IPV6_HOST_PORT_PATTERN = Pattern.compile("\\[[0-9A-Fa-f:.]+\\](:[0-9]{1,5})?");

    /** The characters a SQLite file path may contain: no control characters, quotes or separators. */
    private static final Pattern FILE_PATH_PATTERN = Pattern.compile("[A-Za-z0-9 ._/\\\\:~()-]+");

    private JdbcUrlTarget() {}

    /**
     * Returns the audit-safe target for the given JDBC URL. Never returns null, and never returns
     * user names, passwords, database names or connection properties.
     */
    public static String describe(String url) {
        if (StringUtils.isBlank(url)) {
            return UNKNOWN;
        }

        String trimmed = url.trim();
        if (!trimmed.regionMatches(true, 0, "jdbc:", 0, 5)) {
            return UNKNOWN;
        }

        String afterJdbc = trimmed.substring(5);
        int colon = afterJdbc.indexOf(':');
        String subprotocol = colon < 0 ? afterJdbc : afterJdbc.substring(0, colon);
        if (!SUBPROTOCOL_PATTERN.matcher(subprotocol).matches()) {
            return UNKNOWN;
        }

        String prefix = "jdbc:" + subprotocol.toLowerCase(Locale.ROOT);
        if (colon < 0) {
            return prefix;
        }

        String rest = afterJdbc.substring(colon + 1);
        String target;
        if (prefix.equals("jdbc:sqlite")) {
            target = describeSqlite(rest);
        } else if (prefix.equals("jdbc:oracle")) {
            target = describeOracle(rest);
        } else {
            target = describeAuthority(rest);
        }

        return target != null ? target : prefix;
    }

    /**
     * {@code jdbc:sqlite:<path>[?params]}. Returns the path, without any parameters.
     */
    private static String describeSqlite(String rest) {
        String path = StringUtils.substringBefore(rest, "?");
        if (path.isEmpty() || path.length() > MAX_LENGTH || !FILE_PATH_PATTERN.matcher(path).matches()) {
            return null;
        }
        return path;
    }

    /**
     * {@code jdbc:oracle:thin:[user/pass]@host:port:sid} or {@code ...@//host:port/service}. The
     * host follows the last '@', so any credentials before it are dropped. A TNS descriptor
     * ({@code @(DESCRIPTION=...)}) is not parsed.
     */
    private static String describeOracle(String rest) {
        // Drop connection properties first, so an '@' inside one is not mistaken for the host's
        String beforeProperties = StringUtils.substringBefore(rest, "?");
        int at = beforeProperties.lastIndexOf('@');
        if (at < 0) {
            return null;
        }

        String address = beforeProperties.substring(at + 1);
        if (address.startsWith("//")) {
            address = address.substring(2);
        }

        // host:port:sid -> keep host:port; host:port/service -> keep host:port
        address = StringUtils.substringBefore(address, "/");
        String[] parts = address.split(":", -1);
        String hostPort = parts.length >= 2 ? parts[0] + ":" + parts[1] : parts[0];

        return validHostList(hostPort);
    }

    /**
     * The {@code //authority/...} form shared by most drivers, including MySQL, PostgreSQL, SQL
     * Server and network Derby. Credentials before the last '@' in the authority are dropped, and
     * so is everything after it ({@code /db}, {@code ;props}, {@code ?props}).
     */
    private static String describeAuthority(String rest) {
        int slashes = rest.indexOf("//");
        // Only a nested subprotocol may precede the authority
        if (slashes < 0 || !NESTED_SUBPROTOCOL_PATTERN.matcher(rest.substring(0, slashes)).matches()) {
            return null;
        }

        String afterSlashes = rest.substring(slashes + 2);
        String authority = afterSlashes;
        authority = StringUtils.substringBefore(authority, "/");
        authority = StringUtils.substringBefore(authority, ";");
        authority = StringUtils.substringBefore(authority, "?");
        authority = StringUtils.substringBefore(authority, "#");

        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        } else if (afterSlashes.indexOf('@') >= 0) {
            /*
             * An '@' after the authority is either inside a connection property or the end of
             * credentials that contain a '/', ';', '?' or '#' (user:12/34@host). The two cannot be
             * told apart, and in the second case the "authority" above is a piece of the
             * credentials, so record nothing beyond the prefix.
             */
            return null;
        }

        return validHostList(authority);
    }

    /**
     * Validates a comma-separated list of host[:port] entries (failover URLs list several). Returns
     * null unless every entry matches the restricted pattern.
     */
    private static String validHostList(String hosts) {
        if (hosts.isEmpty() || hosts.length() > MAX_LENGTH) {
            return null;
        }

        String[] entries = hosts.split(",", -1);
        if (entries.length > MAX_HOSTS) {
            return null;
        }

        List<String> valid = new ArrayList<String>(entries.length);
        for (String entry : entries) {
            if (!HOST_PORT_PATTERN.matcher(entry).matches() && !IPV6_HOST_PORT_PATTERN.matcher(entry).matches()) {
                return null;
            }
            valid.add(entry);
        }

        return StringUtils.join(valid, ",");
    }
}
