# Support diagnostics

The Troubleshooting section displays the NordicFTMS version, a selectable support
ID, and a Send diagnostic report button. For an affected user, request an app
update and their support ID (or a photo of this section). No ADB is required.

With detailed logging enabled, reports are collected when the app process starts,
when logging is enabled, and after backend failures. Detailed logging automatically
turns off 30 minutes after it is enabled. The deadline survives process restarts
and in-place updates; restarting the app does not start another 30-minute window.
An enabled setting from an older build without a deadline is turned off on upgrade.
Enable it again when another troubleshooting session is needed.
Manual reports also work with detailed logging
off and do not require a working GlassOS connection or Bluetooth permissions.
Prefer an in-place update, not uninstall/reinstall. A fresh installation defaults
to detailed logging off; after reinstall, check the toggle (Android may restore
preferences from backup). Manual reports remain available either way.

## GlassOS is ready but PowerTread cannot find the treadmill

Check **Bluetooth peripheral** on the console. A usable GlassOS connection
allows NordicFTMS to read the treadmill. The phone can discover it only after
Android starts advertising. On Android 7, the permission row can say granted
even on a console without an LE advertiser.

On 1.1.4, `advertising_start_request_failed` means all GATT services registered
and NordicFTMS failed to submit the advertising request. The warning replaces
the preceding error on screen. With ADB already connected and the treadmill
idle, tap **Restart Bluetooth Peripheral** once, then run the following on
the connected computer.

```sh
adb logcat -d -v time -s NordicFTMS:I BluetoothAdapter:E
```

Read the lines from the latest `[gatt_ready]` through the failure. Share only
that section, omitting any addresses or identifiers. A lone generic warning
in a complete sequence is consistent with Android returning false from
`setName`, which 1.1.4 did not log. A callback failure or timeout is a
different path.

| What appears | What to check |
|---|---|
| `advertiser_unavailable` | With the equipment idle, restart the console once and wait for iFIT to load. A persistent null advertiser with Bluetooth on suggests the Android build or radio cannot advertise. A false multiple-advertisement flag alone is inconclusive. |
| `bluetooth_security_exception`, `get_bluetooth_le_advertiser_error`, or `start_advertising_error` | Record the operation and exception class. Check console Bluetooth access. |
| `advertising_start_failure` | Record the Android code. Code 2 means advertising slots are busy. Code 5 means Android reports the feature is unsupported. |
| **Active** with **Unnamed (FTMS 0x1826)** | The name change failed or the name was omitted for packet size. Scan in the treadmill picker. A scanner may show a cached name or Unknown Device. Confirm the intended treadmill before connecting. |

In builds with **Last Bluetooth startup**, ask for a photo of **Troubleshooting**
after the attempt finishes. The summary shows which services registered, the
advertiser lookup attempt, the name check and the result, up to the last step
reached. It survives subsequent warnings and a successful fallback until a new
attempt or process restart. For example, `rename rejected` followed by
`started without name` shows that Android can advertise even though it refused
the name change. The summary omits the adapter name and address.

The photo works without internet access or detailed logging. When the event
quota is available, a manual report includes the same summary in
`nordicftms_runtime.bluetooth_startup`. With detailed logging enabled,
reproduce the problem and search Sentry Logs for
`Bluetooth peripheral startup failed` or `BLE advertising started` at that time.
Use a screen photo when reporting is unavailable. Avoid clearing app data
or reinstalling to troubleshoot discovery.

## Finding a report

In the Sentry `nordicftms` project, search `support_id:NFT-<displayed value>` using
the complete displayed ID, for example `support_id:NFT-01234567890123456789`.
Remove `is:unresolved` and restrictive level filters when looking for reports.
Reports are informational events grouped as `NordicFTMS diagnostic report`;
ordinary errors also carry `support_id`. `diagnostic_reason` distinguishes
`app_start`, `logging_enabled`, `backend_unavailable`, `alternate_endpoint_selected`,
and `manual` reports.

The report contains three structured contexts:

- `support_diagnostics`: app/Android/device versions, clock and time zone,
  uptime, local name resolution, independent IPv4/IPv6 TCP checks on port 54321,
  and installed versions/enabled/stopped flags plus declared services for the
  five listed iFit packages. Declared services are not a running-process list.
- `glassos_connection`: timestamped outcomes for GetConsole, GetKnownConsoleInfo,
  and ConsoleChanged, plus channel state, endpoint, generation, and last failure.
  It also includes a bounded attempt timeline, eight recent endpoint summaries,
  the current cycle's original failure, local discovery progress, and TLS
  certificate fingerprints/validity dates and observed handshake/chain results.
  This describes actual connection attempts, not a new RPC test. An empty
  context means no attempt has been recorded in this process yet.
- `nordicftms_runtime`: service/backend/Bluetooth states, permissions, retry
  count, settings, console name/type/firmware, and last displayed error.

