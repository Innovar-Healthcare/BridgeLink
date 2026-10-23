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

## Upgrade - HTTP Listener Rejects Chunked Requests With Bare LF Line Endings (IRT-2544)

BridgeLink 26.12.0 ships Jetty 12.0.40, which fixes CVE-2026-19203, an HTTP request
smuggling flaw. As part of that fix, the HTTP Listener now requires CRLF line endings
inside a chunked request body: on each chunk-size line, after each chunk's data, and
in any trailers. A chunked request that uses a bare LF in those places is rejected
with HTTP 400.

Requests sent with `Content-Length` are not affected, and neither are bare LF line
endings in the request line or headers. The Web Service Listener does not use Jetty
and is not affected. Standard HTTP client libraries already send CRLF; a sender that
writes HTTP by hand over a raw socket is the case to check.

Symptom: the sending system receives HTTP 400. The channel shows no message for the
request, and the server log records nothing, because the request is rejected before
it reaches the channel. If a channel that worked on 26.9 stops receiving from one
particular sender after the upgrade, check whether that sender uses chunked transfer
encoding.

Fix: correct the sender to use CRLF line endings. There is no setting to restore the
previous behaviour.
