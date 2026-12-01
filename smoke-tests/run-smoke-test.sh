#!/bin/bash
# smoke-tests/run-smoke-test.sh
# Boot/teardown orchestrator for the NET-01/02/05 end-to-end smoke harness (IRT-1491).
#
# Launches the real assembled BridgeLink distribution (server/setup/) directly on the
# runner JVM (D-01), with embedded Derby, per-run random ports, and an auto-generated
# keystore, health-checks it over HTTPS, then tears down cleanly (D-03/D-04).
#
# Structured in named stages (preflight -> ports -> patch_properties -> launch_server ->
# health_check -> import_deploy [18-05] -> pump/assert [18-06/18-07] -> teardown) so later
# plans can extend this script without redesigning process lifecycle.
#
# Usage: smoke-tests/run-smoke-test.sh [--db derby|mysql|postgres|mssql] [--boot-only]
#                                       [--deploy-only] [--help]
#
# Prerequisite: build the distribution once —
#   cd server && ant -f mirth-build.xml -Dskip.signing=true -Dskip.build.tests=true
#
# Satisfies: NET-01 (D-01/D-03), plan 18-01 must_haves (boot/teardown proven twice
# consecutively, 127.0.0.1-only bind, fresh keystore/appdata per run). Plan 18-05 adds the
# import/deploy stage (D-05/D-06): all 12 reference channel fixtures are imported over
# REST, deployed in parallel, and polled to STARTED, with FATAL InvalidChannel detection
# (the NET-05 break-proof detection mechanism). Plan 18-09 adds the 11th fixture
# (legacy-migration-test.xml, a genuinely legacy schema-3.6.0 export) so every run also
# exercises Channel.migrateX()/MigratableConverter/MirthDomReader -- the exact seam behind
# the v26.6.0 xstream rollback. Plan 18-10 adds the 12th fixture
# (legacy-migration-3-4-test.xml, a schema-3.4.0 channel root) which forces
# Channel.migrate3_5_0() -- the exact DOM-mutation-then-reload seam the regression broke --
# closing the NET-05/SC-4 break-proof gap. Plans 18.1-02/03/04 add 8 more fixtures
# (NET-06, HTTP connector parameter coverage): response/xmlBody/binary-recv clusters,
# source auth (Basic/Digest), and sender-params/sender-timeout/binary-send -- bringing
# the total to 20 reference channels.
set -euo pipefail

# ---------------------------------------------------------------------------
# Argument parsing
# ---------------------------------------------------------------------------
DB_TYPE="derby"   # default (D-03: only derby is functional in Phase 18)
BOOT_ONLY=0
DEPLOY_ONLY=0
# IRT-2217 (Phase 26.12 plan 04, criterion 4): when supplied, patch_properties writes
# server.defaultencoding = <charset> into the built mirth.properties (the pinned-encoding
# leg). Left empty by default -- the UTF-8-default leg, no server.defaultencoding write.
DEFAULT_ENCODING=""

usage() {
    echo "Usage: $0 [--db derby|mysql|postgres|mssql] [--boot-only] [--deploy-only] [--default-encoding <charset>] [--help]"
    echo ""
    echo "  --db <backend>   Database backend (default: derby). Only 'derby' is functional"
    echo "                   in Phase 18 — other values are accepted but fail fast with a"
    echo "                   'not yet supported' message (see D-03 / Phase 24)."
    echo "  --boot-only      Stop after the health check succeeds; tear down immediately."
    echo "                   Skips the import/deploy stage and everything after it."
    echo "  --deploy-only    Boot + import + deploy all 20 reference channels, then tear"
    echo "                   down (no message pump/assert driver — that's 18-06/18-07)."
    echo "                   Mutually exclusive with --boot-only."
    echo "  --default-encoding <charset>   Patch server.defaultencoding = <charset> into the"
    echo "                   built mirth.properties before boot (IRT-2217 criterion 4's"
    echo "                   pinned-encoding leg, e.g. windows-1252). Omit for the"
    echo "                   UTF-8-default leg (no write)."
    echo "  --help           Show this message and exit 0."
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --db)
            shift
            if [[ $# -eq 0 ]]; then
                echo "Error: --db requires a value (derby|mysql|postgres|mssql)" >&2
                exit 1
            fi
            DB_TYPE="$1"
            shift
            ;;
        --boot-only)
            BOOT_ONLY=1
            shift
            ;;
        --deploy-only)
            DEPLOY_ONLY=1
            shift
            ;;
        --default-encoding)
            shift
            if [[ $# -eq 0 ]]; then
                echo "Error: --default-encoding requires a value (e.g. windows-1252)" >&2
                exit 1
            fi
            DEFAULT_ENCODING="$1"
            shift
            ;;
        --help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
done

if [[ ${BOOT_ONLY} -eq 1 && ${DEPLOY_ONLY} -eq 1 ]]; then
    echo "Error: --boot-only and --deploy-only are mutually exclusive." >&2
    exit 1
fi

case "$DB_TYPE" in
    derby|mysql|postgres|mssql) ;;
    *)
        echo "Error: unrecognized --db value '${DB_TYPE}'. Must be derby|mysql|postgres|mssql." >&2
        exit 1
        ;;
esac

# ---------------------------------------------------------------------------
# Derived variables
# ---------------------------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SERVER_SETUP="${REPO_ROOT}/server/setup"
MIRTH_PROPS="${SERVER_SETUP}/conf/mirth.properties"
MIRTH_PROPS_BAK="${MIRTH_PROPS}.smoke-bak"
HARNESS_LOG_DIR="${SCRIPT_DIR}/out"
# 25.1-03 (SC-3, IRT-1541): the live mirth.log path, forwarded to the JUnit driver so
# SftpParamsTest's legacy-negative leg can assert the class-specific JSchAlgoNegoFailException
# signature directly. Verified from a live run (Rule 1 correction — NOT a poll-time failure
# as originally assumed): FileReceiver.onStart() eagerly opens a connection at DEPLOY time,
# so the algorithm-negotiation failure throws synchronously as a channel-START failure
# (StartException) BEFORE the channel ever reaches STARTED and before any message could be
# dispatched — there is no per-message ERROR-status statistics entry to read via
# getErrorCount() for this leg (that REST-level signal used elsewhere in this harness
# assumes a channel that successfully started). The log content is the only class-specific
# evidence available for this leg.
MIRTH_LOG_PATH="${SERVER_SETUP}/logs/mirth.log"
START_EPOCH=$(date +%s)
PASS_COUNT=0
FAIL_COUNT=0
SERVER_PID=""
APPDATA=""

# ---------------------------------------------------------------------------
# Color / status helpers (convention: migration-tests/run-migration-test.sh)
# ---------------------------------------------------------------------------
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'

pass()  { echo -e "${GREEN}PASS${NC}: $1"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail()  { echo -e "${RED}FAIL${NC}: $1"; FAIL_COUNT=$((FAIL_COUNT + 1)); }
fatal() { echo -e "${RED}FATAL${NC}: $1"; FAIL_COUNT=$((FAIL_COUNT + 1)); exit 1; }
info()  { echo -e "${YELLOW}INFO${NC}: $1"; }
hr()    { echo "------------------------------------------------------------"; }

# ---------------------------------------------------------------------------
# Duration reporting — printed on every exit path, and enforces the D-04 <=10-minute-per-run
# ceiling (measured on the harness alone: boot-start -> teardown-complete, excluding the
# one-time `ant mirth-build.xml` distribution build — Pitfall 11, that build is a separate,
# out-of-band prerequisite step never timed here).
# ---------------------------------------------------------------------------
DURATION_LIMIT_SECONDS=600

report_duration() {
    local end_epoch duration
    end_epoch=$(date +%s)
    duration=$((end_epoch - START_EPOCH))
    echo "HARNESS DURATION: ${duration}s (limit ${DURATION_LIMIT_SECONDS}s)"
    if [[ ${duration} -gt ${DURATION_LIMIT_SECONDS} ]]; then
        echo "SMOKE-FAILURE-CLASS: duration"
        fail "Harness duration ${duration}s exceeded the ${DURATION_LIMIT_SECONDS}s D-04 ceiling"
    fi
}

# ---------------------------------------------------------------------------
# Stage: configure_db. D-03 pluggable --db parameter. derby is the Phase 18
# default; postgres is added in 26.8-02 (SC-2, D-05) as a self-managed
# postgres:16-alpine container, modeled on generate_sftp_fixtures()'s
# docker-availability preflight, pinned-tag digest record, and readiness-poll
# shape (:536-603). mysql/mssql remain unsupported (D-03/Phase 24).
# ---------------------------------------------------------------------------
configure_db() {
    case "$DB_TYPE" in
        derby)
            info "Database backend: derby (embedded, fresh per-run appdata)"
            ;;
        postgres)
            if ! docker info > /dev/null 2>&1; then
                fatal "Docker is not available (docker info failed). The --db postgres smoke leg (SC-2) requires a running Docker daemon:
  - macOS: open -a Docker (Docker Desktop) and wait for it to finish starting
  - Linux: sudo systemctl start docker
Re-run smoke-tests/run-smoke-test.sh --db postgres once Docker is available."
            fi

            PG_PORT=$(free_port)
            PG_CONTAINER_NAME="smoke-postgres-$$"

            # Pinned tag (never :latest, T-26.8-02-I); resolve and record the concrete
            # digest at execution time, mirroring generate_sftp_fixtures():569-572.
            docker pull postgres:16-alpine > /dev/null
            local pg_image_digest
            pg_image_digest=$(docker inspect --format '{{index .RepoDigests 0}}' postgres:16-alpine 2>/dev/null || echo "unknown")
            info "Postgres image: postgres:16-alpine (${pg_image_digest})"

            # Fixed throwaway creds (mirthdb/mirthdb) scoped to this ephemeral per-run
            # container: test-only values, never a real credential (T-26.8-02-SC).
            docker run -d \
                --name "${PG_CONTAINER_NAME}" \
                -p "127.0.0.1:${PG_PORT}:5432" \
                -e POSTGRES_DB=mirthdb -e POSTGRES_USER=mirthdb -e POSTGRES_PASSWORD=mirthdb \
                postgres:16-alpine \
                > /dev/null

            local attempts=0
            until docker exec "${PG_CONTAINER_NAME}" pg_isready -U mirthdb -d mirthdb -q; do
                attempts=$((attempts + 1))
                if [[ ${attempts} -ge 30 ]]; then
                    fatal "postgres not ready in 60s"
                fi
                sleep 2
            done

            export PG_PORT PG_CONTAINER_NAME
            pass "Postgres container ready: container=${PG_CONTAINER_NAME} port=${PG_PORT} db=mirthdb"
            ;;
        mysql|mssql)
            fatal "--db ${DB_TYPE} is not yet supported in Phase 18, see D-03/Phase 24"
            ;;
    esac
}

# ---------------------------------------------------------------------------
# Stage: preflight — verify the assembled distribution exists (D-01 prerequisite)
# ---------------------------------------------------------------------------
preflight() {
    hr
    info "Preflight: DB_TYPE=${DB_TYPE}, BOOT_ONLY=${BOOT_ONLY}"

    if [[ ! -f "${SERVER_SETUP}/server-lib/mirth-server.jar" ]]; then
        fatal "server/setup/server-lib/mirth-server.jar not found. Build the distribution first:
  cd server && ant -f mirth-build.xml -Dskip.signing=true -Dskip.build.tests=true"
    fi
    pass "server-lib/mirth-server.jar present"

    if [[ ! -f "${MIRTH_PROPS}" ]]; then
        fatal "server/setup/conf/mirth.properties not found. Build the distribution first:
  cd server && ant -f mirth-build.xml -Dskip.signing=true -Dskip.build.tests=true"
    fi
    pass "server/setup/conf/mirth.properties present"

    if [[ ! -f "${SERVER_SETUP}/mirth-server-launcher.jar" ]]; then
        fatal "server/setup/mirth-server-launcher.jar not found. Build the distribution first:
  cd server && ant -f mirth-build.xml -Dskip.signing=true -Dskip.build.tests=true"
    fi
    pass "mirth-server-launcher.jar present"

    # Existence is not freshness. server/setup is gitignored local state, so every verdict this
    # harness produces is otherwise silently conditional on someone having rebuilt the
    # distribution after the source jars changed — a property no script asserted before this
    # gate. Reconcile the assembled tree against server/lib, client/lib and manager/lib and
    # refuse to run against a stale one.
    #
    # SMOKE_SKIP_DIST_FRESHNESS=1 opts out. The ONLY legitimate caller is
    # break-dependency.sh, whose whole purpose is to run this harness against a distribution it
    # has deliberately broken; it asserts freshness itself BEFORE performing the swap.
    if [[ "${SMOKE_SKIP_DIST_FRESHNESS:-0}" == "1" ]]; then
        info "Distribution-freshness reconciliation SKIPPED (SMOKE_SKIP_DIST_FRESHNESS=1)"
    elif bash "${SCRIPT_DIR}/check-dist-freshness.sh"; then
        pass "assembled distribution reconciles with the source-tree jars"
    else
        fatal "Assembled distribution is STALE (see reconciliation output above). Rebuild first:
  cd server && ant -f mirth-build.xml -Dskip.signing=true -Dskip.build.tests=true"
    fi

    mkdir -p "${HARNESS_LOG_DIR}"

    # Rule 1 fix (plan 18-07): server/setup/logs/mirth.log lives at a FIXED path (log4j2's
    # RollingFile appender, not per-run dir.appdata) and simply keeps appending across every
    # harness invocation — unlike Derby's appdata, it is never fresh per run. The L3 scan
    # (scan_mirth_log) reads this file's ENTIRE current content on every run, so a stale ERROR
    # line from a PAST run (already fixed in code) would still fail today's run, and two
    # consecutive runs could never be judged independently (D-04's "twice consecutively" bar).
    # Archive any leftover log from an interrupted prior run (matching cleanup()'s own
    # archive-before-wipe pattern) then start this run with a clean file.
    local existing_log="${SERVER_SETUP}/logs/mirth.log"
    if [[ -f "${existing_log}" ]]; then
        mkdir -p "${SERVER_SETUP}/logs"
        cp "${existing_log}" "${HARNESS_LOG_DIR}/mirth-preexisting-$(date -u +"%Y%m%dT%H%M%SZ").log" 2>/dev/null || true
        : > "${existing_log}"
    fi
}