The package allowlist is `com.ifit.glassos_service`, `com.ifit.mithlond`,
`com.ifit.standalone`, `com.ifit.eru`, and `com.ifit.launcher`. The collector does
not enumerate unrelated installed apps, read iFit account data, or upload
certificates/private keys. It does not start, stop, or change any iFit service.

## Interpreting results

- TCP `refused` means the endpoint rejected the connection at the probe time.
  A successful TCP connection alone does not establish TLS or RPC compatibility.
- A package's `stopped_flag: false` does not prove its service is running.
  Other apps' service process state is explicitly reported as unobservable.
- `not_installed_or_not_visible` and `query_failed` remain distinct from a
  confirmed installed-but-disabled package. Android package visibility is
  declared for the exact allowlist; there is no QUERY_ALL_PACKAGES permission.
- RPC outcomes preserve the underlying transport causes and distinguish empty
  successful replies from failed/unsupported calls.
- `tls_configuration: ready` only means credentials loaded. Chain validation
  `accepted` does not prove a completed handshake, hostname verification, client
  authentication, or a working RPC. `presented_peer_leaf` describes the offered
  certificate, even when rejected; it is not a trusted identity claim.
- `tcp_refused` is a failure before certificate exchange. TLS/certificate failures,
  RPC access denial, unimplemented RPCs, deadlines, and empty console responses
  are distinct evidence. A missing handshake observation is not proof of a
  certificate mismatch. A server rejecting our client certificate may provide
  only a TLS alert, not its reason; we cannot manufacture that missing detail.

## Local endpoint discovery

The normal `localhost:54321` mTLS path always runs first with its existing console
readiness retries. After failure, a previously verified alternate endpoint from
this service instance is revalidated, then other loopback candidates are tried.
Successful normal connections perform no discovery or scan.

Listener discovery reads `/proc/net/tcp` and `tcp6` when permitted, considering
only listeners bound to loopback or wildcard addresses. No raw tables, process
IDs, or LAN addresses are collected. Android 10+ normally blocks these files.
When a table is unavailable or truncated, a resumable TCP connect-and-close scan
checks **only** `127.0.0.1` and `::1`, across ports 1-65535, starting at 54321.
Each pass stops at four seconds or 8192 probes, with a maximum 25 ms connect
timeout and at least 30 seconds between passes. The cursor continues across
backend retries while this service instance lives. A full sweep can take minutes;
`partial`, `cooldown`, `interrupted`, and `sweep_complete` must not be conflated.
Timeout/error counts are recorded, not treated as confirmed closed ports.

Up to 64 candidates are retained, with overflow explicitly reported. Beyond a
remembered endpoint, at most four candidates are validated per connection cycle,
rotating failed candidates with a 60-second cooldown. Candidate RPCs have 1.5-second
deadlines each and one round of console discovery. Deferred candidates are tried
on later cycles. All channels use the bundled CA/client credentials and the same
`localhost` hostname check. Only fresh, usable GlassOS console data makes an
endpoint ready; cached data or a successful TCP connection is insufficient.
No control commands are used during discovery.

This does not disable/stop iFit, claim USB devices, scrape telemetry logs, try
plaintext gRPC, or relax certificate checks. It can recover from a changed local
TCP endpoint, but cannot fix an absent backend, a Unix-socket-only backend, or an
incompatible certificate/API. Those cases need the captured evidence first.

