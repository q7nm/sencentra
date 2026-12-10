# Verification status

This is a development prototype, not a release approval, security certification or compatibility guarantee.

The architecture review started from [e7a85489](https://github.com/q7nm/sencentra/commit/e7a854893d7bbc686142a81ddd6fcf9306c7d8a5) and verified the Java source tree at [2ca5314b](https://github.com/q7nm/sencentra/commit/2ca5314b8dfc85a58f80787d6ee36e38ceb62591) on Linux with Java 25.0.5.1+2 and Maven 3.9.11. The tree contains 285 production and 63 test Java files. Earlier results below identify their own revisions and fixtures.

| Stage | Focused checks |
| --- | --- |
| Message storage | FileOfferCheck, ReplayStorageCheck and ConversationManagementCheck passed. All 73 SQL text blocks in the messaging storage package match the baseline after removing source indentation. |
| File transfer boundary | MessageCopyCheck and FileLiveCheck passed. |
| Peer connections | ConnectionAdmissionCheck, CoreConcurrencyCheck, ShutdownWaitCheck and loopback session recovery passed. |
| Console commands | The manual backup, offline restore and live profile exchange scenarios passed. All 95 command names and aliases retained the same handler arguments. |
| Package structure | ProfileTrafficCheck, PrivacyCheck, StorageMaintenanceCheck, FileShardCheck, PeerExchangeSnapshotCheck and NettyFrameCheck passed. |
| Reachability | Java compiler analysis covered all 348 files with zero unresolved calls. The review included 52 dynamic call sites, packaging entry points and GTK callbacks. SessionRecoveryCheck passed using the production send signature. |

The full Maven `clean verify` lifecycle passed and produced the executable JAR. Eclipse JDT with JSpecify reported zero errors, warnings and informational diagnostics across 348 files. The agreed Eclipse JDT formatter was checked against the Java tree. The packaged console printed its help successfully. The package check reached GTK loading and stopped because the host lacks `libgtk-4.so.1`. The test run used focused suites with CI disabled.

The compiled package graph lost the 33-package strongly connected component that crossed messaging, storage, protocol and networking. The GTK refactor below resolved the remaining nine-package component.

## GTK keyboard regression

Run this opt-in test on a disposable Linux X11 display with a window manager, XTEST, GTK 4, and the US and Russian XKB layouts. With the US group initially active, configure the display and run:

```sh
setxkbmap -layout us,ru -option '' -option grp:alt_shift_toggle
GDK_BACKEND=x11 SENCENTRA_X11_KEYBOARD_TEST=true mvn -Dgroups=native-gui -Dit.test=KeyboardShortcutsIT verify
```

The test uses synthetic input and the real GTK text clipboard. It checks both search shortcuts and clipboard shortcut matching across EN → RU → EN. Physical keyboard, IME, and end-to-end image attachment still require desktop verification.

## GTK dependency refactor

The Java changes at `e3e0932a182d745f8ccc8cc33451236cc9a3c604` were tested against baseline `d65b023`.

- Offline Maven `clean test-compile` passed (285 production and 63 test files). Eclipse JDT with Java 25 and JSpecify reported no diagnostics across all 348 files. The agreed formatter was idempotent on all ten changed files. JDT Organize Imports was checked on the same files, and `git diff --check` passed.
- HistoryLayoutCheck passed 74 layout assertions. MessageTextCheck, NotificationCheck and ShutdownWaitCheck passed. Compiled dependencies show 26 to 21 GTK package edges and no remaining multi-package GTK cycle. See the [dependency map](gtk-dependencies.md).
- On Linux X11/Xvfb with GTK 4.18 and Libadwaita 1.7, the native PackageCheck passed. The desktop test used isolated synthetic profiles. The wide and narrow Settings content matched baseline screenshots, with differences confined to the chat scrollbar behind the dialog. The test exercised dialog opening and closing, the collapsed settings back transition, page navigation, chat history and scrolling, sidebar interaction, dark mode and a Libadwaita high-contrast run. A screen recording shows intermediate frames during the settings transition. Physical-display smoothness, full accessibility coverage and other platforms remain unverified.

## Adaptive GTK layout

The mobile change at `b049bcc349f8cd75d850c43671ce61a9ff09f540` passed the offline Java 25 build, focused checks and Eclipse JDT with JSpecify. The X11/Xvfb smoke run covered compact navigation, draft preservation, viewport changes, settings and photo preview. The [mobile verification table](mobile-gui.md#local-verification) records dimensions, desktop comparison and checks still requiring a target device.

## Verified scope

| Area | Observed result and limits |
| --- | --- |
| Dependency review | An owner-supplied OSV batch response contained no matches for 40 exact resolved Maven runtime coordinates at the earlier dependency audit. It was not independently retrieved from OSV in the container; absence of matches is not proof of security. Native components and build-tool dependencies are not covered. |
| Transport and security | Targeted framing, admission, session lifecycle, cryptographic tampering, malformed input, replay and authenticated delivery tests passed on 708446d1. Tests were finite and do not establish resistance to distributed resource exhaustion. |
| History | On 93e61fe5, targeted search/export/conversation tests and 32 ordered SQL result comparisons passed. In a 100,000-message synthetic WAL fixture, median per-conversation search scanning/decrypting 128 records changed from 698.21 ms to 16.03 ms on separately generated comparable fixtures. Sparse searches may incur extra fallback overhead; these are not GUI timings. |
| Storage and recovery | Targeted file/backup, concurrent storage and SQLite BUSY checks passed on 708446d1. On 93e61fe5, SQLite page-quota FULL rejection and process-kill recovery discarded uncommitted records and retained committed data; integrity checks passed. Page quotas do not simulate actual filesystem ENOSPC, and process kill does not prove power-loss durability. |
| Integrated delivery | Targeted three/four-node loopback delivery, profile exchange, route failover and file recovery passed across 708446d1 and 93e61fe5. A four-node chain with two relays delivered 32 texts and an 8 MiB file with exact byte equality on 93e61fe5. Four forced process stops in a separate mixed file scenario also recovered. |

These observations apply to the stated fixtures and source revisions, not all future builds or network conditions.

## Known behavior and remaining risks

- A receiver restart can invalidate a cached live session at the sender. A reproduced scenario on 708446d1 delivered after about 30–32 seconds. Authenticated SESSION_MISSING now accelerates an outstanding DATA attempt when the receiver has no session. Two relay-only loopback restart tests completed in 2.012 and 2.009 seconds, with one stored message and an acknowledged delivery each. These are local observations, not a network-wide latency guarantee. The 30-second fallback remains; mismatched existing keys do not trigger this notice. Targeted SQLite, signature, replay, recipient isolation and live relay-policy checks passed; the full regression suite was not run.
- File recovery after a receiver restart previously took about 61 seconds in a four-node, relay-only 8 MiB test because the 30-second acknowledgement deadline was followed by path exclusion and search backoff. An authenticated FILE_REJECT with reason UNREACHABLE now allows an early retry; a transiently excluded path can be verified again when no alternative succeeds. The updated loopback test completed in 7.30 seconds after shutdown, and a disposable test variant that deliberately suppressed the notification completed in 33.61 seconds. File byte equality and database integrity checks passed; these are finite local observations, not latency guarantees. The 30-second fallback and policy/capacity/rate enforcement remain.
- One generic `Offline file worker failed: ExecutionException` was recorded near shutdown in the final four-node mixed traffic test. Delivery and file integrity assertions passed; the historical cause remains unconfirmed. A controlled transport failure reproduced the same log in the byte-identical OfflineFileService on an older archived runtime. Offline workers are now signalled to stop before network teardown, with the original termination wait retained. Running failures identify the operation and exception-class chain. The controlled probe passed; a subsequent six-node mixed workload on adc8cdb7 delivered 169 texts and eight 8 MiB files including a receiver restart during an active transfer. All six databases passed integrity checks and no offline-file worker failures were observed in that run; the historical cause remains unconfirmed.
- Static offline HPKE keys do not provide forward secrecy against compromise of the corresponding recipient private key. Rotation, revocation and one-time/prekey-based offline sessions are not implemented. Live key separation and owned array clearing are not proof of full forward secrecy or erasure of every JVM/provider copy.
- Routing, endpoint and timing metadata may remain visible. Sencentra is not an anonymity system and does not provide complete transport encryption or built-in NAT traversal.
- Replay controls, quotas and timeouts reduce specific risks but are not a complete global retention, fairness, anti-rollback or denial-of-service policy. Database metadata and retained control records can grow; quotas do not reserve physical disk space. Logical deletion is not secure physical erasure.

## Outstanding validation before public release

- Build the current executable JAR and verify startup and actual desktop operation; build and install Windows x64 EXE and macOS DMG on real supported systems, including Intel/Apple Silicon where intended. Verify updates, removal, profile retention, installer cache preparation, icons, dialogs, signature/notarization policy, exact bundled native versions and their vendor security updates.
- Exercise real GTK history/search/scroll/jump/sidebar performance and layout, notifications, attachments, settings, backups, close during active work and restart. Native GTK4/Libadwaita were unavailable in the audit container. Headless tests are not UI validation.
- Test real LAN discovery/interface changes and restart, longer mixed workloads, more peers, resource fairness and actual isolated disk exhaustion. Investigate recovery under longer mixed workloads and existing mismatched session keys; repeat mixed-load shutdown with the more specific offline file diagnostics.
- Review exact third-party source/license obligations, production signing, upgrade policy and independently assess protocol/security guarantees. A broader regression run and public release are separate decisions.

## Running focused checks

With Java 25 and Maven 3.9 or newer, run the tests from the project root.

```bash
mvn test
mvn -Dgroups=unit test
mvn -Dgroups=component test
mvn -Dgroups=integration verify
mvn clean verify
```

Surefire discovers unit and component `*Test` classes. Failsafe discovers `*IT` classes during `verify`. Jupiter tags select categories and domains. For a focused run, use `mvn -Dgroups='file-spool | file-live | file-failover' verify`. The JaCoCo report is under `target/site/jacoco/index.html`, with no minimum coverage gate.

The migrated tree has 285 production Java files and 72 test Java files. Of the test files, 50 are `*Test` classes, 15 are `*IT` classes and seven are fixtures or measurement support. The POM pins JUnit Jupiter 6.1.3, Mockito 5.25.0, Surefire/Failsafe 3.6.1 and JaCoCo 0.8.16.

The migration's Linux Java 25 verification ran 135 tests with zero failures, errors or skips: 45 unit, 57 component and 33 integration tests. JaCoCo measured 48.90% line coverage and 40.25% branch coverage. Eclipse JDT with JSpecify reported zero diagnostics across all 357 Java files, and the agreed formatter returned zero edits for all 70 changed Java files.

Unit tests exercise deterministic logic. Component tests use temporary SQLite databases, real crypto and ephemeral files. Network integration tests start independent `ProfileAccess` and `NodeRuntime` instances on loopback. The packaged CLI tests launch the product to check help, password prompts and backup/restore flags. Test profiles are disposable, test execution is sequential, and native GTK acceptance is separate. The repository variable `SENCENTRA_CI_ENABLED` gates every CI job. See the [CI activation and acceptance notes](../packaging/README.md#github-actions).

The migration inventory below maps the former Python-only workflows to direct Java tests. Legacy Java coverage now runs under Surefire or Failsafe, with domain tags corresponding to the former suite names. The optional CLI throughput and spool contention scripts remain measurement tools outside the test lifecycle.

| Former workflow | Maven test coverage |
| --- | --- |
| `run_vault_password` | `PackagedCliIT.passwordPromptsRejectMismatchesAndWrongSecretsWithoutExposingThem`, `VaultPasswordTest` |
| `run_backup_cli` | `PackagedCliIT.backupCommandsAndRestoreFlagsPreserveIdentityAndNeverOverwriteRecoveryKey`, backed by archive, snapshot and restore component tests |
| `run_network` | `MessagingDeliveryIT.offlineDeliverySurvivesRestartsAndZeroQuotaThenKeepsLiveAndOfflineReceipts` |
| `run_profile_network` | `ProfileNetworkIT`, with field/wire limits in `ProfileTrafficTest` and `ProfileWireTest` |
| `run_typing` | `MessagingDeliveryIT.typingIsEphemeralAndExpiresWithoutCreatingMessagesOrRelayObjects` |
| `run_file_offers` | `FileDeliveryIT.offlineConsentCancellationAndContactAutoAcceptance` |
| `run_attachment_history` | The attachment-history and ownership tests in `FileDeliveryIT` |
| `run_image_files` | `FileDeliveryIT.originalAndCompressedPhotosAreDeliveredWithCorrectBytesAndMetadata` |
| `run_offline_image_history` | `FileRelayIT.offlinePhotoKeepsCaptionAndReferenceAfterEncryptedCopyIsRemoved` |
| `run_live_files` | `FileDeliveryIT.routedFileWaitsForConsentAndBothSidesResumeAcrossRestart` |
| `run_session_recovery` | `MessagingDeliveryIT.crossedTrafficAndRestartRecoverSecureSessionOnRelayOnlyRoute`, `SessionRecoveryIT` |
| `run_text_relay` | `MessagingDeliveryIT.disabledRelayIsReplacedWithAnAuthorizedRelayAndForwardedTextKeepsItsFlag`, `TextRelayTest` |
| `run_file_failover` | `FileRelayIT.acceptedChunksSurviveLiveRelayFailoverWithoutProgressRegression` |
| `run_offline_files` | `FileRelayIT.replicatedOfflineFileRecoversFromOneRelayAndRetiresBothCopies` |
| `run_mixed_files` | `FileRelayIT.selectiveTailReceiptSurvivesRestartThenLiveRouteSuppliesOnlyMissingHead` |

The loopback workflows assert service results and durable state. Console formatting and startup diagnostics belong in the packaged CLI tests. The default automated suite runs without GTK.

## Native GUI and SQLite maintenance follow-up

Baseline `ab600bf`; code through `17dfb53`. Clean offline Maven compiled 285 production and 63 test Java files. Eclipse JDT with Java 25 and JSpecify covered 348 files and reported zero errors, warnings or informational diagnostics. The Eclipse formatter returned zero edits for all 20 changed Java files. The focused storage-maintenance, privacy and notifications suites passed, along with HistoryLayoutCheck (74 assertions), ShutdownWaitCheck, CoreConcurrencyCheck and FileOperationQueueCheck.

On GTK 4.18 and Libadwaita 1.7 under Linux X11/Xvfb, the baseline reproduced the Notifications controls appearing under Relay's title. In the revised narrow dialog the native slide showed the settings list and the new Relay page, and the final frame contained the selected section. Native smoke tests covered the 630×590 restart/maximize/unmaximize sequence, mouse Back from Archive, Connection Route and a nested settings page, immediate persistence of a read-receipt change across restart, and switch rollback when LAN discovery failed on the loopback-only listener. The storage regression exercised the idle optimization and confirmed it skips an active file transfer fixture while preserving history and relay records.

Physical touch and touchpad gestures, Wayland input methods, actual monitor changes and the effect of a scheduled optimization on live transfer latency still need device checks. See [manual device checks](mobile-gui.md#manual-device-check).