# ---------------------------------------------------------------------------
# Stage: detect_pr177_presence — phase 18.5 (NET-10) PR #177 (SMTP CC/BCC)
# presence gate. Inspects the BUILT server-setup distribution assembled by
# preflight() — NOT server/src (RESEARCH OQ-3) — for the two surfaces PR #177
# introduces: a 7-argument bcc-carrying ServerSMTPConnection.send(to, cc, bcc,
# from, subject, body, charset) overload, and a "BCC:" line in
# SmtpDispatcherProperties.toFormattedString(). Uses `javap -p` to read method
# arity (mirroring the shadow-precedence technique from Phase 26 plan 01) and
# `javap -p -c` to read the compiled string-literal constant for the BCC
# line. PR177_PRESENT is set to the literal "true" ONLY when BOTH signals are
# found — never a hardcoded constant (T-18.5-05) — so tests standing on PR
# #177 (D-group JS-API, E3 BCC line) can Assume-skip until it actually lands,
# while F1/B1/B2/A3/F3 (pre-existing code) ignore the verdict and run now.
# ---------------------------------------------------------------------------
PR177_PRESENT="false"

detect_pr177_presence() {
    hr
    info "Detecting PR #177 (SMTP CC/BCC) presence in the built server-setup..."

    local smtp_ext_dir="${SERVER_SETUP}/extensions/smtp"
    local cp="${SERVER_SETUP}/server-lib/mirth-server.jar:${smtp_ext_dir}/smtp-shared.jar:${smtp_ext_dir}/smtp-client.jar:${smtp_ext_dir}/smtp-server.jar"

    local has_bcc_send="false"
    local has_bcc_line="false"

    # Signal 1: a 7-argument send(...) overload (the bcc-carrying send) on
    # ServerSMTPConnection. Today's widest overload is 6-arg (no bcc).
    if javap -p -classpath "${cp}" com.mirth.connect.server.util.ServerSMTPConnection 2>/dev/null \
            | grep -E '^[[:space:]]*public void send\(' \
            | awk -F'[()]' '{n=split($2, a, ","); if (n==7) found=1} END {exit !found}'; then
        has_bcc_send="true"
    fi

    # Signal 2: the "BCC:" string literal compiled into
    # SmtpDispatcherProperties.toFormattedString() — disassemble and grep the
    # ldc instruction's constant-pool comment.
    if javap -p -c -classpath "${cp}" com.mirth.connect.connectors.smtp.SmtpDispatcherProperties 2>/dev/null \
            | grep -q 'String BCC:'; then
        has_bcc_line="true"
    fi

    if [[ "${has_bcc_send}" == "true" && "${has_bcc_line}" == "true" ]]; then
        PR177_PRESENT="true"
    else
        PR177_PRESENT="false"
    fi
    export PR177_PRESENT

    pass "PR #177 presence verdict: PR177_PRESENT=${PR177_PRESENT} (7-arg bcc send=${has_bcc_send}, BCC: line=${has_bcc_line})"
}

# ---------------------------------------------------------------------------
# Stage: allocate_ports — ALL ports up front (Pitfall 8: randomize base per run, avoid
# TOCTOU by allocating everything before launch), drawn from OUTSIDE the kernel's
# ephemeral range and never handed out twice in one run.
#
# This used to bind port 0, read the number and close the socket. Closing releases the
# port, so nothing was reserved: the kernel could return the same number to the next
# bind-0 (two fixtures got one port — HTTP_LARGE == HTTP_ERROR500, and HTTP_BINARY ==
# SFTP_MODERN_PORT, each failing a channel deploy with "Failed to bind to /127.0.0.1:N"),
# and any outgoing connection the server, a container or curl opened before deploy could
# be assigned it too, since bind-0 draws from the same ephemeral range. Now each port is
# a random pick below or above that range, probed free, and recorded in PORT_LEDGER.
# free_port runs in a $(...) subshell, so the ledger has to be a file, not a variable.
# ---------------------------------------------------------------------------
PORT_LEDGER="$(mktemp)"

free_port() {
    python3 - "${PORT_LEDGER}" <<'PYEOF'
import random, socket, subprocess, sys

ledger = sys.argv[1]
with open(ledger) as f:
    taken = {int(line) for line in f if line.strip()}

def ephemeral_range():
    try:
        with open("/proc/sys/net/ipv4/ip_local_port_range") as f:   # Linux
            lo, hi = f.read().split()
            return int(lo), int(hi)
    except OSError:
        pass
    try:                                                             # macOS / BSD
        out = subprocess.run(
            ["sysctl", "-n", "net.inet.ip.portrange.first", "net.inet.ip.portrange.last"],
            capture_output=True, text=True, check=True).stdout.split()
        return int(out[0]), int(out[1])
    except (OSError, subprocess.CalledProcessError, ValueError, IndexError):
        # Unknown platform: the union of the Linux (32768-60999) and IANA/macOS
        # (49152-65535) defaults, so the pick stays clear of either.
        return 32768, 65535

# 10000 keeps clear of the well-known and common service ports (5432, 8080, 8443...).
FLOOR, CEIL = 10000, 65535
eph_lo, eph_hi = ephemeral_range()
pool = [p for p in range(FLOOR, CEIL + 1) if not (eph_lo <= p <= eph_hi)]
if len(pool) < 1000:
    if not taken:  # once per run, not once per port
        print(f"free_port: WARNING ephemeral range {eph_lo}-{eph_hi} leaves {len(pool)} ports "
              f"outside it; allocating from {FLOOR}-{CEIL}, so a port can still collide with "
              f"an outgoing connection", file=sys.stderr)
    pool = list(range(FLOOR, CEIL + 1))

def is_free(port):
    # Wildcard and loopback both, without SO_REUSEADDR: a wildcard bind fails if anything
    # holds the port on any address, and the loopback bind is the one the listeners make.
    for host in ("0.0.0.0", "127.0.0.1"):
        s = socket.socket()
        try:
            s.bind((host, port))
        except OSError:
            return False
        finally:
            s.close()
    return True

rng = random.SystemRandom()
for _ in range(500):
    port = rng.choice(pool)
    if port not in taken and is_free(port):
        with open(ledger, "a") as f:
            f.write(f"{port}\n")
        print(port)
        sys.exit(0)
print(f"free_port: no free port found outside ephemeral range {eph_lo}-{eph_hi} "
      f"after 500 tries ({len(taken)} already allocated this run)", file=sys.stderr)
sys.exit(1)
PYEOF
}

allocate_ports() {
    hr
    info "Allocating ports (outside the ephemeral range)..."
    HTTP_PORT=$(free_port)
    HTTPS_PORT=$(free_port)
    # Reserved for later plans (channel listeners / endpoint stubs) — allocated now so
    # every stage this script grows into can rely on ALL ports being fixed up front.
    MLLP_PORT=$(free_port)
    HTTP_LISTENER_PORT=$(free_port)
    SMTP_PORT=$(free_port)
    SCP_PORT=$(free_port)
    SOAP_PORT=$(free_port)
    # 18.3-01: DICOM round-trip channel (NET-08) — new Mirth DICOM Listener source port
    # and a dedicated DcmRcv SCP stub port (kept separate from SCP_PORT, Pitfall 7).
    DICOM_LISTENER_PORT=$(free_port)
    DICOM_ROUNDTRIP_SCP_PORT=$(free_port)
    # 22-04 (CVE-09/D-13): compressed-DICOM round-trip channel — own Listener/SCP port
    # pair (Pitfall 7), never shared with the plaintext round-trip ports above.
    DICOM_COMPRESSED_LISTENER_PORT=$(free_port)
    DICOM_COMPRESSED_SCP_PORT=$(free_port)
    # 18.4-03: DICOM TLS round-trip channels (NET-09) — dedicated Listener/SCP ports per
    # cipher (aes/3des), kept separate from the plaintext DICOM ports above (Pitfall 7).
    DICOM_TLS_AES_LISTENER_PORT=$(free_port)
    DICOM_TLS_AES_SCP_PORT=$(free_port)
    DICOM_TLS_3DES_LISTENER_PORT=$(free_port)
    DICOM_TLS_3DES_SCP_PORT=$(free_port)
    # 18.1-02: HTTP connector parameter-coverage fixtures (NET-06).
    HTTP_RESPONSE_PORT=$(free_port)
    HTTP_XMLBODY_PORT=$(free_port)
    HTTP_BINARY_PORT=$(free_port)
    # 18.1-03: HTTP source-auth (Basic/Digest) fixtures (D-07/NET-06).
    HTTP_AUTH_BASIC_PORT=$(free_port)
    HTTP_AUTH_DIGEST_PORT=$(free_port)
    # 18.1-04: recording HTTP stub target port for the sender-params/sender-timeout
    # fixtures (D-02/D-06/D-09/NET-06). Allocated script-side (envsubst needs it at
    # fixture-import time); bound driver-side by RecordingHttpStub in plan 18.1-05.
    HTTP_STUB_PORT=$(free_port)
    # 18.2: Jetty regression fixtures (NET-07).
    HTTP_CTXPATH_PORT=$(free_port)
    HTTP_LARGE_PORT=$(free_port)
    HTTP_ERROR500_PORT=$(free_port)
    # 22-05 (CVE-06/D-07): embedded WebDavServerStub ports — plaintext (webdav://) and TLS
    # (webdavs://), kept separate (Pitfall 7) since both listeners run concurrently in the
    # same JUnit-embedded stub instance.
    WEBDAV_PORT=$(free_port)
    WEBDAV_TLS_PORT=$(free_port)
    # 18.5 (NET-10): SMTP CC/BCC coverage — a dedicated stub/port pair for the new
    # SmtpCcBccRoundTripTest class (Pitfall 3: never share SMTP_PORT, avoids
    # cross-channel message bleed) and a second dedicated port reserved for the
    # PR-#177-gated JS-Writer SMTP fixtures (D1/D2/D3, plan 18.5-03+).
    SMTP_CCBCC_PORT=$(free_port)
    SMTP_JS_PORT=$(free_port)
    # 26.15-02 (IRT-2428): Web Service Listener smoke fixture (ws-listener-test.xml, channel
    # 00000040), proves the WebServiceReceiver classloader fix end-to-end on the JDK 21/25 legs.
    WS_LISTENER_PORT=$(free_port)
    # SOAP_URL is derived, not a raw port — the Web Service Sender fixture (soap-test.xml)
    # substitutes ${SOAP_URL} directly (D-07: Endpoint.publish stub target).
    SOAP_URL="http://127.0.0.1:${SOAP_PORT}/smoketest"
    export HTTP_PORT HTTPS_PORT MLLP_PORT HTTP_LISTENER_PORT SMTP_PORT SCP_PORT SOAP_PORT SOAP_URL \
        HTTP_RESPONSE_PORT HTTP_XMLBODY_PORT HTTP_BINARY_PORT HTTP_AUTH_BASIC_PORT HTTP_AUTH_DIGEST_PORT \
        HTTP_STUB_PORT HTTP_CTXPATH_PORT HTTP_LARGE_PORT HTTP_ERROR500_PORT \
        DICOM_LISTENER_PORT DICOM_ROUNDTRIP_SCP_PORT DICOM_COMPRESSED_LISTENER_PORT DICOM_COMPRESSED_SCP_PORT \
        DICOM_TLS_AES_LISTENER_PORT DICOM_TLS_AES_SCP_PORT DICOM_TLS_3DES_LISTENER_PORT DICOM_TLS_3DES_SCP_PORT \
        WEBDAV_PORT WEBDAV_TLS_PORT SMTP_CCBCC_PORT SMTP_JS_PORT WS_LISTENER_PORT
    pass "Ports allocated: HTTP=${HTTP_PORT} HTTPS=${HTTPS_PORT} MLLP=${MLLP_PORT} HTTP_LISTENER=${HTTP_LISTENER_PORT} SMTP=${SMTP_PORT} SCP=${SCP_PORT} SOAP=${SOAP_PORT} (SOAP_URL=${SOAP_URL}) HTTP_RESPONSE=${HTTP_RESPONSE_PORT} HTTP_XMLBODY=${HTTP_XMLBODY_PORT} HTTP_BINARY=${HTTP_BINARY_PORT} HTTP_AUTH_BASIC=${HTTP_AUTH_BASIC_PORT} HTTP_AUTH_DIGEST=${HTTP_AUTH_DIGEST_PORT} HTTP_STUB=${HTTP_STUB_PORT} HTTP_CTXPATH=${HTTP_CTXPATH_PORT} HTTP_LARGE=${HTTP_LARGE_PORT} HTTP_ERROR500=${HTTP_ERROR500_PORT} DICOM_LISTENER=${DICOM_LISTENER_PORT} DICOM_ROUNDTRIP_SCP=${DICOM_ROUNDTRIP_SCP_PORT} DICOM_COMPRESSED_LISTENER=${DICOM_COMPRESSED_LISTENER_PORT} DICOM_COMPRESSED_SCP=${DICOM_COMPRESSED_SCP_PORT} DICOM_TLS_AES_LISTENER=${DICOM_TLS_AES_LISTENER_PORT} DICOM_TLS_AES_SCP=${DICOM_TLS_AES_SCP_PORT} DICOM_TLS_3DES_LISTENER=${DICOM_TLS_3DES_LISTENER_PORT} DICOM_TLS_3DES_SCP=${DICOM_TLS_3DES_SCP_PORT} WEBDAV=${WEBDAV_PORT} WEBDAV_TLS=${WEBDAV_TLS_PORT} SMTP_CCBCC=${SMTP_CCBCC_PORT} SMTP_JS=${SMTP_JS_PORT} WS_LISTENER=${WS_LISTENER_PORT}"
}

# ---------------------------------------------------------------------------
# Stage: allocate_work_dirs — per-run channel I/O work tree (IN_DIR/OUT_DIR/
# SQLITE_PATH), created under a fresh mktemp -d so two consecutive runs never
# collide and teardown can safely rm -rf it (Pitfall: never touch smoke-tests/
# committed fixtures — this is scratch space only).
# ---------------------------------------------------------------------------
CHANNEL_WORK_DIR=""

allocate_work_dirs() {
    hr
    info "Allocating channel import/deploy work directory..."
    CHANNEL_WORK_DIR="$(mktemp -d)"
    IN_DIR="${CHANNEL_WORK_DIR}/in"
    OUT_DIR="${CHANNEL_WORK_DIR}/out"
    SQLITE_PATH="${CHANNEL_WORK_DIR}/smoke-test.db"

    # Per-channel subdirectories the fixtures' placeholders resolve into.
    mkdir -p "${IN_DIR}/file" \
             "${OUT_DIR}/http" "${OUT_DIR}/mllp" "${OUT_DIR}/file" "${OUT_DIR}/vm" \
             "${OUT_DIR}/js" "${OUT_DIR}/doc" \
             "${OUT_DIR}/http-response" "${OUT_DIR}/http-xmlbody" "${OUT_DIR}/http-binary" \
             "${OUT_DIR}/http-auth-basic" "${OUT_DIR}/http-auth-digest" \
             "${OUT_DIR}/http-ctxpath" \
             "${OUT_DIR}/ws"

    # 18.2: pre-create the IRT-828 FILE static resource (NET-07). The server JVM reads
    # this path directly at deploy/request time — no container/bind-mount in this harness
    # (Pitfall 4). Content is irrelevant; size (102400 bytes) is what plan 18.2-03 asserts.
    STATIC_FILE_PATH="${CHANNEL_WORK_DIR}/static/large-file.bin"
    mkdir -p "$(dirname "${STATIC_FILE_PATH}")"
    head -c 102400 /dev/zero > "${STATIC_FILE_PATH}"
    export STATIC_FILE_PATH

    export IN_DIR OUT_DIR SQLITE_PATH
    pass "Channel work dir allocated: ${CHANNEL_WORK_DIR} (IN_DIR/OUT_DIR/SQLITE_PATH exported, STATIC_FILE_PATH=${STATIC_FILE_PATH})"
}

