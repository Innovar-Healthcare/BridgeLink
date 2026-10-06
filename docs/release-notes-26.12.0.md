# BridgeLink 26.12.0 Release Notes

## Upgrade - Extensions Must List 26.12.0 (IRT-2679)

All bundled connectors, data types and plugins are already marked for 26.12.0. The
Dynamic Lookup Gateway, Message Trends and Version History extensions now list
26.12.0 alongside the versions they already supported, so they load on 26.12.0
without any action.

An extension or plugin built for 26.9 must add 26.12.0 to the `<mirthVersion>`
element of its `plugin.xml` before it will load on 26.12.0. A connector must also
add it to its `source.xml` and `destination.xml`.

The server matches `<mirthVersion>` as an exact string
(`ExtensionLoader.isExtensionCompatible`). There are no version ranges and no
"greater than" matching, so a version that is not listed does not match.

An extension that does not list 26.12.0 is skipped at startup, and the only trace
is a log line. Its connectors, data types or plugin features then simply appear to
be missing. If a connector or data type you rely on disappears after the upgrade,
check its `<mirthVersion>` first.

A comma-separated list lets one build load on both versions:

```xml
<mirthVersion>26.9.0, 26.12.0</mirthVersion>
```
