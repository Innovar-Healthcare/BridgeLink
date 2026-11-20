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

## Upgrade - Built-in Derby Servers Are Pointed at Java 21 (IRT-2363)

Since 26.9 the server refuses to start on the built-in Derby database, the default,
with any Java older than 21. The launchers accept any Java from 17 to 21 and take the
first one they find, so on a machine with both Java 17 and Java 21 installed the
service could start on 17 and restart in a loop.

The Linux installer and the Linux RPM now check the database during every install
and upgrade. With the built-in Derby database they find an installed Java 21 and
point the service at it, through `INSTALL4J_JAVA_HOME_OVERRIDE` in a systemd drop-in,
`/etc/systemd/system/blservice.service.d/20-bridgelink-java.conf`. If no Java 21 is
installed, the installer does not start the service and says why on its last screen;
the RPM prints a warning. With an external database nothing changes, and Java 17 is
still supported. The macOS installer already did this. The Windows installer does
not.

The server's error message keeps its first sentence and now adds which Java it is
running on, from which folder, and how to point it at Java 21:

```
embedded Derby requires Java 21+ as of 26.9; upgrade Java or switch to an external database. This server is running Java 17 from <folder>. To use an installed Java 21, run the BridgeLink installer again on Linux or macOS, ...
```

Scripts that match the first sentence still match.

## Upgrade - Checking the Mail Server's Host Name

When BridgeLink sends email over SSL or STARTTLS, it has always checked that the mail
server's certificate comes from a trusted issuer, but not that the certificate was issued
for the mail server it meant to reach. Someone in the network path holding any trusted
certificate could pose as the mail server and read the mail login and the mail itself.

26.12.0 adds a setting that turns that check on: "Verify the mail server's host name",
under Secure Connection in the Email section of WebAdmin's Server settings page. It
covers every email the server sends over SSL or STARTTLS: SMTP Sender destinations,
alerts, the test email, email sent from channel scripts and transformers, and plugins that
send email through the server's email settings. A change applies to the next email, with
no restart, on every server that shares the database.

It is one setting for the whole server, but each mail path decides for itself whether to
encrypt. Alerts, plugins, and scripts that use the server's email settings follow Secure
Connection on the Server settings page. An SMTP Sender destination follows its own
Encryption setting, and a script that makes its own mail connection follows the encryption
it passes. So the check still applies to an SMTP Sender or a script set to SSL or STARTTLS
while the server's Secure Connection is None, and the checkbox can be changed whatever
Secure Connection is set to. It never applies to a send that is not encrypted.

- **Upgraded servers keep the check off**, so mail that works today keeps working. Turn it
  on once your mail servers' certificates name the host names BridgeLink connects to.
- **New installs have it on**, including for SMTP Sender destinations on a server whose
  own email is not set up.

While the check is on, sending fails when the mail server is reached by IP address, or
by a host name its certificate does not list. Use the test email on the Server settings
page to try the setting before you save it: the test follows the checkbox as it is on
screen. An SMTP Sender's own Send Test Email uses the saved setting. If a send fails after
you turn the check on, either change the SMTP host (on the Server settings page, on the
SMTP Sender destination, or in the script) to a name the certificate lists, or turn the
check off.

The desktop Administrator has no control for this setting, and saving its settings leaves
the setting as it is.

## Upgrade - HL7 v2 Strict Parser No Longer Reads Outside Files Named in an XML Message (IRT-1803)

BridgeLink 26.12.0 ships version 2.6.0 of HAPI, the HL7 library the HL7 v2 data type
uses when "Use Strict Parser" is turned on, in place of version 2.3. It ships on the
server and in the desktop Administrator. Version 2.3 followed every external entity
and external DTD named in an XML message, so a message could make the server read a
local file into the message or call another machine on its network. Version 2.6.0
does not follow them. A message whose DOCTYPE declares only inline content still
parses.

This affects only HL7 v2 channels with "Use Strict Parser" turned on, which is off by
default, and only for messages that arrive as XML or are converted from XML. Channels
using the default parser are unchanged; it already refused any DOCTYPE.

Two other changes in the output of a strict-parser channel come with the new library:

- A carriage return inside a field is now written as the escape `\X000d\` when XML is
  converted to pipe-delimited HL7. Version 2.3 wrote it raw, which split the segment in
  two at that point.
- An entity declared inside the message's own DOCTYPE is no longer filled in. The
  field that uses it comes out empty.

Symptom: a field that held a value from an outside file, an outside DTD or an inline
entity is empty after the upgrade. A field that held a carriage return now carries
`\X000d\`, and the extra segment version 2.3 split off at that point is gone; a
destination that read the text after the line break as its own segment sees it inside
the field instead.

Fix: send the value in the message itself rather than through an entity. A destination
that needs the line break back can unescape `\X000d\`. There is no setting to restore
the previous behaviour.

## Upgrade - New Installs Restrict the Default admin Login Until Its Password Is Changed (IRT-3530)

A new 26.12.0 install ships with `password.restrictgracesessions = true` in
`conf/mirth.properties`. A login whose password does not meet the password
requirements, including the default `admin`/`admin`, can then only read its own user
and change its own password. Every other API call that needs a login answers HTTP 403
with "Your password
does not meet the password requirements. Until it is changed, this login may only be
used to change it." This applies over a login session and over Basic authentication.
Once the password is changed, the restriction lifts.

Before this release, WebAdmin and the Administrator asked for a new password, but a
direct API call with `admin`/`admin` had full administrator access, so a server left on
the default password and reachable on the network could be taken over.

Change the default password with WebAdmin 26.9.0 or later, the Administrator, or the API
(`PUT /api/users/{id}/password`, using the id from `GET /api/users/current`). The
command-line interface cannot do it while restricted (its `user changepw` gets 403), so
change the password another way first.

Upgrades:

- **Windows and Linux installers and the RPM** keep your existing `mirth.properties`, so
  an upgraded server keeps the value it had. 26.9 shipped `false`. A file without the key
  behaves as `false`.
- **Docker image:** `conf/` comes from the image, not your volume, so a container
  recreated on 26.12.0 gets `true`. To keep the old behaviour while you rotate passwords,
  set `MP_PASSWORD_RESTRICTGRACESESSIONS=false`.

Before turning it on for an upgraded server, find the accounts it would affect: since
26.9, a session login with a password that fails the requirements raises a "Password
does not meet requirements" server event. An account that only uses Basic
authentication raises none, so check those by hand. Each affected account, automation
and integration accounts included, gets 403 until its password is changed.

## Fix - HL7 v2 Strict Parser No Longer Writes Message Text to the Server Log

On HL7 v2 channels with "Use Strict Parser" turned on, BridgeLink reads each message's
sender, message type and HL7 version as it arrives. When it could not read them, it
wrote an error to the server log that quoted part of the message: the first 50
characters of text that was not HL7, or the rejected value of a field that failed the
strict checks, such as a malformed date of birth. Messages that arrive as XML always
hit this, once per message on each connector.

In 26.12.0 that error line says only that the read failed, the kind of error and,
where known, the segment and field it failed at. It no longer carries any part of the
message. XML messages on these channels no longer write this error at all; their
sender, type and version stay empty, as before.

Channels using the default parser read these values the same way as before.