# ---------------------------------------------------------------------------
# Stage: generate_dicom_tls_keystore — 18.4-03 (NET-09, D-02 corrected): mints ONE
# shared self-signed PKCS12 keystore/truststore per run via keytool (there is no
# pre-existing keytool machinery in this harness to reuse — the server's own
# "keystore per run" is its in-process BC JCEKS admin-HTTPS cert, a different
# mechanism entirely). The same file is used as BOTH keyStore and trustStore on
# every TLS peer (Listener, Sender, SCU driver, SCP stub). Lives under
# CHANNEL_WORK_DIR so the existing cleanup() rm -rf tears it down with everything
# else. PKCS12 requires the store password and key password to match (JDK 9+
# keytool constraint) — never pass a separate key-password flag (Pitfall 5).
# ---------------------------------------------------------------------------
generate_dicom_tls_keystore() {
    hr
    info "Generating shared DICOM TLS PKCS12 keystore/truststore..."
    DICOM_TLS_KEYSTORE="${CHANNEL_WORK_DIR}/dicom-tls-shared.p12"
    DICOM_TLS_KEYSTORE_PW="smoketest-$(date +%s)"

    keytool -genkeypair \
        -alias dicom-tls-smoke \
        -keyalg RSA -keysize 2048 \
        -validity 7 \
        -dname "CN=dicom-tls-smoke,O=BridgeLink Smoke Harness" \
        -keystore "${DICOM_TLS_KEYSTORE}" \
        -storetype PKCS12 \
        -storepass "${DICOM_TLS_KEYSTORE_PW}" \
        > /dev/null 2>&1

    export DICOM_TLS_KEYSTORE DICOM_TLS_KEYSTORE_PW
    pass "Generated shared PKCS12 keystore: ${DICOM_TLS_KEYSTORE}"
}

# ---------------------------------------------------------------------------
# Stage: generate_webdav_tls_keystore — 22-05 (CVE-06/D-07): mints a dedicated
# self-signed PKCS12 keystore for the embedded WebDavServerStub's HTTPS (webdavs://)
# listener, mirroring generate_dicom_tls_keystore()'s keytool invocation exactly
# (own file/password, decoupled from the DICOM TLS keystore — kept separate rather
# than reused, so neither leg's lifecycle depends on the other's).
# ---------------------------------------------------------------------------
generate_webdav_tls_keystore() {
    hr
    info "Generating WebDAV TLS PKCS12 keystore..."
    WEBDAV_TLS_KEYSTORE="${CHANNEL_WORK_DIR}/webdav-tls.p12"
    WEBDAV_TLS_KEYSTORE_PW="smoketest-$(date +%s)"

    keytool -genkeypair \
        -alias webdav-tls-smoke \
        -keyalg RSA -keysize 2048 \
        -validity 7 \
        -dname "CN=127.0.0.1,O=BridgeLink Smoke Harness" \
        -keystore "${WEBDAV_TLS_KEYSTORE}" \
        -storetype PKCS12 \
        -storepass "${WEBDAV_TLS_KEYSTORE_PW}" \
        > /dev/null 2>&1

    export WEBDAV_TLS_KEYSTORE WEBDAV_TLS_KEYSTORE_PW
    pass "Generated WebDAV TLS PKCS12 keystore: ${WEBDAV_TLS_KEYSTORE}"
}

# ---------------------------------------------------------------------------
# Stage: launch_webdav_stub — 22-05 (CVE-06/D-07): starts WebDavServerStub as an
# INDEPENDENT OS process (mirroring the SFTP leg's independent atmoz/sftp Docker
# container), BEFORE the channel import/deploy stage.
#
# Rule 1 fix: unlike DicomScpStub/SoapStub (whose connectors only connect out lazily,
# at send time), FileReceiver.onStart() eagerly opens and validates its connection at
# CHANNEL DEPLOY time. Starting the WebDAV stub from inside the JUnit driver's
# @BeforeClass (this harness's usual embedded-stub pattern) would leave
# file-webdav-test.xml deploying against nothing listening yet, and deploy would FAIL
# before the driver phase ever runs. WebDavServerStub therefore ships a standalone
# main() launched here as a background `java` process; WebDavRoundTripTest (run later,
# in run_driver()) only reads WEBDAV_ROOT_DIR to seed/poll files against the SAME
# already-running server.
#
# Only smoke-tests/build/classes is needed on the classpath — WebDavServerStub itself
# is pure JDK (com.sun.net.httpserver), zero new jars (matches the D-07 "no silent
# no-op gate" principle without dragging in Milton's heavy transitive graph, see
# WebDavServerStub's class javadoc). Compiles the smoke-tests driver early (idempotent
# — run_driver()'s later `ant test-run` recompiles the same sources) so build/classes
# exists at this point in the sequence.
# ---------------------------------------------------------------------------
WEBDAV_STUB_PID=""
WEBDAV_ROOT_DIR=""

launch_webdav_stub() {
    hr
    info "Compiling smoke-tests driver (needed early for the standalone WebDavServerStub launcher)..."
    if ! ant -f "${SCRIPT_DIR}/build.xml" compile -Dsmoke.setup.dir="${SERVER_SETUP}" > /dev/null; then
        fatal "smoke-tests driver compile failed (needed for WebDavServerStub launch) — see output above"
    fi
    pass "smoke-tests driver compiled"

    info "Launching WebDavServerStub (embedded WebDAV server, D-07 hard gate)..."
    WEBDAV_ROOT_DIR="${CHANNEL_WORK_DIR}/webdav-root"
    mkdir -p "${WEBDAV_ROOT_DIR}/upload"

    java -cp "${SCRIPT_DIR}/build/classes" com.mirth.connect.smoketest.stubs.WebDavServerStub \
        "${WEBDAV_PORT}" "${WEBDAV_TLS_PORT}" "${WEBDAV_ROOT_DIR}" "webdavuser" "webdavpass" \
        "${WEBDAV_TLS_KEYSTORE}" "${WEBDAV_TLS_KEYSTORE_PW}" \
        > "${HARNESS_LOG_DIR}/webdav-stub-stdout.log" 2>&1 &
    WEBDAV_STUB_PID=$!

    # Poll for TCP-listening (no fixed sleep, Pitfall 7) — mirrors the DICOM listener-port
    # liveness probe further below.
    local deadline=$((SECONDS + 20))
    while [[ ${SECONDS} -lt ${deadline} ]]; do
        if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(1)
try:
    s.connect(('127.0.0.1', ${WEBDAV_PORT}))
    sys.exit(0)
except OSError:
    sys.exit(1)
"; then
            pass "WebDavServerStub listening on 127.0.0.1:${WEBDAV_PORT} (PID=${WEBDAV_STUB_PID}, root=${WEBDAV_ROOT_DIR})"
            return 0
        fi
        sleep 0.5
    done

    fail "WebDavServerStub did not start listening on 127.0.0.1:${WEBDAV_PORT} within 20s"
    cat "${HARNESS_LOG_DIR}/webdav-stub-stdout.log" 2>/dev/null || true
    return 1
}

# ---------------------------------------------------------------------------
# Stage: generate_sftp_fixtures — 25.1-02 (SC-2, IRT-1541): mints a pinned modern
# OpenSSH (atmoz/sftp) container plus a throwaway ed25519 client keypair and a
# runtime-captured known_hosts fixture, so the File connector's jsch 2.28.5 SFTP
# transport can be exercised end-to-end for password auth, key auth, and
# known-hosts host-key verification (D-06). Modeled on generate_dicom_tls_keystore()
# above: all generated file material lives under CHANNEL_WORK_DIR so the existing
# cleanup() rm -rf tears it down; the container itself needs its own explicit
# `docker rm -f` in cleanup() (a container is not a filesystem path).
# ---------------------------------------------------------------------------
SFTP_CONTAINER_NAME=""
SFTP_IMAGE_TAG="atmoz/sftp:alpine"

# 26.8-02 (SC-2, D-05): the postgres container name, initialized empty at top level so
# cleanup()'s guard below is safe under `set -u` when postgres was never selected
# (DB_TYPE=derby is the default and does not call this arm of configure_db()).
PG_CONTAINER_NAME=""

generate_sftp_fixtures() {
    hr
    info "Generating modern SFTP fixtures (container + keypair + known_hosts)..."

    # Docker-availability preflight (RESEARCH Environment Availability / T-25.1-02c):
    # fail fast with an actionable message instead of a cryptic mid-run failure.
    if ! docker info > /dev/null 2>&1; then
        fatal "Docker is not available (docker info failed). The modern-SFTP smoke leg (SC-2) requires a running Docker daemon:
  - macOS: open -a Docker (Docker Desktop) and wait for it to finish starting
  - Linux: sudo systemctl start docker
Re-run smoke-tests/run-smoke-test.sh once Docker is available."
    fi

    SFTP_MODERN_PORT=$(free_port)

    local sftp_work_dir="${CHANNEL_WORK_DIR}/sftp"
    SFTP_UPLOAD_DIR="${sftp_work_dir}/upload"
    mkdir -p "${SFTP_UPLOAD_DIR}"
    # atmoz/sftp's create-sftp-user only chown's a dir it creates itself; a bind-mounted
    # dir already exists, so it is skipped and never chowned to the container's "smoke"
    # user. This is a throwaway per-run work dir (CHANNEL_WORK_DIR, never a committed
    # fixture), so world-writable is an acceptable trade to keep both host and container
    # UIDs able to read/write it without pre-computing a matching numeric UID.
    chmod 777 "${SFTP_UPLOAD_DIR}"

    # Throwaway client keypair — never committed (T-25.1-02b), lives under
    # CHANNEL_WORK_DIR and is torn down by cleanup()'s existing rm -rf.
    SFTP_KEY_PATH="${sftp_work_dir}/id_ed25519"
    ssh-keygen -t ed25519 -N '' -f "${SFTP_KEY_PATH}" -C "smoke-harness" > /dev/null

    # Pinned tag (never :latest, T-25.1-SC) — resolve and record the concrete digest at
    # execution time (rather than hardcoding one), so the pin is visible in run output
    # without needing to bump the script every time the upstream image is rebuilt.
    docker pull "${SFTP_IMAGE_TAG}" > /dev/null
    local sftp_image_digest
    sftp_image_digest=$(docker inspect --format '{{index .RepoDigests 0}}' "${SFTP_IMAGE_TAG}" 2>/dev/null || echo "unknown")
    info "Modern SFTP image: ${SFTP_IMAGE_TAG} (${sftp_image_digest})"

    SFTP_CONTAINER_NAME="smoke-sftp-modern-$$"
    docker run -d \
        --name "${SFTP_CONTAINER_NAME}" \
        -p "127.0.0.1:${SFTP_MODERN_PORT}:22" \
        -v "${SFTP_UPLOAD_DIR}:/home/smoke/upload" \
        -v "${SFTP_KEY_PATH}.pub:/home/smoke/.ssh/keys/id_ed25519.pub:ro" \
        "${SFTP_IMAGE_TAG}" \
        smoke:smokepass:::upload \
        > /dev/null

    # Capture the container's host key into a runtime known_hosts fixture once sshd is
    # accepting connections — ssh-keyscan itself doubles as the readiness probe here
    # (retried on a poll loop, Pitfall 7: no fixed sleep before the first attempt).
    SFTP_KNOWN_HOSTS_PATH="${sftp_work_dir}/known_hosts"
    local attempts=0
    while [[ ${attempts} -lt 30 ]]; do
        if ssh-keyscan -p "${SFTP_MODERN_PORT}" -T 3 127.0.0.1 > "${SFTP_KNOWN_HOSTS_PATH}" 2>/dev/null \
                && [[ -s "${SFTP_KNOWN_HOSTS_PATH}" ]]; then
            break
        fi
        sleep 2
        attempts=$((attempts + 1))
    done
    if [[ ! -s "${SFTP_KNOWN_HOSTS_PATH}" ]]; then
        fatal "Modern SFTP container did not accept connections within 60s (ssh-keyscan never produced a host key)"
    fi

    export SFTP_MODERN_PORT SFTP_KEY_PATH SFTP_KNOWN_HOSTS_PATH SFTP_UPLOAD_DIR
    pass "Modern SFTP fixtures ready: container=${SFTP_CONTAINER_NAME} port=${SFTP_MODERN_PORT} keyPath=${SFTP_KEY_PATH} knownHosts=${SFTP_KNOWN_HOSTS_PATH} uploadDir=${SFTP_UPLOAD_DIR}"
}

# ---------------------------------------------------------------------------
# Stage: check_sftp_legacy_fixture — 25.1-03 (SC-3, IRT-1541): conditional legacy-algorithm
# leg, gated on SFTP_LEGACY_PORT being pre-exported by an EXTERNAL driver
# (regression-scripts/test-irt1541-jsch-sftp-upgrade.sh) BEFORE this script is invoked. This
# harness does NOT boot the legacy server itself — that lives in the driver's own
# docker-compose.test-irt1541.yml, since the legacy server is deliberately weak (algorithm
# negotiation should FAIL against it by default) and standing it up unconditionally inside
# every ordinary harness run would be a needless Docker/CI cost for a leg only the
# break-then-fix driver ever exercises. Unset (the normal case) => the two legacy channel
# fixtures are never added to CHANNEL_FILES/CHANNEL_IDS below, and SftpParamsTest's two
# legacy @Test methods self-skip via Assume.assumeTrue — a plain run-smoke-test.sh is
# completely unaffected.
# ---------------------------------------------------------------------------
SFTP_LEGACY_LEG_ACTIVE=0
check_sftp_legacy_fixture() {
    hr
    if [[ -n "${SFTP_LEGACY_PORT:-}" ]]; then
        SFTP_LEGACY_LEG_ACTIVE=1
        info "SFTP_LEGACY_PORT=${SFTP_LEGACY_PORT} detected (external driver) — legacy-algorithm fixtures ACTIVE"
    else
        info "SFTP_LEGACY_PORT not set — legacy-algorithm fixtures SKIPPED (only exercised via regression-scripts/test-irt1541-jsch-sftp-upgrade.sh)"
    fi
}

