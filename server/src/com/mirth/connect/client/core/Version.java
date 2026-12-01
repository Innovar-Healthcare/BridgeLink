/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 *
 * Copyright (c) NextGen Healthcare. All rights reserved.
 * https://www.nextgen.com/products-and-services/integration-engine
 *
 * Copyright (c) 2025 Innovar Healthcare. All rights reserved
 * This project is a fork of Mirth Connect by Nextgen Healthcare.
 * It has been modified and maintained independently by Innovar Healthcare.
 */

package com.mirth.connect.client.core;

import com.thoughtworks.xstream.annotations.XStreamAlias;

@XStreamAlias("version")
public enum Version {
    // @formatter:off

    /*
     * When a new version of BridgeLink is released, do the following:
     * 1) Add the new version to the end of the list below (the list must be kept in historical order)
     * 2) Specify a Migrator class for the new version in the ServerMigrator class
     * 3) Add migration code/classes for any plugins that need to be migrated (don't forget the MigratableConverter class)
     */
    V0("0"),
    V1("1"),
    V2("2"),
    V3("3"),
    V4("4"),
    V5("5"),
    V6("6"),
    V7("7"),
    V8("8"),
    V9("9", "2.2.0"),
    V3_0_0("3.0.0"),
    V3_0_1("3.0.1"),
    V3_0_2("3.0.2"),
    V3_0_3("3.0.3"),
    V3_1_0("3.1.0"),
    V3_1_1("3.1.1"),
    V3_2_0("3.2.0"),
    V3_2_1("3.2.1"),
    V3_2_2("3.2.2"),
    V3_3_0("3.3.0"),
    V3_3_1("3.3.1"),
    V3_3_2("3.3.2"),
    V3_4_0("3.4.0"),
    V3_4_1("3.4.1"),
    V3_4_2("3.4.2"),
    V3_5_0("3.5.0"),
    V3_5_1("3.5.1"),
    V3_5_2("3.5.2"),
    V3_6_0("3.6.0"),
    V3_6_1("3.6.1"),
    V3_6_2("3.6.2"),
    V3_7_0("3.7.0"),
    V3_7_1("3.7.1"),
    V3_8_0("3.8.0"),
    V3_8_1("3.8.1"),
    V3_9_0("3.9.0"),
    v3_9_1("3.9.1"),
    v3_10_0("3.10.0"),
    v3_10_1("3.10.1"),
    v3_11_0("3.11.0"),
    v3_11_1("3.11.1"),
    v3_12_0("3.12.0"),
    v4_0_0("4.0.0"),
	v4_0_1("4.0.1"),
	v4_1_0("4.1.0"),
	v4_1_1("4.1.1"),
	v4_2_0("4.2.0"),
    v4_3_0("4.3.0"),
    v4_4_0("4.4.0"),
    v4_4_1("4.4.1"),
    v4_4_2("4.4.2"),
    v4_5_0("4.5.0"),
    v4_5_1("4.5.1"),
    v4_5_2("4.5.2"),
    v4_5_3("4.5.3"),//BridgeLink

    v4_5_4("4.5.4"), //BridgeLink
    v4_6_0("4.6.0"),//BridgeLink
    v4_6_1("4.6.1"), //BridgeLink
    v26_3_0("26.3.0"), //BridgeLink — SMTP OAuth
    v26_3_1("26.3.1"), //BridgeLink
    v26_6_0("26.6.0"), //BridgeLink
    v26_6_1("26.6.1"), //BridgeLink
    v26_9_0("26.9.0"), //BridgeLink - mssql-jdbc CVE / jTDS removal (CVE-04)
    v26_12_0("26.12.0"); //BridgeLink

    // @formatter:on

    private String schemaVersion;
    private String versionString;

    private Version(String schemaVersion) {
        this.schemaVersion = schemaVersion;
        this.versionString = schemaVersion;
    }

    private Version(String schemaVersion, String versionString) {
        this.schemaVersion = schemaVersion;
        this.versionString = versionString;
    }

    public Version getNextVersion() {
        if (ordinal() < getLatest().ordinal()) {
            return values()[ordinal() + 1];
        } else {
            return null;
        }
    }

    @Override
    public String toString() {
        return versionString;
    }

    public String toPackageString() {
        return "v" + versionString.replaceAll("\\.", "");
    }

    public String getSchemaVersion() {
        return schemaVersion;
    }

    public static Version getApiEarliest() {
        return V3_4_0;
    }

    public static Version getLatest() {
        Version[] allVersions = values();
        return allVersions[allVersions.length - 1];
    }

    public static Version fromString(String value) {
        for (Version version : values()) {
            if (version.getSchemaVersion().equals(value)) {
                return version;
            }
        }

        return null;
    }
}