Research informing the scope:
- The [bridge protocol notes](https://github.com/ciarancoffey/nordictrack-ftms-bridge/blob/9be05e2dd3f7294a886968ae7f9e33259af7d399/docs/PROTOCOL.md)
  describe a working Valinor log reader but an unresolved Unix-socket handshake,
  not a verified alternate TCP endpoint.
- [Hyperborea's iFit prerequisites](https://github.com/ball2jh/Hyperborea/blob/b7b10f33c2890f1bbbd5caace6c8a652b4a58961/ecosystem/ifit/src/main/java/com/nettarion/hyperborea/ecosystem/ifit/IfitEcosystemManager.kt)
  depend on disabling competing iFit apps for direct USB access. That path is
  deliberately excluded from NordicFTMS; no code from either backend was copied.
- [Android's /proc/net restrictions](https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem)
  explain why listener-table inspection cannot be the only discovery mechanism.

Before release, test an in-place update on a working console with iFit left
enabled, verify normal FTMS telemetry/control still works, and collect a report
from an affected console. JVM tests cover discovery bounds, address restrictions,
progress/cancellation, certificate validation delegation, and Sentry serialization;
they do not establish compatibility with unknown GlassOS builds.

## Delivery and limits

Collection runs on a dedicated worker. TCP probes have a one-second timeout each
and send no application commands. Automatic reports are limited to one per
reason per ten minutes within a process; manual reports have a thirty-second
cooldown. Only one collection can run at a time. Turning detailed logging off
prevents further automatic collection/submission; it cannot recall reports
already queued. High-frequency NordicFTMS-Trace output remains local logcat.
Sentry structured logs also require an active detailed logging session. Ordinary
warning/error events and crash reporting remain enabled independently of this
setting, so the timeout does not cap all Sentry usage.

## Cutting off older builds

The timeout requires an updated APK; it cannot change settings on older installs.
To stop older builds consuming quota without deleting the project's history,
create a new key under Sentry Project Settings > Client Keys (DSN), use its DSN
as `SENTRY_DSN` for future builds, and disable the old key. Disabling a key also
stops crash/error reports from every build using that key, including updated
builds if they still use the old DSN. Allow up to 30 minutes for deactivation.
Consider a server-side key error rate limit for the replacement key as a further
quota safeguard; it can also drop useful reports when reached.

References: [Sentry's guidance for older releases](https://sentry.zendesk.com/hc/en-us/articles/21850841366043-I-am-receiving-events-from-older-releases),
[disabling a DSN](https://sentry.zendesk.com/hc/en-us/articles/23282860895131-What-happens-if-I-disable-the-DSN-of-a-project),
and [client key error rate limits](https://docs.sentry.io/api/projects/update-a-client-key/).

## Delivery configuration

The UI says **queued for delivery**, not sent: a Sentry event ID does not confirm
server receipt. Sentry handles transport/caching, and delivery requires internet
access. Builds without a configured SENTRY_DSN show reporting unavailable.
The normal release build must retain its Sentry DSN and bundled certificates.

Support IDs are random and stored in Android's no-backup directory independently
of Bluetooth identity. They survive restarts and in-place updates, but not app
data clearing or uninstall. Storage failure produces an explicitly temporary
ID for that process without blocking startup.

References: [Android package visibility](https://developer.android.com/training/package-visibility/declaring)
and [console package observations](https://github.com/ciarancoffey/nordictrack-ftms-bridge/blob/main/docs/ARCHITECTURE.md).

## Read-only Windows ADB collector

For a user who already has authorized ADB access, send
[`collect-glassos-diagnostics.ps1`](../collect-glassos-diagnostics.ps1).
This bypasses Sentry delivery entirely. Leave iFIT enabled and the equipment idle;
NordicFTMS does not need to be open, detailed logging is optional, and no Retry
Backend action is required.

Put the script beside `adb.exe`, open PowerShell in that directory, and run:

```powershell
.\collect-glassos-diagnostics.ps1
```

If the local execution policy blocks the reviewed script, this invocation applies
only to the new PowerShell process, not the machine's saved policy:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\collect-glassos-diagnostics.ps1
```

Do not run as administrator or change managed organization policy. The script
does not connect to a new device automatically. It accepts `-AdbPath`, `-Serial`
(from `adb devices`, required when multiple devices are authorized), and
`-OutputDirectory`. Its default output is a uniquely named UTF-8
`NordicFTMS-diagnostics-*.txt` file on the PC's Desktop. Review it before sending
privately to support; logs, process listings and service dumps can include
identifiers, addresses, and incidental personal information. There is no upload
or automatic redaction.

The collector reads firmware details, relevant package versions/state, Android
and Binder services, process snapshots, TCP listeners and raw TCP/Unix socket
tables. It captures all log tags for matching running processes, including
processes sharing a relevant application UID (but not every process sharing a
system UID). Two process snapshots can catch processes that restart during
collection. It also retains name-matching recent main/system and lifecycle logs
to help identify failures from already-exited processes, plus a bounded crash
buffer without filtering away native/Java stack context.

For a backend investigation, collect while stock iFit is open and has finished
its normal startup, and record whether iFit itself can read/control the equipment
during normal use. Compare with a report from a working console, especially its
Android build, installed iFit package versions, service state, and transport.
Package names and treadmill model year alone do not identify the backend API.
If a startup dependency is suspected, compare captures from the relevant iFit UI
states without starting a workout or changing equipment settings for collection.

Collector v2 supports older Android command variants: process inventory falls
back to plain `ps`, and package inventory retries without `pm`'s `-U` option when
the output cannot be parsed. This matters on Android 5.1.1, where an unsupported
command can appear to succeed through older ADB shell implementations. Portable
`dumpsys` commands use the collector's existing PC-side timeout.

Limits are explicit: up to 32 PIDs, logcat `-t 1500` per PID capture when native
`--pid` filtering is advertised, `-t 8000` for filtered main/system logs,
`-t 3000` for filtered lifecycle events, and `-t 500` for crashes. Without
`--pid`, each snapshot that identifies new PIDs instead reads the latest 8000
global main/system records and retains matching threadtime PIDs and their
continuation lines on the PC. Busy buffers can therefore leave fewer records
for each process. These are bounded snapshots, not complete startup history.
Unknown backend names, PID reuse, shared UIDs and Android access restrictions
can affect coverage/attribution. Normal logs from an already-exited PID are not
fully recovered just because a lifecycle event names it. A process/socket name
is not verification of GlassOS, and this collector performs no TLS/RPC probes.

Each read records its timestamp, exit status, stderr and timeout state. Missing
tools or permission errors are preserved, not reported as absent backends. A
hung command has a bounded timeout that terminates only that PC-side ADB client.
No app start/stop, reboot, root, settings change, log clearing, backend control,
certificate extraction or private-app-file read is performed.