# ---------------------------------------------------------------------------
# Stage: check_mssql_fixture — CVE-04 (SC-3, phase 25-cve-mssql-jdbc-upgrade, plan 25-01):
# conditional encrypted-SQL-Server leg, gated on MSSQL_PORT being pre-exported by an EXTERNAL
# driver (regression-scripts/test-cve04-mssql-jdbc-upgrade.sh) BEFORE this script is invoked —
# mirrors check_sftp_legacy_fixture()'s convention exactly. This harness does NOT boot the SQL
# Server container itself — that lives in the driver's own docker-compose.test-cve04.yml. Unset
# (the normal case) => the encrypted JDBC fixture is never added to CHANNEL_FILES/CHANNEL_IDS
# below, and MssqlJdbcParamsTest's encryptedReadWrite @Test self-skips via Assume.assumeTrue — a
# plain run-smoke-test.sh invocation is completely unaffected.
# ---------------------------------------------------------------------------
MSSQL_LEG_ACTIVE=0
check_mssql_fixture() {
    hr
    if [[ -n "${MSSQL_PORT:-}" ]]; then
        MSSQL_LEG_ACTIVE=1
        info "MSSQL_PORT=${MSSQL_PORT} detected (external driver) — encrypted mssql-jdbc fixture ACTIVE"
    else
        info "MSSQL_PORT not set — encrypted mssql-jdbc fixture SKIPPED (only exercised via regression-scripts/test-cve04-mssql-jdbc-upgrade.sh)"
    fi
}

# ---------------------------------------------------------------------------
# Stage: patch_properties — sed -i.smoke-bak in place; restored in cleanup (Pitfall 3)
# T-18-01: shipped default http.host/https.host = 0.0.0.0 — a CI runner must not
# expose the admin API on all interfaces, so bind 127.0.0.1 only.
# ---------------------------------------------------------------------------
patch_properties() {
    hr
    info "Patching server/setup/conf/mirth.properties (backup: *.smoke-bak)..."

    APPDATA="$(mktemp -d)/appdata-$$"

    local sed_args=(
        -e "s|^http.port *=.*|http.port = ${HTTP_PORT}|"
        -e "s|^https.port *=.*|https.port = ${HTTPS_PORT}|"
        -e "s|^dir.appdata *=.*|dir.appdata = ${APPDATA}|"
        -e "s|^http.host *=.*|http.host = 127.0.0.1|"
        -e "s|^https.host *=.*|https.host = 127.0.0.1|"
    )

    # 26.8-02 (SC-2, D-05, D-06): postgres DB keys, guarded on DB_TYPE so derby runs
    # stay byte-identical to today. mirth.properties (not an env var) is the
    # load-bearing backend selector; database.driver is left commented out/inferred
    # (O-1: confirmed at first boot that `database = postgres` alone resolves
    # org.postgresql.Driver with no no-suitable-driver/ClassNotFound error, so no
    # extra sed clause is needed). D-06: no DDL seeded here; DatabaseTaskController
    # auto-creates the schema against the empty mirthdb database on first boot.
    if [[ "${DB_TYPE}" == "postgres" ]]; then
        sed_args+=(
            -e "s|^database *=.*|database = postgres|"
            -e "s|^database.url *=.*|database.url = jdbc:postgresql://127.0.0.1:${PG_PORT}/mirthdb|"
            -e "s|^database.username *=.*|database.username = mirthdb|"
            -e "s|^database.password *=.*|database.password = mirthdb|"
        )
        # Diagnostic marker only (A3): mirth.properties' database key above is what
        # actually selects the backend.
        export MP_DATABASE=postgres

        # 26.8-03 (D-08 Tier 2 falsifiability): SMOKE_PG_BREAK is a dormant knob, additive
        # and gated on both DB_TYPE=postgres and a non-empty value. When set, it overrides
        # the correct database.password clause above with a deliberately wrong one, so the
        # booted dist authenticates against the healthy container with bad credentials and
        # fails with a deterministic SCRAM/password-authentication-failed signature.
        # Normal runs (knob unset) are unaffected -- this clause is appended AFTER the
        # correct password clause, so sed_args processes them in order and the last
        # matching -e wins.
        if [[ -n "${SMOKE_PG_BREAK:-}" ]]; then
            sed_args+=(
                -e "s|^database.password *=.*|database.password = break-wrong-password|"
            )
            info "SMOKE_PG_BREAK set: database.password will be patched to a deliberately wrong value (D-08 Tier 2 break-proof)"
        fi
    fi

    # IRT-2217 (Phase 26.12 plan 04, criterion 4): only write server.defaultencoding when
    # --default-encoding was supplied -- the flag omitted means the UTF-8-default leg, no
    # write at all, byte-identical to today. The shipped key ships commented out
    # (server/conf/mirth.properties:68, "#server.defaultencoding ="), so both an already-
    # uncommented line and the shipped commented line need their own -e clause; only one
    # ever matches a given line, sed processes both harmlessly.
    if [[ -n "${DEFAULT_ENCODING}" ]]; then
        sed_args+=(
            -e "s|^#server.defaultencoding.*|server.defaultencoding = ${DEFAULT_ENCODING}|"
            -e "s|^server.defaultencoding *=.*|server.defaultencoding = ${DEFAULT_ENCODING}|"
        )
    fi

    sed -i.smoke-bak "${sed_args[@]}" "${MIRTH_PROPS}"

    pass "mirth.properties patched: http.port=${HTTP_PORT} https.port=${HTTPS_PORT} dir.appdata=${APPDATA} http.host=127.0.0.1 https.host=127.0.0.1"
    if [[ "${DB_TYPE}" == "postgres" ]]; then
        pass "mirth.properties DB keys patched: database=postgres database.url=jdbc:postgresql://127.0.0.1:${PG_PORT}/mirthdb database.username=mirthdb"
    fi
    if [[ -n "${DEFAULT_ENCODING}" ]]; then
        pass "mirth.properties server.defaultencoding patched: server.defaultencoding=${DEFAULT_ENCODING}"
    fi
}

# ---------------------------------------------------------------------------
# Stage: launch_server — dev-launcher recipe (server/build.xml:1177-1183) with the
# authoritative 18-flag JVM options from server/docs/mcservice-java9+.vmoptions
# (NOT the build.xml test jvmargs list, which differs — Pitfall 1).
# ---------------------------------------------------------------------------
launch_server() {
    hr
    info "Launching MirthLauncher (cwd=${SERVER_SETUP})..."

    (
        cd "${SERVER_SETUP}"
        exec java \
            -Djava.security.properties="${SCRIPT_DIR}/fixtures/dicom-tls-3des.security" \
            --add-modules=java.sql.rowset \
            --add-exports=java.base/com.sun.crypto.provider=ALL-UNNAMED \
            --add-exports=java.base/sun.security.provider=ALL-UNNAMED \
            --add-opens=java.base/java.lang=ALL-UNNAMED \
            --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
            --add-opens=java.base/java.math=ALL-UNNAMED \
            --add-opens=java.base/java.net=ALL-UNNAMED \
            --add-opens=java.base/java.security=ALL-UNNAMED \
            --add-opens=java.base/java.security.cert=ALL-UNNAMED \
            --add-opens=java.sql/java.sql=ALL-UNNAMED \
            --add-opens=java.base/java.text=ALL-UNNAMED \
            --add-opens=java.base/java.util=ALL-UNNAMED \
            --add-opens=java.base/sun.security.pkcs=ALL-UNNAMED \
            --add-opens=java.base/sun.security.rsa=ALL-UNNAMED \
            --add-opens=java.base/sun.security.x509=ALL-UNNAMED \
            --add-opens=java.desktop/java.awt=ALL-UNNAMED \
            --add-opens=java.desktop/java.awt.color=ALL-UNNAMED \
            --add-opens=java.desktop/java.awt.font=ALL-UNNAMED \
            --add-opens=java.xml/com.sun.org.apache.xalan.internal.xsltc.trax=ALL-UNNAMED \
            -cp mirth-server-launcher.jar com.mirth.connect.server.launcher.MirthLauncher \
            > "${HARNESS_LOG_DIR}/server-stdout.log" 2>&1
    ) &
    SERVER_PID=$!

    pass "Server launched, PID=${SERVER_PID}"
}

# ---------------------------------------------------------------------------
# Stage: health_check — wait_for_bl analog (migration-tests convention), poll with
# timeout <=180s total, no fixed sleeps (Pitfall 7).
# ---------------------------------------------------------------------------
health_check() {
    hr
    local url="https://127.0.0.1:${HTTPS_PORT}/api/server/version"
    local max_attempts=60
    local attempt=0

    info "Waiting for BridgeLink at ${url}..."
    while [[ $attempt -lt $max_attempts ]]; do
        attempt=$((attempt + 1))

        if ! kill -0 "${SERVER_PID}" 2>/dev/null; then
            # IRT-2353: reap the process and record its exit status. A server that logs
            # "aborting startup" and then exits 0 makes a systemd unit with Restart=on-failure
            # record a clean stop and never restart, which is invisible unless something reads
            # the status. rc=0 default plus "|| rc=$?" keeps this safe under set -e.
            local server_rc=0
            wait "${SERVER_PID}" 2>/dev/null || server_rc=$?
            # Uncoloured marker line so break-postgres-driver.sh can grep -qF for it.
            echo "SMOKE-SERVER-EXIT-STATUS: ${server_rc}"
            fail "Server process (PID ${SERVER_PID}) exited before becoming healthy (exit status ${server_rc})"
            if [[ ${server_rc} -eq 0 ]]; then
                fail "Server aborted startup but exited 0 - a service manager with Restart=on-failure would see a clean stop and never restart it (IRT-2353)"
            fi
            dump_log_tail
            return 1
        fi

        if curl -s -k --max-time 5 "${url}" -H "X-Requested-With: OpenAPI" -o /dev/null 2>/dev/null; then
            pass "BridgeLink is healthy (attempt ${attempt}/${max_attempts})"
            return 0
        fi

        sleep 3
    done

    fail "BridgeLink did not become healthy after $((max_attempts * 3))s"
    dump_log_tail
    return 1
}

dump_log_tail() {
    local log_file="${SERVER_SETUP}/logs/mirth.log"
    if [[ -f "${log_file}" ]]; then
        echo "--- mirth.log tail (last 50 lines) ---"
        tail -n 50 "${log_file}" || true
        echo "---------------------------------------"
    else
        info "No mirth.log found at ${log_file}"
    fi
}

# ---------------------------------------------------------------------------
# Stage: import_deploy — channel fixture import/deploy (plan 18-05, D-05/D-06)
#
# All curl calls carry `X-Requested-With: OpenAPI` (CSRF guard, load-bearing —
# requests without it are rejected). Cookie jar is per-run and deleted in
# cleanup(). envsubst uses an EXPLICIT variable allowlist (T-18-10) — never
# bare envsubst, which would expand arbitrary environment content into
# REST-imported XML.
# ---------------------------------------------------------------------------
API=""
COOKIE_JAR=""
CHANNEL_FILES=(http-test tcp-mllp-test file-test jdbc-test vm-test js-test smtp-test soap-test dicom-test doc-writer-test legacy-migration-test legacy-migration-3-4-test http-listener-response-test http-datatype-xml-test http-datatype-binary-recv-test http-listener-auth-basic-test http-listener-auth-digest-test http-sender-params-test http-sender-timeout-test http-datatype-binary-send-test http-listener-contextpath-test http-listener-largeresp-test http-listener-error500-test dicom-roundtrip-test dicom-compressed-roundtrip-test dicom-tls-aes-roundtrip-test dicom-tls-3des-roundtrip-test file-sftp-modern-test file-sftp-keyauth-test file-sftp-knownhosts-test file-webdav-test smtp-legacy-null-test smtp-ccbcc-test smtp-js-ccbcc-test ws-listener-test)
# 25.1-03 (SC-3, IRT-1541): the two legacy-algorithm fixtures are appended ONLY when
# SFTP_LEGACY_PORT is pre-exported by the external break-then-fix driver — an ordinary
# run-smoke-test.sh invocation has no legacy server to dial, so these must stay out of the
# unconditional array (unlike every fixture above) or import_deploy()'s STARTED-state poll
# and wait_for_started() would have no target to reach for them.
#
# 25.1-05 (CR-01/SC-3 falsifiability gap-closure): when the external driver ALSO exports
# SFTP_LEGACY_SIMULATE_HOLE=1 (test-irt1541-jsch-sftp-upgrade.sh --simulate-regression), swap
# in file-sftp-legacy-negative-hole-test — the SAME channel id (00000030) backed by a
# restoring-config fixture that DOES negotiate against the legacy-only server, simulating a
# hole in jsch's hardened defaults. CHANNEL_IDS and every existing 00000030 special-case below
# are unchanged either way — only which XML file backs that channel id changes. Unset/normal
# runs are completely unaffected.
if [[ -n "${SFTP_LEGACY_PORT:-}" ]]; then
    if [[ "${SFTP_LEGACY_SIMULATE_HOLE:-}" == "1" ]]; then
        info "SFTP_LEGACY_SIMULATE_HOLE=1 detected — swapping in file-sftp-legacy-negative-hole-test (fault-injection fixture) for channel 00000030"
        CHANNEL_FILES+=(file-sftp-legacy-negative-hole-test file-sftp-legacy-workaround-test)
    else
        CHANNEL_FILES+=(file-sftp-legacy-negative-test file-sftp-legacy-workaround-test)
    fi
fi
# CVE-04 (SC-3, phase 25-cve-mssql-jdbc-upgrade, plan 25-01): the encrypted mssql-jdbc fixture
# is appended ONLY when MSSQL_PORT is pre-exported by the external break-then-fix driver
# (regression-scripts/test-cve04-mssql-jdbc-upgrade.sh) — an ordinary run-smoke-test.sh
# invocation has no SQL Server to dial, mirroring the SFTP_LEGACY_PORT convention above.
# 25-04 (D-09, SC-3) adds the self-signed negative/workaround break-then-fix pair, gated on the
# SAME MSSQL_PORT. MSSQL_SIMULATE_HOLE=1 (test-cve04-mssql-jdbc-upgrade.sh --simulate-regression)
# swaps in jdbc-mssql-selfsigned-negative-hole-test.xml (same channel id 00000035, restoring
# trustServerCertificate=true URL) in place of the real negative fixture — mirrors
# SFTP_LEGACY_SIMULATE_HOLE's file-sftp-legacy-negative-hole-test convention exactly.
if [[ -n "${MSSQL_PORT:-}" ]]; then
    CHANNEL_FILES+=(jdbc-mssql-encrypted-test)
    if [[ "${MSSQL_SIMULATE_HOLE:-}" == "1" ]]; then
        info "MSSQL_SIMULATE_HOLE=1 detected — swapping in jdbc-mssql-selfsigned-negative-hole-test (fault-injection fixture) for channel 00000035"
        CHANNEL_FILES+=(jdbc-mssql-selfsigned-negative-hole-test jdbc-mssql-selfsigned-workaround-test)
    else
        CHANNEL_FILES+=(jdbc-mssql-selfsigned-negative-test jdbc-mssql-selfsigned-workaround-test)
    fi
