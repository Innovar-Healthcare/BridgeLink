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
smuggling flaw. As part of that fix, the HTTP Listener and the HTTPS Listener (SSL
Settings) now require CRLF line endings inside a chunked request body: on each
chunk-size line, after each chunk's data, and in any trailers. A chunked request that
uses a bare LF in those places is rejected with HTTP 500.

Requests sent with `Content-Length` are not affected, and neither are bare LF line
endings in the request line or headers. The Web Service Listener does not use Jetty
and is not affected. Standard HTTP client libraries already send CRLF; a sender that
writes HTTP by hand over a raw socket is the case to check.

Symptom: the sending system receives HTTP 500, and `mirth.log` records an ERROR
"Error receiving message" for each rejected request. The channel shows no message for
the request, because it is rejected before it reaches the channel. If a channel that
worked on 26.9 stops receiving from one particular sender after the upgrade, check
whether that sender uses chunked transfer encoding.

Fix: correct the sender to use CRLF line endings. There is no setting to restore the
previous behaviour.

## Upgrade - Netty and the AWS Asynchronous HTTP Client Are No Longer Shipped (IRT-3145)

BridgeLink 26.12.0 no longer ships Netty or the AWS SDK's asynchronous HTTP client
(`netty-nio-client`). In 26.9 these were in `server-lib/aws/ext/netty/`. Nothing in
BridgeLink used them: the File connector's Amazon S3 support uses the AWS SDK's
synchronous client, which is unchanged. Removing them clears the Netty findings
from vulnerability scans of the 26.12.0 media.

This affects you only if your own code used those jars: a channel script or code
template that builds an AWS asynchronous client, such as `S3AsyncClient`, or calls
`io.netty` classes directly, or a custom library that expects them on the server
classpath.

Symptom: building an AWS asynchronous client fails with `SdkClientException: Unable
to load an HTTP implementation from any provider in the chain`. A channel script that
uses `io.netty` classes fails with a JavaScript `TypeError`, and Java code fails with
`NoClassDefFoundError`. Synchronous AWS clients, such as `S3Client`, are not affected.

Fix: use the synchronous client instead. If you need the asynchronous client, copy
the `aws/ext/netty/` directory out of your 26.9 `server-lib` before you upgrade, or
take it from the 26.9 `.tar.gz`. After the upgrade, put it in `custom-lib`, set
`server.includecustomlib = true` in `mirth.properties`, and restart the server. Those
jars then load exactly as they did in 26.9, and they also bring back the Netty
findings in vulnerability scans. The `netty-nio-client` jar must match the AWS SDK
version BridgeLink ships, which is 2.55.8 in both 26.9 and 26.12.0.