fi
CHANNEL_IDS=(
    "00000001-0000-0000-0000-000000000001"
    "00000002-0000-0000-0000-000000000002"
    "00000003-0000-0000-0000-000000000003"
    "00000004-0000-0000-0000-000000000004"
    "00000005-0000-0000-0000-000000000005"
    "00000006-0000-0000-0000-000000000006"
    "00000007-0000-0000-0000-000000000007"
    "00000008-0000-0000-0000-000000000008"
    "00000009-0000-0000-0000-000000000009"
    "00000010-0000-0000-0000-000000000010"
    "00000011-0000-0000-0000-000000000011"
    "00000012-0000-0000-0000-000000000012"
    "00000013-0000-0000-0000-000000000013"
    "00000014-0000-0000-0000-000000000014"
    "00000015-0000-0000-0000-000000000015"
    "00000016-0000-0000-0000-000000000016"
    "00000017-0000-0000-0000-000000000017"
    "00000018-0000-0000-0000-000000000018"
    "00000019-0000-0000-0000-000000000019"
    "00000020-0000-0000-0000-000000000020"
    "00000021-0000-0000-0000-000000000021"
    "00000022-0000-0000-0000-000000000022"
    "00000023-0000-0000-0000-000000000023"
    "00000024-0000-0000-0000-000000000024"
    "00000032-0000-0000-0000-000000000032"
    "00000025-0000-0000-0000-000000000025"
    "00000026-0000-0000-0000-000000000026"
    "00000027-0000-0000-0000-000000000027"
    "00000028-0000-0000-0000-000000000028"
    "00000029-0000-0000-0000-000000000029"
    "00000033-0000-0000-0000-000000000033"
    "00000038-0000-0000-0000-000000000038"
    "00000037-0000-0000-0000-000000000037"
    "00000039-0000-0000-0000-000000000039"
    "00000040-0000-0000-0000-000000000040"
)
if [[ -n "${SFTP_LEGACY_PORT:-}" ]]; then
    CHANNEL_IDS+=(
        "00000030-0000-0000-0000-000000000030"
        "00000031-0000-0000-0000-000000000031"
    )
fi
if [[ -n "${MSSQL_PORT:-}" ]]; then
    CHANNEL_IDS+=(
        "00000034-0000-0000-0000-000000000034"
        "00000035-0000-0000-0000-000000000035"
        "00000036-0000-0000-0000-000000000036"
    )
fi
# Explicit envsubst allowlist — exactly the ${VARNAME} placeholders the committed
# fixtures use. ${DICOMMESSAGE} is a Mirth-internal template variable resolved by
# the server itself and MUST NOT appear here (envsubst would blank it out).
# 18.1-02 adds HTTP_RESPONSE_PORT/HTTP_XMLBODY_PORT/HTTP_BINARY_PORT (NET-06 fixtures).
# 18.1-03 adds HTTP_AUTH_BASIC_PORT/HTTP_AUTH_DIGEST_PORT (D-07 auth fixtures). The
# Digest fixture's literal <opaque>smokeopaque</opaque> value deliberately contains no
# ${...} token, so ${UUID} (the DigestHttpAuthProperties class default) never appears
# in committed fixture XML and never needs (or risks) allowlisting (Pitfall 6).
# 18.1-04 adds HTTP_STUB_PORT (sender-params/sender-timeout fixtures target the
# recording HTTP stub's /auth and /stall contexts, D-02/D-06/D-09/NET-06).
# 18.2 adds HTTP_CTXPATH_PORT/HTTP_LARGE_PORT/HTTP_ERROR500_PORT (Jetty regression
# fixtures 00000021-23, NET-07) and STATIC_FILE_PATH (the IRT-828 FILE static resource
# appended to http-listener-response-test.xml, pre-created by allocate_work_dirs()).
# 18.3-01 adds DICOM_LISTENER_PORT/DICOM_ROUNDTRIP_SCP_PORT (dicom-roundtrip-test.xml,
# NET-08 round-trip fixture — channel 00000024).
# 22-04 (CVE-09/D-13) adds DICOM_COMPRESSED_LISTENER_PORT/DICOM_COMPRESSED_SCP_PORT
# (dicom-compressed-roundtrip-test.xml, compressed-DICOM hard-gate fixture — channel
# 00000032). Own port pair (Pitfall 7), Listener leaves defts/nativeData/bigEndian all
# false so JPEG2000/JPEG-lossless transfer syntaxes negotiate (unlike 00000024's
# nativeData=true Implicit-VR-LE-only Listener).
# 18.4-03 adds DICOM_TLS_KEYSTORE/DICOM_TLS_KEYSTORE_PW (the shared PKCS12 keystore from
# generate_dicom_tls_keystore()) and DICOM_TLS_AES_LISTENER_PORT/DICOM_TLS_AES_SCP_PORT/
# DICOM_TLS_3DES_LISTENER_PORT/DICOM_TLS_3DES_SCP_PORT (dicom-tls-aes-roundtrip-test.xml/
# dicom-tls-3des-roundtrip-test.xml, NET-09 mutual-TLS round-trip fixtures — channels
# 00000025/00000026).
# 25.1-02 adds SFTP_MODERN_PORT/SFTP_KEY_PATH/SFTP_KNOWN_HOSTS_PATH/SFTP_UPLOAD_DIR (the
# modern SFTP fixtures from generate_sftp_fixtures(): pinned atmoz/sftp container port,
# throwaway client key path, runtime-captured known_hosts path, host-side upload dir) for
# file-sftp-modern-test.xml/file-sftp-keyauth-test.xml/file-sftp-knownhosts-test.xml
# (SC-2, channels 00000027/00000028/00000029). Only SFTP_MODERN_PORT/SFTP_KEY_PATH/
# SFTP_KNOWN_HOSTS_PATH currently appear inside those fixtures' XML text — SFTP_UPLOAD_DIR
# is allowlisted for parity/future fixtures but envsubst is a no-op for names absent from
# the source file, so listing it here is harmless.
# 25.1-03 adds SFTP_LEGACY_PORT (SC-3, IRT-1541): the external break-then-fix driver's legacy
# atmoz/sftp server port, referenced by file-sftp-legacy-negative-test.xml/
# file-sftp-legacy-workaround-test.xml (channels 00000030/00000031). Harmless (envsubst no-op)
# in an ordinary run where these two fixtures are never added to CHANNEL_FILES.
# 25.1-05 adds no new placeholder: file-sftp-legacy-negative-hole-test.xml (the
# SFTP_LEGACY_SIMULATE_HOLE fault-injection swap-in) reuses the SAME ${SFTP_LEGACY_PORT}
# placeholder already allowlisted above.
# 25-01 (CVE-04, SC-3) adds MSSQL_HOST/MSSQL_PORT/MSSQL_DB/MSSQL_USER/MSSQL_PASSWORD: the
# external break-then-fix driver's (regression-scripts/test-cve04-mssql-jdbc-upgrade.sh) live
# SQL Server connection details, referenced by jdbc-mssql-encrypted-test.xml (channel 00000034)
# and its deployScript. Harmless (envsubst no-op) in an ordinary run where the fixture is never
# added to CHANNEL_FILES.
# 18.5-01 (NET-10) adds SMTP_CCBCC_PORT/SMTP_JS_PORT: the dedicated ports for the SMTP
# CC/BCC coverage fixtures (smtp-ccbcc-test.xml/smtp-legacy-null-test.xml, plan 18.5-02+)
# and the PR-#177-gated JS-Writer SMTP fixtures (plan 18.5-03+). Harmless (envsubst no-op)
# until those fixtures are added to CHANNEL_FILES.
# 26.15-02 (IRT-2428) adds WS_LISTENER_PORT: the Web Service Listener smoke fixture
# (ws-listener-test.xml, channel 00000040) substitutes it directly into the listener
# source's <port> element.
ENVSUBST_ALLOWLIST='${HTTP_LISTENER_PORT} ${MLLP_PORT} ${SMTP_PORT} ${SCP_PORT} ${SOAP_URL} ${SQLITE_PATH} ${IN_DIR} ${OUT_DIR} ${HTTP_RESPONSE_PORT} ${HTTP_XMLBODY_PORT} ${HTTP_BINARY_PORT} ${HTTP_AUTH_BASIC_PORT} ${HTTP_AUTH_DIGEST_PORT} ${HTTP_STUB_PORT} ${HTTP_CTXPATH_PORT} ${HTTP_LARGE_PORT} ${HTTP_ERROR500_PORT} ${STATIC_FILE_PATH} ${DICOM_LISTENER_PORT} ${DICOM_ROUNDTRIP_SCP_PORT} ${DICOM_COMPRESSED_LISTENER_PORT} ${DICOM_COMPRESSED_SCP_PORT} ${DICOM_TLS_KEYSTORE} ${DICOM_TLS_KEYSTORE_PW} ${DICOM_TLS_AES_LISTENER_PORT} ${DICOM_TLS_AES_SCP_PORT} ${DICOM_TLS_3DES_LISTENER_PORT} ${DICOM_TLS_3DES_SCP_PORT} ${SFTP_MODERN_PORT} ${SFTP_KEY_PATH} ${SFTP_KNOWN_HOSTS_PATH} ${SFTP_UPLOAD_DIR} ${SFTP_LEGACY_PORT} ${WEBDAV_PORT} ${WEBDAV_TLS_PORT} ${MSSQL_HOST} ${MSSQL_PORT} ${MSSQL_DB} ${MSSQL_USER} ${MSSQL_PASSWORD} ${SMTP_CCBCC_PORT} ${SMTP_JS_PORT} ${WS_LISTENER_PORT}'

# IRT-3530: a new install ships password.restrictgracesessions = true, so the default
# admin/admin login may only change its own password and gets HTTP 403 on everything else.
# bl_login changes it to this harness-only test password and logs in with that. It is fixed
# rather than random so a rerun against a kept database still logs in, and it meets the
# shipped policy (8+ characters, upper, lower, digit, special). The JUnit driver gets it as
# -DBL_ADMIN_PASSWORD.
SMOKE_ADMIN_PASSWORD='Smoke1!harness'

# Logs in as admin with the given password into COOKIE_JAR. Returns non-zero on any
# non-200, leaving the response body in the file named by $2.
bl_login_as() {
    local password=$1 body=$2 http_code
    : > "${COOKIE_JAR}"
    http_code=$(curl -s -k -c "${COOKIE_JAR}" \
        -X POST "${API}/users/_login" \
        -H "X-Requested-With: OpenAPI" \
        -H "Content-Type: application/x-www-form-urlencoded" \
        --data-urlencode "username=admin" \
        --data-urlencode "password=${password}" \
        -o "${body}" -w "%{http_code}")
    [[ "${http_code}" == "200" ]]
}

# Changes admin's password to SMOKE_ADMIN_PASSWORD over the session in COOKIE_JAR. Both calls
# are ones a restricted login is allowed to make.
bl_rotate_admin_password() {
    local current admin_id refused http_code
    current=$(curl -s -k -b "${COOKIE_JAR}" "${API}/users/current" \
        -H "X-Requested-With: OpenAPI" -H "Accept: application/json")
    admin_id=$(grep -o '"id" *: *[0-9]*' <<<"${current}" | head -1 | grep -o '[0-9]*$')
    if [[ -z "${admin_id}" ]]; then
        fatal "Could not read the admin user's id from ${API}/users/current: ${current}"
    fi
    # Accepted is 204. A refused password answers 200, listing the rules it broke as <string>
    # entries, so anything but 204 is a failure.
    refused=$(mktemp)
    http_code=$(curl -s -k -b "${COOKIE_JAR}" -X PUT "${API}/users/${admin_id}/password" \
        -H "X-Requested-With: OpenAPI" -H "Accept: application/xml" -H "Content-Type: text/plain" \
        --data-binary "${SMOKE_ADMIN_PASSWORD}" -o "${refused}" -w "%{http_code}")
    if [[ "${http_code}" != "204" ]]; then
        cat "${refused}"; rm -f "${refused}"
        fatal "Changing the admin password answered HTTP ${http_code}, not 204"
    fi
    rm -f "${refused}"
}

bl_login() {
    info "Logging in to ${API}..."
    local body
    body=$(mktemp)
    # admin/admin first: a fresh database, the usual case, then costs no failed attempt
    # against password.retrylimit.
    if bl_login_as admin "${body}"; then
        info "Logged in with the default admin password; changing it (IRT-3530)"
        bl_rotate_admin_password
    fi
    if ! bl_login_as "${SMOKE_ADMIN_PASSWORD}" "${body}"; then
        cat "${body}"; rm -f "${body}"
        fatal "Login failed with both the default and the harness admin password"
    fi
    rm -f "${body}"
    pass "Authenticated to ${API}"
}

get_server_version() {
    BL_VERSION=$(curl -s -k "${API}/server/version" -H "X-Requested-With: OpenAPI" | tr -d '"' | tr -d '\r\n')
    if [[ -z "${BL_VERSION}" ]]; then
        fatal "Could not determine server version from ${API}/server/version"
    fi
    info "Server version: ${BL_VERSION}"
}

# Substitutes placeholders (explicit allowlist) into a per-run work dir, then
# rewrites the channel/connector version="..." attributes to the ACTUAL running
# server version (fixtures are committed at the current dev version; this sed
# pass makes imports version-proof even when the dev version drifts — the exact
# proven-in-production mechanism from test-irt832 lines 476-500).
substitute_fixtures() {
    hr
    info "Substituting channel fixture placeholders into work dir..."
    mkdir -p "${CHANNEL_WORK_DIR}/channels"

    local name src dst
    for name in "${CHANNEL_FILES[@]}"; do
        src="${SCRIPT_DIR}/channels/${name}.xml"
        dst="${CHANNEL_WORK_DIR}/channels/${name}.xml"

        if [[ ! -f "${src}" ]]; then
            fatal "Missing committed fixture: ${src}"
        fi

        # legacy-migration-* fixtures (legacy-migration-test.xml, schema 3.6.0, plan 18-09;
        # legacy-migration-3-4-test.xml, schema 3.4.0 channel root, plan 18-10) are
        # DELIBERATELY excluded from both the envsubst pass (neither uses allowlisted
        # placeholders) and the version-rewrite sed below (NET-05/SC-4). Each fixture's
        # entire value is being a genuinely old-schema export -- rewriting either one's
        # version attributes to the live server version would silently re-open the NET-05
        # break-proof hole, since every OTHER fixture is pinned to the current schema
        # version and never exercises Channel.migrateX()/MigratableConverter/
        # MirthDomReader. The 3-4 variant specifically drives Channel.migrate3_5_0(), the
        # NET-05/SC-4 regression seam. Straight-copy only.
        if [[ "${name}" == legacy-migration-* ]]; then
            cp "${src}" "${dst}"
            continue
        fi

        envsubst "${ENVSUBST_ALLOWLIST}" < "${src}" > "${dst}.tmp"
        sed -e 's/version="[0-9][0-9.]*"/version="'"${BL_VERSION}"'"/g' "${dst}.tmp" > "${dst}"
        rm -f "${dst}.tmp"
    done

    pass "All ${#CHANNEL_FILES[@]} fixtures substituted and version-rewritten (server/version=${BL_VERSION})"
}

import_channels() {
    hr
    info "Importing ${#CHANNEL_FILES[@]} reference channels..."
    local name xmlfile http_code body
    for name in "${CHANNEL_FILES[@]}"; do
        xmlfile="${CHANNEL_WORK_DIR}/channels/${name}.xml"
        body=$(mktemp)
        http_code=$(curl -s -k -b "${COOKIE_JAR}" \
            -X POST "${API}/channels" \
            -H "X-Requested-With: OpenAPI" \
            -H "Content-Type: application/xml" \
            --data-binary "@${xmlfile}" \
            -o "${body}" -w "%{http_code}")
        if [[ "${http_code}" != "200" && "${http_code}" != "201" ]]; then
            echo "SMOKE-FAILURE-CLASS: import"
            cat "${body}"; rm -f "${body}"
            fatal "Import failed for ${name}.xml (HTTP ${http_code})"
        fi
        rm -f "${body}"
        pass "Imported ${name}.xml"
    done
}

# Deploys all channels in one call (D-06: parallel, protects the 10-minute budget).
# Accepts 200 OR 204 — the _deploy endpoint returns 204 No Content on success
# (test-irt832 line 133); asserting 200-only fails healthy deploys.
#
# 25.1-03 (SC-3, IRT-1541): channel 00000030 (file-sftp-legacy-negative-test.xml) is
# DESIGNED to fail its onStart() connection attempt (D-07's falsifiable negative proof —
# FileReceiver.onStart() eagerly opens a connection at deploy time, throwing
# JSchAlgoNegoFailException synchronously, not merely logging a poll-time warning).
# EngineServlet.deployChannels(returnErrors=true) aggregates ALL channels' task results via
# ErrorTaskHandler.isErrored() and throws for the ENTIRE batch request if even ONE channel
# errors — even though every OTHER channel's deploy task still completes normally in the
# same batch (deploy tasks run independently; only the aggregated HTTP response is
# affected). Deploying 00000030 in its OWN separate returnErrors=false call keeps its
# expected failure from being misreported as a harness-wide FATAL.
deploy_channels() {
    hr
    info "Deploying all ${#CHANNEL_IDS[@]} channels..."
    local set_body id http_code body
    local legacy_negative_id=""
    local deploy_ids=()
    for id in "${CHANNEL_IDS[@]}"; do
        if [[ "${id}" == "00000030-0000-0000-0000-000000000030" ]]; then
            legacy_negative_id="${id}"
        else
            deploy_ids+=("${id}")
        fi
    done

    set_body="<set>"
    for id in "${deploy_ids[@]}"; do
        set_body+="<string>${id}</string>"
    done
    set_body+="</set>"

    body=$(mktemp)
    http_code=$(curl -s -k -b "${COOKIE_JAR}" \
        -X POST "${API}/channels/_deploy?returnErrors=true" \
        -H "X-Requested-With: OpenAPI" \
        -H "Content-Type: application/xml" \
        -d "${set_body}" \
        -o "${body}" -w "%{http_code}")
    if [[ "${http_code}" != "200" && "${http_code}" != "204" ]]; then
        echo "SMOKE-FAILURE-CLASS: import"
        cat "${body}"; rm -f "${body}"
        fatal "Deploy request failed (HTTP ${http_code})"
    fi
    rm -f "${body}"
    pass "Deploy request accepted (HTTP ${http_code}) for ${#deploy_ids[@]} channels"

    if [[ -n "${legacy_negative_id}" ]]; then
        info "Deploying legacy-negative fixture (${legacy_negative_id}) separately with returnErrors=false — its connection failure is EXPECTED (D-07)."
        body=$(mktemp)
        http_code=$(curl -s -k -b "${COOKIE_JAR}" \
            -X POST "${API}/channels/_deploy?returnErrors=false" \
            -H "X-Requested-With: OpenAPI" \
            -H "Content-Type: application/xml" \
            -d "<set><string>${legacy_negative_id}</string></set>" \
            -o "${body}" -w "%{http_code}")
        rm -f "${body}"
        if [[ "${http_code}" != "200" && "${http_code}" != "204" ]]; then
            echo "SMOKE-FAILURE-CLASS: import"
            fatal "Legacy-negative fixture deploy REQUEST itself failed unexpectedly (HTTP ${http_code}; expected 200/204 even though the underlying SFTP connection attempt fails)"
        fi
        pass "Legacy-negative fixture deploy request accepted (HTTP ${http_code}) — connection failure expected on start"
    fi
}

# FATAL InvalidChannel detection (divergence from the test-irt832 analog, which only
# warns — Pitfall 2 here is FATAL because this is the exact NET-05 break-proof
# mechanism). A channel that degraded to InvalidChannel on import is present in
# GET /channels but ABSENT from GET /channels/statuses?...&includeUndeployed=true.
# Never grep the channel GET body for "invalidChannel" — ChannelConverter.marshal
# can reconstruct output resembling the original XML, a false negative.
verify_no_invalid_channels() {
    hr
    info "Verifying no channel degraded to InvalidChannel on import..."

    # Deploy registration can lag briefly behind the _deploy response (the endpoint
    # returns as soon as the request is ACCEPTED, not necessarily once every channel's
    # dashboard status entry is registered) — poll a few times before declaring a
    # channel truly absent, so this check doesn't race deploy_channels() and produce
    # a false FATAL. This is a presence check only; wait_for_started() does the real
    # STARTED-state polling afterward.
    local all_statuses id name i attempt
    local attempt=0
    local max_attempts=5

    while [[ ${attempt} -lt ${max_attempts} ]]; do
        all_statuses=$(curl -s -k -b "${COOKIE_JAR}" \
            "${API}/channels/statuses?includeUndeployed=true" \
            -H "X-Requested-With: OpenAPI" -H "Accept: application/xml")

        # Bash builtin substring match (NOT `echo ... | grep -q`) — `all_statuses` can
        # be tens of KB across 10 channels' full dashboard status blocks, and grep -q
        # exits as soon as it finds a match, closing its end of the pipe while echo is
        # still writing. Under `set -o pipefail` that SIGPIPE makes the pipeline report
        # failure even when grep DID match, causing false "absent" verdicts here — the
        # exact bug that produced spurious FATAL InvalidChannel failures during this
        # plan's own verification runs. The builtin `[[ == *pattern* ]]` never forks a
        # pipe, so it cannot exhibit this failure mode.
        local missing=0
        for id in "${CHANNEL_IDS[@]}"; do
            [[ "${all_statuses}" == *"${id}"* ]] || missing=$((missing + 1))
        done

        if [[ ${missing} -eq 0 ]]; then
            break
        fi

        attempt=$((attempt + 1))
        sleep 3
    done

    i=0
    for id in "${CHANNEL_IDS[@]}"; do
        name="${CHANNEL_FILES[$i]}"
        if [[ "${all_statuses}" == *"${id}"* ]]; then
            pass "Channel ${name} (${id}) present in statuses"
        else
            echo "SMOKE-FAILURE-CLASS: import"
            echo "INVALID CHANNEL (import degraded): ${name} (${id})"
            dump_log_tail
            fail "Channel ${name} (${id}) absent from statuses — InvalidChannel degradation"
        fi
        i=$((i + 1))
    done

    if [[ ${FAIL_COUNT} -gt 0 ]]; then
        fatal "One or more channels degraded to InvalidChannel on import (see SMOKE-FAILURE-CLASS: import above)"
    fi
}

# Polls each channel to STARTED, ≤60s per channel, no fixed sleeps (Pitfall 7).
# A STOPPED channel gets one _start attempt (test-irt832's fallback pattern),
# then polling continues.
wait_for_started() {
    hr
    info "Waiting for all channels to reach STARTED..."
    local id name attempts state started_once statfile
    local i=0
    statfile=$(mktemp)
    for id in "${CHANNEL_IDS[@]}"; do
        name="${CHANNEL_FILES[$i]}"
        i=$((i + 1))

        # 25.1-03 (SC-3, IRT-1541): channel 00000030 is DESIGNED to never reach STARTED —
        # its onStart() connection attempt fails by design (D-07 negative proof). Waiting
        # 60s for a state it will never reach would just waste harness budget every run;
        # SftpParamsTest's legacyDefaultFailsAlgoNego @Test is the actual assertion for
        # this channel's behavior, not this generic STARTED-state poll.
        if [[ "${id}" == "00000030-0000-0000-0000-000000000030" && "${SFTP_LEGACY_SIMULATE_HOLE:-}" != "1" ]]; then
            info "  Skipping STARTED-wait for ${name} (${id}) — expected to never start (D-07 negative leg)"
            continue
        fi

        attempts=0
        started_once=0

        while [[ ${attempts} -lt 30 ]]; do
            # curl writes to a file (not a live pipe) before grep/sed read it — avoids
            # the SIGPIPE/pipefail false-negative class fixed in verify_no_invalid_channels
            # above (grep -o here can match multiple <state> tags — channel + source +
            # destination — and a downstream `head -1` closing early would race the
            # writer under `set -o pipefail`).
            curl -s -k -b "${COOKIE_JAR}" \
                "${API}/channels/statuses?channelId=${id}&includeUndeployed=true" \
                -H "X-Requested-With: OpenAPI" -H "Accept: application/xml" \
                -o "${statfile}"
            state=$(grep -o '<state>[A-Z_]*</state>' "${statfile}" | head -1 | sed -e 's/<state>//' -e 's/<\/state>//')

            if [[ "${state}" == "STARTED" ]]; then
                pass "Channel ${name} (${id}) is STARTED"
                break
            fi

            if [[ "${state}" == "STOPPED" && ${started_once} -eq 0 ]]; then
                info "  Channel ${name} is STOPPED — attempting _start..."
                curl -s -k -b "${COOKIE_JAR}" -X POST "${API}/channels/${id}/_start" \
                    -H "X-Requested-With: OpenAPI" -o /dev/null || true
                started_once=1
            fi

            sleep 2
            attempts=$((attempts + 1))
        done

        if [[ "${state}" != "STARTED" ]]; then
            echo "SMOKE-FAILURE-CLASS: import"
            dump_log_tail
            rm -f "${statfile}"
            fatal "Channel ${name} (${id}) did not reach STARTED within 60s (last state: ${state:-unknown})"
        fi
    done
    rm -f "${statfile}"
}

# STARTED does NOT guarantee the listener socket is accepting connections yet
# (test-irt832 wait_for_listener, lines 101-119, exists for exactly this reason).
# 18-07's pump stage depends on this guarantee — pumping before the port binds
# is a flake source. Poll-with-timeout <=60s, no fixed sleeps.
wait_for_listener_ports() {
    hr
    info "Waiting for socket-source listener ports to accept connections..."

    local attempts=0 code
    info "  HTTP Listener (port ${HTTP_LISTENER_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        code=$(curl -s --max-time 3 --connect-timeout 2 -o /dev/null -w "%{http_code}" \
            "http://127.0.0.1:${HTTP_LISTENER_PORT}/" 2>/dev/null || echo "000")
        if [[ "${code}" != "000" ]]; then
            pass "  HTTP Listener port ${HTTP_LISTENER_PORT} responding (HTTP ${code})"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ "${code}" == "000" ]]; then
        fatal "HTTP Listener port ${HTTP_LISTENER_PORT} did not respond within 60s"
    fi

    attempts=0
    info "  TCP/MLLP Listener (port ${MLLP_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(2)
try:
    s.connect(('127.0.0.1', ${MLLP_PORT}))
    s.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
" 2>/dev/null; then
            pass "  TCP/MLLP Listener port ${MLLP_PORT} accepting connections"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ ${attempts} -ge 20 ]]; then
        fatal "TCP/MLLP Listener port ${MLLP_PORT} did not accept connections within 60s"
    fi

    # 18.1-02: probe HTTP_RESPONSE_PORT only (RESEARCH Pitfall 5/11 — this probe runs
    # before clear_statistics() so its ERROR-status parse artifact is wiped; a bare GET
    # against the response-cluster fixture hits the parse-ERROR path which hardcodes a
    # 500 response (HttpReceiver.sendErrorResponse), so accept ANY response code here,
    # never assert 202 on a probe). HTTP_XMLBODY_PORT and HTTP_BINARY_PORT are
    # DELIBERATELY NOT probed: an empty probe message would process successfully on
    # those two channels (XML/RAW datatypes don't reject empty content the way HL7v2
    # does) and WRITE a destination artifact, corrupting the L2 file assertions the
    # driver depends on. Their deploy health is already covered by wait_for_started()'s
    # STARTED-state poll above.
    attempts=0
    info "  HTTP Response Listener (port ${HTTP_RESPONSE_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        code=$(curl -s --max-time 3 --connect-timeout 2 -o /dev/null -w "%{http_code}" \
            "http://127.0.0.1:${HTTP_RESPONSE_PORT}/" 2>/dev/null || echo "000")
        if [[ "${code}" != "000" ]]; then
            pass "  HTTP Response Listener port ${HTTP_RESPONSE_PORT} responding (HTTP ${code})"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ "${code}" == "000" ]]; then
        fatal "HTTP Response Listener port ${HTTP_RESPONSE_PORT} did not respond within 60s"
    fi

    # 18.1-03: probe both auth listener ports. Auth listeners are probe-SAFE
    # (RESEARCH — Pitfall 5 update): the Jetty 12 EE8 ConstraintSecurityHandler
    # rejects an unauthenticated request with 401 BEFORE any message is dispatched to
    # the channel, so a bare unauthenticated probe creates no message and needs no
    # clear_statistics() cleanup. Treat any non-"000" response (typically 401) as "port
    # is up" — never assert a specific status code here.
    attempts=0
    info "  HTTP Auth Basic Listener (port ${HTTP_AUTH_BASIC_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        code=$(curl -s --max-time 3 --connect-timeout 2 -o /dev/null -w "%{http_code}" \
            "http://127.0.0.1:${HTTP_AUTH_BASIC_PORT}/" 2>/dev/null || echo "000")
        if [[ "${code}" != "000" ]]; then
            pass "  HTTP Auth Basic Listener port ${HTTP_AUTH_BASIC_PORT} responding (HTTP ${code})"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ "${code}" == "000" ]]; then
        fatal "HTTP Auth Basic Listener port ${HTTP_AUTH_BASIC_PORT} did not respond within 60s"
    fi

    attempts=0
    info "  HTTP Auth Digest Listener (port ${HTTP_AUTH_DIGEST_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        code=$(curl -s --max-time 3 --connect-timeout 2 -o /dev/null -w "%{http_code}" \
            "http://127.0.0.1:${HTTP_AUTH_DIGEST_PORT}/" 2>/dev/null || echo "000")
        if [[ "${code}" != "000" ]]; then
            pass "  HTTP Auth Digest Listener port ${HTTP_AUTH_DIGEST_PORT} responding (HTTP ${code})"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ "${code}" == "000" ]]; then
        fatal "HTTP Auth Digest Listener port ${HTTP_AUTH_DIGEST_PORT} did not respond within 60s"
    fi

    # 18.2: HTTP_CTXPATH_PORT, HTTP_LARGE_PORT, and HTTP_ERROR500_PORT must NOT be
    # probed with an HTTP request — a bare GET on any of the three Jetty-regression
    # fixtures (00000021/22/23) creates a real message / writes a destination
    # artifact, corrupting the L1/L2 assertions plan 18.2-03's driver depends on.
    # A bare TCP connect-then-close (the MLLP_PORT pattern above) IS side-effect-free
    # for all three: no HTTP request is parsed, so no message is created and no
    # statistics/artifacts are skewed. JettyRegressionTest dials these ports one-shot
    # with no connect-retry, so probe here to close the STARTED-vs-socket-bound race.
    local p
    for p in "${HTTP_CTXPATH_PORT}" "${HTTP_LARGE_PORT}" "${HTTP_ERROR500_PORT}"; do
        attempts=0
        info "  Jetty-regression listener (port ${p})..."
        while [[ ${attempts} -lt 20 ]]; do
            if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(2)
try:
    s.connect(('127.0.0.1', ${p}))
    s.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
" 2>/dev/null; then
                pass "  Jetty-regression listener port ${p} accepting connections"
                break
            fi
            sleep 3
            attempts=$((attempts + 1))
        done
        if [[ ${attempts} -ge 20 ]]; then
            fatal "Jetty-regression listener port ${p} did not accept connections within 60s"
        fi
    done

    # 18.3-01: DICOM Listener readiness probe (NET-08, dicom-roundtrip-test.xml, channel
    # 00000024). Modeled EXACTLY on the MLLP bare-TCP-connect probe above (socket.connect
    # + immediate close, no bytes sent) — NOT the HTTP probe. A bare connect+close never
    # reaches DICOMReceiver/MirthDcmRcv.onCStoreRQ() (that requires a full A-ASSOCIATE-RQ
    # handshake), so it delivers no C-STORE and creates no spurious message.
    attempts=0
    info "  DICOM Listener (port ${DICOM_LISTENER_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(2)
try:
    s.connect(('127.0.0.1', ${DICOM_LISTENER_PORT}))
    s.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
" 2>/dev/null; then
            pass "  DICOM Listener port ${DICOM_LISTENER_PORT} accepting connections"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ ${attempts} -ge 20 ]]; then
        fatal "DICOM Listener port ${DICOM_LISTENER_PORT} did not accept connections within 60s"
    fi

    # 22-04 (CVE-09/D-13): compressed-DICOM Listener readiness probe
    # (dicom-compressed-roundtrip-test.xml, channel 00000032). Same bare-TCP-connect probe
    # as the plaintext round-trip Listener above.
    attempts=0
    info "  DICOM Compressed Listener (port ${DICOM_COMPRESSED_LISTENER_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(2)
try:
    s.connect(('127.0.0.1', ${DICOM_COMPRESSED_LISTENER_PORT}))
    s.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
" 2>/dev/null; then
            pass "  DICOM Compressed Listener port ${DICOM_COMPRESSED_LISTENER_PORT} accepting connections"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ ${attempts} -ge 20 ]]; then
        fatal "DICOM Compressed Listener port ${DICOM_COMPRESSED_LISTENER_PORT} did not accept connections within 60s"
    fi

    # 18.4-03: DICOM TLS Listener readiness probes (NET-09, dicom-tls-aes-roundtrip-test.xml/
    # dicom-tls-3des-roundtrip-test.xml, channels 00000025/00000026). Same bare-TCP-connect
    # pattern as the plaintext DICOM probe above — these ports are TLS-only, so a bare TCP
    # connect+close confirms the listener bound WITHOUT attempting a plaintext DICOM
    # association (that would just fail the TLS handshake, which is fine, but sending any
    # bytes here is unnecessary and the plain connect/close is sufficient and side-effect-free).
    for p in "${DICOM_TLS_AES_LISTENER_PORT}" "${DICOM_TLS_3DES_LISTENER_PORT}"; do
        attempts=0
        info "  DICOM TLS Listener (port ${p})..."
        while [[ ${attempts} -lt 20 ]]; do
            if python3 -c "
import socket, sys
s = socket.socket()
s.settimeout(2)
try:
    s.connect(('127.0.0.1', ${p}))
    s.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
" 2>/dev/null; then
                pass "  DICOM TLS Listener port ${p} accepting connections"
                break
            fi
            sleep 3
            attempts=$((attempts + 1))
        done
        if [[ ${attempts} -ge 20 ]]; then
            fatal "DICOM TLS Listener port ${p} did not accept connections within 60s"
        fi
    done

    # 26.15-02 (IRT-2428): WS Listener (ws-listener-test.xml, channel 00000040), probe the
    # published WSDL endpoint (JAX-WS/SAAJ publishes this on Endpoint.publish, independent of
    # the DefaultAcceptMessage dispatch path), so this readiness check succeeds even when the
    # unfixed receiver would fail a real SOAP POST with the SAAJ meta-factory error. Any
    # non-"000" response code means the listener socket is up; never assert a specific code.
    attempts=0
    info "  WS Listener (port ${WS_LISTENER_PORT})..."
    while [[ ${attempts} -lt 20 ]]; do
        code=$(curl -s --max-time 3 --connect-timeout 2 -o /dev/null -w "%{http_code}" \
            "http://127.0.0.1:${WS_LISTENER_PORT}/services/Mirth?wsdl" 2>/dev/null || echo "000")
        if [[ "${code}" != "000" ]]; then
            pass "  WS Listener port ${WS_LISTENER_PORT} responding (HTTP ${code})"
            break
        fi
        sleep 3
        attempts=$((attempts + 1))
    done
    if [[ "${code}" == "000" ]]; then
        fatal "WS Listener port ${WS_LISTENER_PORT} did not respond within 60s"
    fi
}

# Two fixtures may legitimately SHARE a channel id when they are mutually exclusive alternatives
# for the same slot (25.1-05: file-sftp-legacy-negative-test vs -hole-test both back 00000030, and
# only one is ever placed in CHANNEL_FILES). What is never legitimate is the SELECTED set carrying
# the same id twice: the second import overwrites or is rejected, and the channel that "passed" is
# not the channel the fixture describes. Checking the selected set (not the fixture directory)
# catches the real defect without false-failing on the documented alternatives.
check_duplicate_channel_ids() {
    local dupes
    dupes="$(printf '%s\n' "${CHANNEL_IDS[@]}" | sort | uniq -d)"
    if [[ -n "${dupes}" ]]; then
        fatal "Duplicate channel ID(s) in the registered set — the second import would overwrite the
  first, so neither channel's assertions would mean what they claim:
${dupes}
  Assign the next unused ID: grep -h -o '<id>[0-9a-f-]*</id>' smoke-tests/channels/*.xml | sort -u | tail -1"
    fi
    if [[ ${#CHANNEL_IDS[@]} -ne ${#CHANNEL_FILES[@]} ]]; then
        fatal "CHANNEL_IDS (${#CHANNEL_IDS[@]}) and CHANNEL_FILES (${#CHANNEL_FILES[@]}) differ in
  length — they are index-aligned arrays, so every entry after the mismatch names the wrong channel."
    fi
}

import_deploy() {
    API="https://127.0.0.1:${HTTPS_PORT}/api"
    COOKIE_JAR="$(mktemp)"

    check_duplicate_channel_ids
    bl_login
    get_server_version
    substitute_fixtures
    import_channels
    deploy_channels
    verify_no_invalid_channels
    wait_for_started
    wait_for_listener_ports
    clear_statistics

    pass "Import/deploy stage complete: all ${#CHANNEL_IDS[@]} channels STARTED"
}

# Rule 1 fix (plan 18-07): wait_for_listener_ports() above sends a real plain HTTP GET
# straight at the http-test channel's own listener port (its readiness probe) — Mirth's HTTP
# Receiver treats ANY request landing on that port as a message to process, and an empty GET
# body fails HL7v2 parsing, silently recording one ERROR-status message before the JUnit
# driver ever pumps anything. Clearing statistics for every deployed channel here — right
# after import/deploy finishes, right before the driver's L1 (zero-ERROR) assertions run —
# gives 18-07's per-channel three-level assertions a clean slate that reflects only the
# driver's own pumped messages, not this stage's own infrastructure side effect.
clear_statistics() {
    hr
    info "Clearing channel statistics (removes the wait_for_listener_ports() HTTP readiness-probe artifact before the driver runs)..."
    local http_code body
    body=$(mktemp)
    http_code=$(curl -s -k -b "${COOKIE_JAR}" \
        -X POST "${API}/channels/_clearAllStatistics" \
        -H "X-Requested-With: OpenAPI" \
        -o "${body}" -w "%{http_code}")
    if [[ "${http_code}" != "200" && "${http_code}" != "204" ]]; then
        cat "${body}"; rm -f "${body}"
        fatal "Clearing channel statistics failed (HTTP ${http_code})"
    fi
    rm -f "${body}"
    pass "Channel statistics cleared"
}

# ---------------------------------------------------------------------------
# Stage: driver — JUnit pump/assert driver (plan 18-06/18-07, D-02/D-08).
#
# `ant -f smoke-tests/build.xml test-run` is invoked with every harness port/path as a `-D`
# Ant property; build.xml's test-run target forwards each as a JVM sysproperty to the forked
# JUnit process, which SmokeTestBase reads (NativePumpChannelsTest/StubChannelsTest). The ant
# invocation is guarded by an `if` so `set -e` does not abort the script on a driver failure —
# we need to print the SMOKE-FAILURE-CLASS marker and junit summary before failing loudly.
# ---------------------------------------------------------------------------
run_driver() {
    hr
    info "Running JUnit pump/assert driver (ant -f smoke-tests/build.xml test-run)..."

    local driver_log
    driver_log="$(mktemp)"

    # 25.1-07 (SC-3): SFTP_LEGACY_SIMULATE_SKIP=1 (test-irt1541-jsch-sftp-upgrade.sh
    # --simulate-skip) deliberately drops the forked JUnit process's -DSFTP_LEGACY_PORT value
    # to empty, reproducing a property-forwarding regression. The shell-level
    # ${SFTP_LEGACY_PORT} is left REAL — the container/deploy stages are unaffected — only the
    # forked JVM's view of the property is dropped, so SftpParamsTest.legacyLegActive() returns
    # false inside the fork and both legacy @Test legs self-skip via Assume.assumeTrue. Gated;
    # unset in every normal run.
    local driver_sftp_legacy_port="${SFTP_LEGACY_PORT:-}"
    if [[ "${SFTP_LEGACY_SIMULATE_SKIP:-}" == "1" ]]; then
        info "SFTP_LEGACY_SIMULATE_SKIP=1 detected — forwarding an EMPTY -DSFTP_LEGACY_PORT to the forked JUnit process (forced self-skip self-proof)"
        driver_sftp_legacy_port=""
    fi

    # 25-04 (D-09, SC-3): MSSQL_SIMULATE_SKIP=1 (test-cve04-mssql-jdbc-upgrade.sh
    # --simulate-skip) deliberately drops the forked JUnit process's -DMSSQL_PORT value to
    # empty, reproducing a property-forwarding regression — mirrors SFTP_LEGACY_SIMULATE_SKIP
    # exactly (25.1-07). The shell-level ${MSSQL_PORT} is left REAL — the container/deploy
    # stages are unaffected — only the forked JVM's view of the property is dropped, so
    # MssqlJdbcParamsTest.mssqlLegActive() returns false inside the fork and all three mssql
    # @Test legs self-skip via Assume.assumeTrue. Gated; unset in every normal run.
    local driver_mssql_port="${MSSQL_PORT:-}"
    if [[ "${MSSQL_SIMULATE_SKIP:-}" == "1" ]]; then
        info "MSSQL_SIMULATE_SKIP=1 detected — forwarding an EMPTY -DMSSQL_PORT to the forked JUnit process (forced self-skip self-proof)"
        driver_mssql_port=""
    fi

    if ant -f "${SCRIPT_DIR}/build.xml" test-run \
        -Dsmoke.setup.dir="${SERVER_SETUP}" \
        -DHTTPS_PORT="${HTTPS_PORT}" \
        -DHTTP_LISTENER_PORT="${HTTP_LISTENER_PORT}" \
        -DMLLP_PORT="${MLLP_PORT}" \
        -DSMTP_PORT="${SMTP_PORT}" \
        -DPR177_PRESENT="${PR177_PRESENT}" \
        -DSMTP_CCBCC_PORT="${SMTP_CCBCC_PORT}" \
        -DSMTP_JS_PORT="${SMTP_JS_PORT}" \
        -DSOAP_URL="${SOAP_URL}" \
        -DSCP_PORT="${SCP_PORT}" \
        -DSQLITE_PATH="${SQLITE_PATH}" \
        -DIN_DIR="${IN_DIR}" \
        -DOUT_DIR="${OUT_DIR}" \
        -DHTTP_RESPONSE_PORT="${HTTP_RESPONSE_PORT}" \
        -DHTTP_XMLBODY_PORT="${HTTP_XMLBODY_PORT}" \
        -DHTTP_BINARY_PORT="${HTTP_BINARY_PORT}" \
        -DHTTP_AUTH_BASIC_PORT="${HTTP_AUTH_BASIC_PORT}" \
        -DHTTP_AUTH_DIGEST_PORT="${HTTP_AUTH_DIGEST_PORT}" \
        -DHTTP_STUB_PORT="${HTTP_STUB_PORT}" \
        -DHTTP_CTXPATH_PORT="${HTTP_CTXPATH_PORT}" \
        -DHTTP_LARGE_PORT="${HTTP_LARGE_PORT}" \
        -DHTTP_ERROR500_PORT="${HTTP_ERROR500_PORT}" \
        -DDICOM_LISTENER_PORT="${DICOM_LISTENER_PORT}" \
        -DDICOM_ROUNDTRIP_SCP_PORT="${DICOM_ROUNDTRIP_SCP_PORT}" \
        -DDICOM_COMPRESSED_LISTENER_PORT="${DICOM_COMPRESSED_LISTENER_PORT}" \
        -DDICOM_COMPRESSED_SCP_PORT="${DICOM_COMPRESSED_SCP_PORT}" \
        -DDICOM_TLS_KEYSTORE="${DICOM_TLS_KEYSTORE}" \
        -DDICOM_TLS_KEYSTORE_PW="${DICOM_TLS_KEYSTORE_PW}" \
        -DDICOM_TLS_AES_LISTENER_PORT="${DICOM_TLS_AES_LISTENER_PORT}" \
        -DDICOM_TLS_AES_SCP_PORT="${DICOM_TLS_AES_SCP_PORT}" \
        -DDICOM_TLS_3DES_LISTENER_PORT="${DICOM_TLS_3DES_LISTENER_PORT}" \
        -DDICOM_TLS_3DES_SCP_PORT="${DICOM_TLS_3DES_SCP_PORT}" \
        -DSFTP_MODERN_PORT="${SFTP_MODERN_PORT}" \
        -DSFTP_KEY_PATH="${SFTP_KEY_PATH}" \
        -DSFTP_KNOWN_HOSTS_PATH="${SFTP_KNOWN_HOSTS_PATH}" \
        -DSFTP_UPLOAD_DIR="${SFTP_UPLOAD_DIR}" \
        -DSFTP_LEGACY_PORT="${driver_sftp_legacy_port}" \
        -DSFTP_LEGACY_UPLOAD_DIR="${SFTP_LEGACY_UPLOAD_DIR:-}" \
        -DMIRTH_LOG_PATH="${MIRTH_LOG_PATH}" \
        -DMSSQL_HOST="${MSSQL_HOST:-}" \
        -DMSSQL_PORT="${driver_mssql_port}" \
        -DMSSQL_DB="${MSSQL_DB:-}" \
        -DMSSQL_USER="${MSSQL_USER:-}" \
        -DMSSQL_PASSWORD="${MSSQL_PASSWORD:-}" \
        -DMSSQL_SIMULATE_HOLE="${MSSQL_SIMULATE_HOLE:-}" \
        -DWEBDAV_PORT="${WEBDAV_PORT}" \
        -DWEBDAV_TLS_PORT="${WEBDAV_TLS_PORT}" \
        -DWEBDAV_TLS_KEYSTORE="${WEBDAV_TLS_KEYSTORE}" \
        -DWEBDAV_TLS_KEYSTORE_PW="${WEBDAV_TLS_KEYSTORE_PW}" \
        -DWEBDAV_ROOT_DIR="${WEBDAV_ROOT_DIR}" \
        -DSERVER_DEFAULT_ENCODING="${DEFAULT_ENCODING}" \
        -DWS_LISTENER_PORT="${WS_LISTENER_PORT}" \
        -DBL_ADMIN_PASSWORD="${SMOKE_ADMIN_PASSWORD}" \
        > "${driver_log}" 2>&1; then
        pass "JUnit pump/assert driver passed"
    else
        echo "SMOKE-FAILURE-CLASS: assert"
        info "Driver output (last 150 lines):"
        tail -n 150 "${driver_log}" || true
        if [[ -d "${SCRIPT_DIR}/junit-reports" ]]; then
            info "junit-reports/ summary:"
            grep -h "<testsuite " "${SCRIPT_DIR}/junit-reports"/*.xml 2>/dev/null || true
        fi
        rm -f "${driver_log}"
        fail "JUnit pump/assert driver failed — see junit-reports/ and the output above"
        copy_junit_reports
        return 1
    fi

    rm -f "${driver_log}"
    copy_junit_reports
}

# Copies junit-reports/*.xml alongside mirth.log in smoke-tests/out/ for CI artifact upload
# (18-08). A no-op (with an info line, not a failure) if the driver never produced reports.
copy_junit_reports() {
    if [[ -d "${SCRIPT_DIR}/junit-reports" ]] && compgen -G "${SCRIPT_DIR}/junit-reports/*.xml" > /dev/null; then
        local ts dest
        ts=$(date -u +"%Y%m%dT%H%M%SZ")
        dest="${HARNESS_LOG_DIR}/junit-reports-${ts}"
        mkdir -p "${dest}"
        cp "${SCRIPT_DIR}/junit-reports"/*.xml "${dest}/" 2>/dev/null || true
        info "Copied junit-reports to ${dest}/"
    else
        info "No junit-reports/*.xml found to copy (driver may not have run)"
    fi
}

# ---------------------------------------------------------------------------
# Stage: L3 log scan — mirth.log ERROR-line scan filtered through the allowlist (D-08's third
# assertion level). Comment lines (leading '#') and blank lines in log-allowlist.txt are
# stripped into a temp pattern file before use, so a justification comment can never
# accidentally act as a matching pattern (T-18-16 — grep-gate hygiene).
# ---------------------------------------------------------------------------
scan_mirth_log() {
    hr
    info "L3: scanning mirth.log for ERROR lines not covered by the allowlist..."

    local log_file="${SERVER_SETUP}/logs/mirth.log"
    if [[ ! -f "${log_file}" ]]; then
        info "No mirth.log found at ${log_file} — skipping L3 scan"
        return 0
    fi

    local allowlist_patterns
    allowlist_patterns="$(mktemp)"
    grep -v '^#' "${SCRIPT_DIR}/fixtures/log-allowlist.txt" | grep -v '^[[:space:]]*$' > "${allowlist_patterns}" || true

    local error_lines
    error_lines="$(mktemp)"
    grep -E '^ERROR|ERROR \[' "${log_file}" > "${error_lines}" || true

    local surviving
    if [[ -s "${allowlist_patterns}" ]]; then
        surviving="$(grep -v -f "${allowlist_patterns}" "${error_lines}" || true)"
    else
        surviving="$(cat "${error_lines}")"
    fi

    rm -f "${allowlist_patterns}" "${error_lines}"

    if [[ -n "${surviving}" ]]; then
        echo "SMOKE-FAILURE-CLASS: log"
        echo "--- Unallowlisted ERROR lines in mirth.log ---"
        echo "${surviving}"
        echo "-----------------------------------------------"
        fail "mirth.log contains ERROR lines not covered by fixtures/log-allowlist.txt"
        return 1
    fi

    pass "L3 log scan clean (no unallowlisted ERROR lines in mirth.log)"
}

# ---------------------------------------------------------------------------
# Stage: postgres driver-error signature scan (26.8-02, D-07/D-08): a targeted,
# DB_TYPE=postgres-gated positive scan of mirth.log for postgres driver and
# auth failure literals. "SCRAM" and "Connection to ... refused" are pgjdbc's
# own messages (re-checked present in postgresql-42.7.14.jar, IRT-2832);
# "password authentication failed" is the PostgreSQL server's, and "No suitable
# driver" and the ClassNotFoundException are the JDK's, so none of the five
# depends on the driver version. A clean boot must contain NONE of these; a break-proof run
# (deliberately-absent driver, bad creds, or unreachable DB) is expected to
# match exactly one. Mirrors MssqlJdbcParamsTest.mirthLogContainsCertValidationFailure()'s
# positive line-scan idiom (no new curl-pipe-grep pipeline, Pitfall 3).
# ---------------------------------------------------------------------------
scan_postgres_driver_errors() {
    if [[ "${DB_TYPE}" != "postgres" ]]; then
        return 0
    fi

    hr
    info "Postgres driver-error signature scan (D-07): scanning mirth.log for pgjdbc failure signatures..."

    local log_file="${SERVER_SETUP}/logs/mirth.log"
    if [[ ! -f "${log_file}" ]]; then
        info "No mirth.log found at ${log_file}; skipping postgres signature scan"
        return 0
    fi

    local hits
    hits="$(grep -E 'SCRAM|No suitable driver|ClassNotFoundException: org.postgresql.Driver|Connection to .* refused|password authentication failed' "${log_file}" || true)"

    if [[ -n "${hits}" ]]; then
        echo "SMOKE-FAILURE-CLASS: log"
        echo "--- postgres driver/auth error signature(s) in mirth.log ---"
        echo "${hits}"
        echo "-----------------------------------------------"
        fail "mirth.log contains a postgres JDBC driver/auth error signature (SCRAM/no-suitable-driver/ClassNotFound/connection-refused/password-auth-failed)"
        return 1
    fi

    pass "postgres driver-error signature scan clean (no SCRAM/no-suitable-driver/ClassNotFound/connection-refused/password-auth-failed signature in mirth.log)"
}

# ---------------------------------------------------------------------------
# Stage: teardown / cleanup — trap on EXIT (Pitfall 3: unconditional, always runs)
# ---------------------------------------------------------------------------
cleanup() {
    hr
    info "Tearing down..."

    local log_file="${SERVER_SETUP}/logs/mirth.log"
    if [[ -f "${log_file}" ]]; then
        if [[ ${FAIL_COUNT} -gt 0 ]]; then
            dump_log_tail
        fi
        local ts
        ts=$(date -u +"%Y%m%dT%H%M%SZ")
        cp "${log_file}" "${HARNESS_LOG_DIR}/mirth-${ts}.log" 2>/dev/null || true
        info "Copied mirth.log to ${HARNESS_LOG_DIR}/mirth-${ts}.log"
    fi

    if [[ -n "${SERVER_PID}" ]] && kill -0 "${SERVER_PID}" 2>/dev/null; then
        info "Sending SIGTERM to server PID ${SERVER_PID}..."
        kill -TERM "${SERVER_PID}" 2>/dev/null || true
        local waited=0
        while kill -0 "${SERVER_PID}" 2>/dev/null && [[ ${waited} -lt 30 ]]; do
            sleep 1
            waited=$((waited + 1))
        done
        if kill -0 "${SERVER_PID}" 2>/dev/null; then
            info "Server still running after 30s, sending SIGKILL..."
            kill -KILL "${SERVER_PID}" 2>/dev/null || true
        fi
        wait "${SERVER_PID}" 2>/dev/null || true
        pass "Server process stopped"
    fi

    # 22-05 (CVE-06/D-07): stop the standalone WebDavServerStub process (launch_webdav_stub)
    # BEFORE the CHANNEL_WORK_DIR rm -rf below removes WEBDAV_ROOT_DIR out from under it.
    if [[ -n "${WEBDAV_STUB_PID}" ]] && kill -0 "${WEBDAV_STUB_PID}" 2>/dev/null; then
        info "Sending SIGTERM to WebDavServerStub PID ${WEBDAV_STUB_PID}..."
        kill -TERM "${WEBDAV_STUB_PID}" 2>/dev/null || true
        wait "${WEBDAV_STUB_PID}" 2>/dev/null || true
        pass "WebDavServerStub process stopped"
    fi

    if [[ -n "${APPDATA}" && -d "${APPDATA}" ]]; then
        rm -rf "$(dirname "${APPDATA}")"
        info "Deleted temp appdata directory"
    fi

    if [[ -n "${CHANNEL_WORK_DIR}" && -d "${CHANNEL_WORK_DIR}" ]]; then
        rm -rf "${CHANNEL_WORK_DIR}"
        info "Deleted channel import/deploy work directory"
    fi

    # 25.1-02: unconditional, trap-safe removal of the modern SFTP container (T-25.1-02b/SC-2)
    # — a container is not a filesystem path, so it needs its own explicit teardown call
    # separate from the CHANNEL_WORK_DIR rm -rf above.
    if [[ -n "${SFTP_CONTAINER_NAME}" ]]; then
        docker rm -f "${SFTP_CONTAINER_NAME}" > /dev/null 2>&1 || true
        info "Removed modern SFTP container ${SFTP_CONTAINER_NAME}"
    fi

    # 26.8-02 (SC-2, D-05, T-26.8-02-D): unconditional, trap-safe removal of the
    # postgres container. The trap is registered before configure_db runs, so a
    # container that fails to become ready is still removed on every exit path.
    if [[ -n "${PG_CONTAINER_NAME}" ]]; then
        docker rm -f "${PG_CONTAINER_NAME}" > /dev/null 2>&1 || true
        info "Removed postgres container ${PG_CONTAINER_NAME}"
    fi

    if [[ -n "${COOKIE_JAR}" && -f "${COOKIE_JAR}" ]]; then
        rm -f "${COOKIE_JAR}"
        info "Deleted REST session cookie jar"
    fi

    rm -f "${PORT_LEDGER}"

    if [[ -f "${MIRTH_PROPS_BAK}" ]]; then
        mv "${MIRTH_PROPS_BAK}" "${MIRTH_PROPS}"
        info "Restored mirth.properties from .smoke-bak"
    fi

    report_duration

    if [[ ${FAIL_COUNT} -gt 0 ]]; then
        echo -e "${RED}HARNESS FAILED${NC} (${FAIL_COUNT} failure(s), ${PASS_COUNT} pass(es))"
        exit 1
    else
        echo -e "${GREEN}HARNESS PASSED${NC} (${PASS_COUNT} pass(es))"
    fi
}

trap cleanup EXIT

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
configure_db
preflight
detect_pr177_presence
allocate_ports
allocate_work_dirs
generate_dicom_tls_keystore
generate_webdav_tls_keystore
generate_sftp_fixtures
check_sftp_legacy_fixture
check_mssql_fixture
launch_webdav_stub
patch_properties
launch_server

if ! health_check; then
    # FAIL_COUNT already incremented by health_check(); let cleanup trap handle exit.
    exit 1
fi

if [[ ${BOOT_ONLY} -eq 1 ]]; then
    info "--boot-only: stopping after health check, proceeding to teardown"
    exit 0
fi

import_deploy

if [[ ${DEPLOY_ONLY} -eq 1 ]]; then
    info "--deploy-only: stopping after import/deploy, proceeding to teardown"
    exit 0
fi

# Driver (plan 18-06/18-07, D-02/D-08) + L3 log scan (D-08's third assertion level) — both use
# fail() (record-and-continue), not fatal() (abort-immediately), so a failure in either stage
# still lets the other run and lets teardown/duration-reporting happen before the final
# PASS/FAIL banner (cleanup() below checks FAIL_COUNT).
run_driver || true
scan_mirth_log || true
scan_postgres_driver_errors || true

exit 0
