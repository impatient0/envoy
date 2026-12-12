---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-12 commit=88cebfa -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Shim cleanup: Retire legacy root `default_availability_*` YAML fallback and hardcoded `PolicyCatalog.*.standard()` loader defaults (Wave 1 after Slice 1, Gear 2)** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md), [`AGENTS.md`](../AGENTS.md#domain--java-25-engineering-invariants)):
  - **Core files:**
    [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/policy/PolicyLoader.java`](../src/main/java/com/impatient0/envoy/policy/PolicyLoader.java), [`src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java`](../src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java).
  - **Acceptance criteria:**
    - First verify that every `defaults.*` field and sub-block (`availability_windows`, `allow_emergency_quiet_hours_bypass`, `availability_jitter`, `burst_settle`, `focus`, `takeover_cooldown`, `semantic_classifier`, `style_curator`) is explicitly defined in the shipped `config/policies.yaml` (and add any missing entry to `config/policies.yaml` if needed before tightening `PolicyLoader`).
    - Remove the undocumented pre-`defaults:` root-level YAML fallback keys (`default_availability_windows`, `default_allow_emergency_quiet_hours_bypass`) from `PoliciesConfigYaml` and `PolicyLoader`, fail closed when required `defaults` sub-blocks are omitted in YAML, and move test-only `*.standard()` default factories out of `src/main` into `PolicyFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)) against the shipped `config/policies.yaml`.
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 5 (Wave 1, Gear 2): `Eval` & `Simulator` records and offline SQLite/pragmatics deduplication** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java), [`src/main/java/com/impatient0/envoy/eval/ReplayMessagesDbReader.java`](../src/main/java/com/impatient0/envoy/eval/ReplayMessagesDbReader.java), [`src/main/java/com/impatient0/envoy/eval/ReplayReport.java`](../src/main/java/com/impatient0/envoy/eval/ReplayReport.java), [`src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java`](../src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java), [`src/main/java/com/impatient0/envoy/simulator/MessagesDbTraceReader.java`](../src/main/java/com/impatient0/envoy/simulator/MessagesDbTraceReader.java), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java), [`src/main/java/com/impatient0/envoy/simulator/PacingSimulatorCli.java`](../src/main/java/com/impatient0/envoy/simulator/PacingSimulatorCli.java), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Remove all non-canonical constructors from the 6 allowlisted `eval` and 3 allowlisted `simulator` records (converting `TraceMessage`'s text-metrics constructor into a static `TraceMessage.fromText(...)` factory alongside `TraceMessage.metadataOnly(...)`, updating `PacingWorkbenchService:438, 602` and `PacingSimulatorCli:87`, preserving `ReplayReport.TurnResult`'s compact-constructor legacy `E2c` JSON normalization, and moving test builders to `src/test/java/com/impatient0/envoy/testsupport/`).
    - Deduplicate `ReplayMessagesDbReader.resolvePragmaticsForBlock2` / `parsePersistedPragmaticsProfile` into a single shared static helper on `StickerEmojiPragmaticsService` (matching `StyleProfileCuratorService.parsePersistedResolvedProfile`), and deduplicate `EnvoyChatSettings`, `ContactBuilder`, `readTableNames`, `readTableColumns`, and `parseTags` between `ReplayMessagesDbReader` and `MessagesDbTraceReader`.
    - Remove all 9 entries from `SpringWiringAndRecordConstructorRatchetTest`.
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 6 (Wave 2 after Slices 1–2, Gear 2): `State` & `Webhook` records, registries, and `IncomingBurstSettler` wiring** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/state/StateConfiguration.java`](../src/main/java/com/impatient0/envoy/state/StateConfiguration.java), [`src/main/java/com/impatient0/envoy/state/ContactSettingsService.java`](../src/main/java/com/impatient0/envoy/state/ContactSettingsService.java), [`src/main/java/com/impatient0/envoy/state/ComposingHoldRegistry.java`](../src/main/java/com/impatient0/envoy/state/ComposingHoldRegistry.java), [`src/main/java/com/impatient0/envoy/state/TakeoverBlackoutRegistry.java`](../src/main/java/com/impatient0/envoy/state/TakeoverBlackoutRegistry.java), [`src/main/java/com/impatient0/envoy/state/TurnTelemetryRepository.java`](../src/main/java/com/impatient0/envoy/state/TurnTelemetryRepository.java), [`src/main/java/com/impatient0/envoy/webhook/WebhookConfiguration.java`](../src/main/java/com/impatient0/envoy/webhook/WebhookConfiguration.java), [`src/main/java/com/impatient0/envoy/webhook/WebhookProperties.java`](../src/main/java/com/impatient0/envoy/webhook/WebhookProperties.java), [`src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java`](../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java), [`src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java`](../src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java), [`src/main/java/com/impatient0/envoy/webhook/HermesWebhookClient.java`](../src/main/java/com/impatient0/envoy/webhook/HermesWebhookClient.java), [`src/main/java/com/impatient0/envoy/webhook/HermesWebhookEvent.java`](../src/main/java/com/impatient0/envoy/webhook/HermesWebhookEvent.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Remove all non-canonical constructors from the 7 allowlisted `state` and 5 allowlisted `webhook` records, moving test builders to `StateWebhookFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Collapse `ComposingHoldRegistry`, `ContactSettingsService`, `TakeoverBlackoutRegistry`, `ConnectorActivityCache`, `HermesWebhookClient`, and `IncomingBurstSettler` (`10 -> 1` constructor) to one canonical constructor each, requiring non-null `PolicyOverrideService`, `Jdbi`, `ContactSettingsService`, `LiveMonitorEventBus`, and `ComposingHoldRegistry` (deleting the non-transactional `policyOverrideService == null` fallback in `ContactSettingsService:185-201`).
    - Remove the 10 non-cycle `ObjectProvider.getIfAvailable()` calls in `StateConfiguration` and `WebhookConfiguration`, switch the 2 real cycle-breakers (`wakeServiceProvider` at `StateConfiguration:181`, `actorCoordinatorProvider` at `WebhookConfiguration:81`) to fail-fast `getObject()`, and unify the duplicate `MediaThumbnail` record between `HermesWebhookEvent` and `EscalationRequest`.
    - Remove all 18 entries from `SpringWiringAndRecordConstructorRatchetTest`, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 7 (Wave 2 after Slices 1 & 6, Gear 1): `Scheduler` engines, classifiers, and `ScheduledWakeService` wiring** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/scheduler/SchedulerConfiguration.java`](../src/main/java/com/impatient0/envoy/scheduler/SchedulerConfiguration.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java`](../src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java), [`src/main/java/com/impatient0/envoy/scheduler/MacroAvailabilityPlanner.java`](../src/main/java/com/impatient0/envoy/scheduler/MacroAvailabilityPlanner.java), [`src/main/java/com/impatient0/envoy/scheduler/LlmUrgencyClassifier.java`](../src/main/java/com/impatient0/envoy/scheduler/LlmUrgencyClassifier.java), [`src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java`](../src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Collapse `FocusPacingEngine` (`4 -> 1`), `MacroAvailabilityPlanner` (`4 -> 1`), `LlmUrgencyClassifier` (`4 -> 1`), `TurnPacingClassifier` (`4 -> 1`, preserving `TurnPacingClassifier.deterministicOnly` for `OfflinePacingSimulator`), and `ScheduledWakeService` (`12 -> 1`) to one canonical constructor each, moving test builders to `SchedulerFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Require non-null `ContactSettingsService`, `EnvoyMetrics`, `LiveMonitorEventBus`, `ComposingHoldRegistry`, `TakeoverBlackoutRegistry`, and `ConnectorActivityCache` in `ScheduledWakeService`, deleting its `ContactSettings.defaultFor` and nullable hold/blackout/mechanical-fuse fallback branches.
    - Replace all 8 non-cycle `ObjectProvider.getIfAvailable()` calls in `SchedulerConfiguration` with direct parameters and switch `wakeReclampPolicyChangeListener` (`SchedulerConfiguration:119`) to `wakeServiceProvider.getObject()`.
    - Remove all 5 entries from `SpringWiringAndRecordConstructorRatchetTest`, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 8a (Wave 3 after Waves 1–2, Gear 2): `Runner` curation, escalation, activity/catalog collaborators, and records** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java`](../src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java), [`src/main/java/com/impatient0/envoy/runner/ChatActivityTracker.java`](../src/main/java/com/impatient0/envoy/runner/ChatActivityTracker.java), [`src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java`](../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java), [`src/main/java/com/impatient0/envoy/runner/DialogToolCatalog.java`](../src/main/java/com/impatient0/envoy/runner/DialogToolCatalog.java), [`src/main/java/com/impatient0/envoy/runner/LastPromptSnapshotStore.java`](../src/main/java/com/impatient0/envoy/runner/LastPromptSnapshotStore.java), [`src/main/java/com/impatient0/envoy/runner/StealthEscalationHandler.java`](../src/main/java/com/impatient0/envoy/runner/StealthEscalationHandler.java), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnTrigger.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnTrigger.java), [`src/main/java/com/impatient0/envoy/runner/EscalationRequest.java`](../src/main/java/com/impatient0/envoy/runner/EscalationRequest.java), [`src/main/java/com/impatient0/envoy/runner/ResolvedPragmaticsProfile.java`](../src/main/java/com/impatient0/envoy/runner/ResolvedPragmaticsProfile.java), [`src/main/java/com/impatient0/envoy/runner/CacheSession.java`](../src/main/java/com/impatient0/envoy/runner/CacheSession.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Remove all non-canonical constructors from the 6 allowlisted `runner` records and `CacheSession` (`3 -> 1`), passing explicit `null` `steeringPayloadJson` at `ScheduledWakeService:1243` and moving test builders to `RunnerFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Collapse `ChatActivityTracker` (`5 -> 1`), `DialogActorCoordinator` (`2 -> 1`), `DialogToolCatalog` (`2 -> 1` via `DialogToolCatalog.loadDefault()`), `LastPromptSnapshotStore` (`2 -> 1`), `StealthEscalationHandler` (`4 -> 1`, requiring non-null `ContactSettingsService` and `pendingTimerCanceller`), `StickerEmojiPragmaticsService` (`4 -> 1`), and `StyleProfileCuratorService` (`6 -> 1`) to one canonical constructor each.
    - In `RunnerConfiguration`, remove the 15 non-cycle `getIfAvailable()` calls and dead `return null` branches on `styleProfileCuratorService`, `stickerEmojiPragmaticsService`, `chatActivityTracker`, and `stealthEscalationHandler`, switching `burstSettlerProvider` and `wakeServiceProvider` cycle-breakers in `stealthEscalationHandler` to `getObject()`.
    - Remove all 13 entries from `SpringWiringAndRecordConstructorRatchetTest`, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 8b (Wave 3 after Slice 8a, Gear 1): `DialogTurnRunner`, `DialogTurnContext`, and `InboundMediaPipeline.metadataOnly` retirement** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java`](../src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnContext.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnContext.java), [`src/main/java/com/impatient0/envoy/media/InboundMediaPipeline.java`](../src/main/java/com/impatient0/envoy/media/InboundMediaPipeline.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Collapse `DialogTurnRunner`'s 14 constructors to 1 canonical constructor requiring non-null collaborators, removing `defaultDirectiveRecorder`, `ContactSettings.defaultFor`, `new FocusPacingEngine(...)`, `TurnPacingClassifier.deterministicOnly(...)`, and all 16 nullable-field guards, and replace `joinDialogEndpoint` with `McpTransportSupport.joinEndpointUrl`.
    - In `RunnerConfiguration.dialogTurnRunner`, remove all 17 non-cycle `ObjectProvider.getIfAvailable()` calls and the duplicate `lazyOutcomeRecorder` repository fallback (`lines 266-270`), switching the 2 cycle-breakers (`directiveOutcomeRecorderProvider`, `burstSettlerProvider`) to `getObject()`.
    - Collapse `DialogTurnContext`'s 4 constructors to its single canonical 6-arg constructor (removing `fallbackCommitted`), delete `InboundMediaPipeline.metadataOnly(...)` plus its 10 `null` collaborator guards in `InboundMediaPipeline`, and migrate test call sites to `RunnerFixtures` builders.
    - Remove `DialogTurnRunner` from `SpringWiringAndRecordConstructorRatchetTest`, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 9 (Wave 3 after Waves 1–2, Gear 2): `Mission` Owner Control services, DTO records, and `EnvoyMcpServerConfiguration` wiring** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java`](../src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java), [`src/main/java/com/impatient0/envoy/mission/ContactControlService.java`](../src/main/java/com/impatient0/envoy/mission/ContactControlService.java), [`src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java`](../src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java), [`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Remove all non-canonical constructors from the 4 allowlisted `mission` records (preserving JSON wire fields on `ContactSummary`) and move test helpers to `MissionFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Collapse `ContactControlService` (`4 -> 1`), `DraftResolutionService` (`6 -> 1`), and `MissionService` (`2 -> 1`) to one canonical constructor each, requiring non-null `PolicyOverrideService`, `TgCadenceReadOnlyOperations`, `TgCadenceControlClient`, `MediaArtifactRepository`, `DirectiveRepository`, `DirectiveOutcomeRecorder`, `LiveMonitorEventBus`, and `ContactSettingsService` (removing skipped one-shot directive resolution in `DraftResolutionService:229` and `ContactSettings.defaultFor` in `MissionService`).
    - Replace `MissionService::formatWindow` with `AvailabilityWindow::toString` and `DraftResolutionService::joinDialogUrl` with `McpTransportSupport.joinEndpointUrl`, remove the 6 non-cycle `getIfAvailable()` calls in `EnvoyMcpServerConfiguration`, and switch the 3 cycle-breakers in `contactControlService` to `getObject()`.
    - Remove all 7 entries from `SpringWiringAndRecordConstructorRatchetTest`, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test`.

- **Shim cleanup Slice 10 (Wave 3 after `LiveContactService` Slice B and Slice 9, Gear 2): `Admin` & `Pacing` controllers, `AdminConfiguration`, and `@WebMvcTest` fixtures** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`src/main/java/com/impatient0/envoy/admin/AdminStickersController.java`](../src/main/java/com/impatient0/envoy/admin/AdminStickersController.java), [`src/main/java/com/impatient0/envoy/admin/AdminLoginRateLimiter.java`](../src/main/java/com/impatient0/envoy/admin/AdminLoginRateLimiter.java), [`src/main/java/com/impatient0/envoy/admin/EnvoyAdminProperties.java`](../src/main/java/com/impatient0/envoy/admin/EnvoyAdminProperties.java), [`src/main/java/com/impatient0/envoy/pacing/PacingAutoFitService.java`](../src/main/java/com/impatient0/envoy/pacing/PacingAutoFitService.java), [`src/main/java/com/impatient0/envoy/pacing/PacingWorkbenchService.java`](../src/main/java/com/impatient0/envoy/pacing/PacingWorkbenchService.java), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java).
  - **Acceptance criteria:**
    - Delete the unused 1-arg constructor on `AdminContactsController.ContactListResponse` and the 3 test-only constructors on `EnvoyAdminProperties`, moving property test builders to `AdminTestFixtures` under `src/test/java/com/impatient0/envoy/testsupport/`.
    - Collapse `AdminContactsController` (`4 -> 1`), `AdminStickersController` (`2 -> 1`), `AdminLoginRateLimiter` (`2 -> 1`), and `PacingAutoFitService` (`2 -> 1`) to a single direct constructor each without `ObjectProvider` wrappers, removing all 8 nullable collaborator fallbacks in `AdminContactsController` (including silent `PUT /favorites` write-dropping when `favoriteRepository == null`).
    - Remove all 14 `ObjectProvider.getIfAvailable()` calls in `AdminConfiguration`, require non-null collaborators (and `CompositePolicyCatalogProvider`) in `PacingWorkbenchService` (deleting the standalone-test `StaticPolicyCatalogProvider` YAML round-trip fallback at `lines 538-551`), and update `@WebMvcTest` suites to wire complete controller collaborators via `AdminTestFixtures`.
    - Empty the remaining 6 entries in `SpringWiringAndRecordConstructorRatchetTest` (`ALLOWED_MULTI_CTOR_RECORDS = Set.of()`, `ALLOWED_MULTI_CTOR_SPRING_CLASSES = Set.of()`), keep `/admin/api/**` JSON output byte-identical, and verify the full Spring context loads ([`src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java`](../src/test/java/com/impatient0/envoy/EnvoyApplicationTests.java)).
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

- **Strip future `chosen == true` owner reactions on evaluated `peerBurst` messages in `HistoricalReplayEvaluator`** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0016](adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java).
  - **Acceptance criteria:**
    In `evaluateWindow` and `advanceTeacherForcedBlock3`, strip historical `chosen == true` owner reactions from the currently evaluated turn's `peerBurst` messages before rendering `renderColdStartHistory` / `renderHistoryChunk` so `PromptAssembler` does not synthesize a future `ASSISTANT(send_reaction)` turn before the turn is evaluated (while preserving peer-origin reactions and restoring authentic owner reactions during teacher forcing), with unit/WireMock regression coverage.
  - **Verification:**
    `./mvnw test`.

- **Audit Admin Dashboard frontend for instant non-animated layout shifts** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Core files:**
    [`frontend/src/ui/primitives/Banner.tsx`](../frontend/src/ui/primitives/Banner.tsx), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/pacing/PacingWorkbench.tsx`](../frontend/src/features/pacing/PacingWorkbench.tsx), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx), [`frontend/src/features/shell/DashboardShell.tsx`](../frontend/src/features/shell/DashboardShell.tsx).
  - **Acceptance criteria:**
    Extract a reusable collapsible/animated reveal primitive (CSS `grid-template-rows` + `opacity` + `margin` transition matching `LiveMonitorTab` and `StyleProfileTab`, respecting `prefers-reduced-motion`), audit all interactive state transitions across the Admin Dashboard (inline feedback/error banners, warning callouts, filter/action bars, expandable cards/panels, and save bars) that currently mount or unmount abruptly and cause jarring layout jumps, migrate them to smooth height/opacity transitions without phantom collapsed margins, and add Vitest regression coverage.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Add architectural ratchet for `ObjectProvider.getIfAvailable()` on unconditionally registered beans (Gear 2)** ([`AGENTS.md`](../AGENTS.md#domain--java-25-engineering-invariants), [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java)):
  - **Unblocking condition:**
    Blocked until **Shim cleanup Slice 10** lands on `main` (completing removal of all 90 unconditional `ObjectProvider.getIfAvailable()` calls and converting the 10 constructor-cycle breakers to `getObject()`).
  - **Core files:**
    [`src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java`](../src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java), [`src/main/java/com/impatient0/envoy/observability/ObservabilityConfiguration.java`](../src/main/java/com/impatient0/envoy/observability/ObservabilityConfiguration.java).
  - **Acceptance criteria:**
    - Extend `SpringWiringAndRecordConstructorRatchetTest` (or add a companion architectural test) to fail if any `src/main` source introduces `ObjectProvider.getIfAvailable()` outside explicitly conditional bean types (such as Actuator's `MeterRegistry` in `ObservabilityConfiguration`, documented with an inline comment citing the conditional auto-configuration) or `@ConditionalOnProperty` / `@Profile` beans.
  - **Verification:**
    `./mvnw test`.

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Live Monitor summary-row `focus` ignores cached viewport state** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [`src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java`](../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java)):
  - **Open decision:**
    `buildActiveChatSummary` computes `focus` via `FocusPacingEngine.snapshot(policy, chatId, now)` without the viewport floor, while the per-contact snapshot applies `daemonInChat` / `lastDaemonInChatAt`, so the Contacts list and the contact detail can disagree;
    decide whether the zero-RPC summary should apply the viewport floor from cached `ConnectorActivityCache` state (aligning both views) or keep the unfloored value intentionally and document why.

- **Per-Reaction & Per-Emoji Disable Toggles in `StyleProfileTab`** ([ADR 0015](adr/0015-per-chat-reaction-pragmatics.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx)):
  - **Open decision:**
    Decide whether to add `disabled: boolean` flags (preserved across refreshes, filtered out of Block 2 before per-chat caps) and per-row `Switch` toggles in `StyleProfileTab` for curated inline emojis and curated reactions (matching stickers), and whether toggle mutations should ride on `PUT /admin/api/contacts/{chatId}/pragmatics` (avoiding URL-encoded emoji path segments) or dedicated `PATCH` routes.
- **Owner Control Protocol `v2` `/mcp` Tool-Surface Consolidation (`16 -> ~11-12` tools)** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`docs/roadmap.md`](roadmap.md#owner-control-plane-decoupling)):
  - **Open decision:**
    Slice E4 (3-Tier Behavioral Control Dashboard) has landed on `main`;
    confirm whether to approve the breaking Owner Control Protocol `v2` tool merges now or batch them with Owner Control-Plane Decoupling:
    - Merge `list_missions` + `get_mission_status` into `get_missions(mission_id?, status?)`.
    - Merge `pause_chat` + `resume_chat` into `set_chat_pause(chat_id, paused, reason?)`.
    - Merge `approve_draft` + `discard_draft` into `resolve_draft(draft_id, decision, edited_bubbles?)`.
    - Fold `check_contacts_eligibility` into `list_contacts(chat_ids=[...])` with eligibility fields.
    - Retire `reload_policies` from `/mcp` in favor of automatic `mtime` reload and `/admin/api/policies/reload`.
- **Provider-backed search-as-you-type model picker for Dashboard model fields** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java`](../src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java), [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx)):
  - **Open decision:**
    Hand-roll provider catalog fetchers for `openrouter`, `google`, and `anthropic` (plus configured `model-routes` aliases), cache fetched model lists in SQLite, and expose a search-as-you-type admin query endpoint backing a Dashboard combobox for `model`, `stt_model`, `vision_summary_model`, and `semantic_classifier.model` that still accepts arbitrary free-text input and per-field sentinel values (`"none"`, `"same"`, blank `""`);
    decide the Flyway `V12` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
- **Dashboard Owner Profile (`config/owner-profile.md`) Editor** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java`](../src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java), [`docs/deployment.md`](deployment.md)):
  - **Open decision:**
    `PromptResourceLoader` currently loads `config/owner-profile.md` once at startup from read-only `/app/config` into prompt-cache Block 1;
    decide whether Dashboard edits should live as a SQLite override layered over `config/owner-profile.md` (preserving `/app/config:ro`) and whether saving should immediately evict active `CacheSession`s or take effect on each chat's next cold wake.
- **Decoupled GitHub Actions Workflow for `@Tag("live")` LLM Provider Wire-Contract Suite** ([ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`.github/workflows/publish-ghcr.yaml`](../.github/workflows/publish-ghcr.yaml), [`src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`](../src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java)):
  - **Open decision:**
    Add a standalone non-blocking GitHub Actions workflow (kept strictly decoupled from `publish-ghcr.yaml` so transient upstream `429`/`503` outages never block GHCR image builds) running `LlmLiveProviderContractTest` on `push` touching `src/main/java/com/impatient0/envoy/llm/`, `src/main/resources/tools/dialog-tools.yaml`, or `src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`, plus `workflow_dispatch` and a scheduled cron for upstream provider drift detection;
    decide whether to store spending-capped test API keys in a dedicated `live-llm` GitHub Environment, which provider presets (`google`, `openrouter`, `anthropic`, `moonshot`, `aitunnel`) to enroll, and the cron cadence (`weekly` vs. `daily`).

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

- **Normalize `/admin/api/contacts/{chatId}` resource/parameter naming (`/chats/{chatId}` or `/contacts/{contactId}`)** ([ADR 0007 §5](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java)):
  Triggered if a future breaking `/admin/api/v2` cleanup pass is undertaken;
  until then, all Admin REST routes keep the established `/admin/api/contacts/{chatId}` convention for consistency.
- **Promote remaining inline tuning constants & directive snippets to config/resources** ([`src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java`](../src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java), [`src/main/java/com/impatient0/envoy/media/ImageSummaryService.java`](../src/main/java/com/impatient0/envoy/media/ImageSummaryService.java), [`src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java`](../src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java), [`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java)):
  Triggered if operators need to tune remaining hardcoded thresholds or directive/MCP text without code edits (`CLOSING_TOKENS` / `MAX_RECENT_TURNS` in `TurnPacingClassifier`, `256` vision `maxTokens` in `ImageSummaryService`, `SILENCE_THRESHOLD_DB = -55.0` in `FfmpegMediaProcessor`, `GAP_ANNOTATION_THRESHOLD_SEC = 300` in `PromptAssembler`, `WRAP_UP_INSTRUCTION` in `MissionService`, `ENVOY_MCP_SERVER_INSTRUCTIONS` in `EnvoyMcpServerConfiguration`, and `CONTACTS_VOLUME_WINDOW_DAYS = 7` in `AdminContactsController`).
- **3-Tier `engagement` Policy Posture (`minimal` / `conversational` / `engaged`)** ([ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0014 §6](adr/0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
  Triggered only if **real production field trials** show persistent per-contact verbosity or reciprocity mismatch across distinct chats sharing the same primary profile that curated Block 2 excerpts and bounded `v4` cannot resolve (note from `E2c`: teacher-forced `ReplayEvalCli` re-injects canonical owner replies every turn and prevents real multi-turn drift, so offline replay alone is not a reliable trigger for `engagement`);
  adds a discrete 3-tier `engagement` enum across `config/policies.yaml`, SQLite `policy_overrides`, Block 2 compilation, and the Dashboard.
- **Dashboard Custom Theme Builder & Scoped Sparse YAML Patch Editor** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Triggered if operators outgrow the 4 curated APCA-verified palettes (`Nordic Slate`, `Warm Stone`, `Mist Cobalt`, `Porcelain Plum`) or need bulk text-based overrides for a single scope beyond the structured 3-tier forms and read-only Effective YAML preview.

- **M5.1 LLM-as-judge rubric scorer (`--judge-model`) & `--mode simulated-peer` continuation** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`docs/roadmap.md`](roadmap.md#completed-milestones)):
  Triggered if large-scale prompt/model configuration sweeps or aggressive cost-optimization grids exceed what manual Markdown review and agent-assisted transcript inspection can cover sustainably, or if multi-turn divergence recovery must be benchmarked in closed-loop peer simulation.
- **Suppress MCP SDK `2.2.0` background `re-initializing` `onErrorDropped` noise on HTTP 404 session resets** ([`src/main/java/com/impatient0/envoy/mcp/McpTransportSupport.java`](../src/main/java/com/impatient0/envoy/mcp/McpTransportSupport.java)):
  Triggered if an upstream `io.modelcontextprotocol.sdk:mcp` release adds a cancellation/suppression hook or if `Operator called default onErrorDropped: Client failed to initialize re-initializing` log noise on connector restarts becomes operationally distracting.

- **Hermes `media_thumbnail` visual preview bridge** ([`docs/deployment.md`](deployment.md), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered once Envoy runs in a permanent production deployment and the owner wants Envoy's base64 escalation thumbnails rendered visually inside Hermes Telegram alerts (via a Hermes webhook `--script` or media-inspection helper) rather than text-only summaries.
- **Self-hosted SearXNG `WebSearchClient` adapter & live integration test** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered once a self-hosted SearXNG instance is deployed alongside Envoy;
  adds a `searxng` provider implementation behind the existing `WebSearchClient` SPI plus an opt-in `@Tag("live")` verification test against the self-hosted endpoint.
- **Local `faster-whisper` `SpeechToTextClient` adapter** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered if benchmarking self-hosted Whisper on the production host demonstrates acceptable accuracy/latency and meaningful cost savings over cloud Gemini 3 Flash;
  adds an OpenAI-compatible `POST /v1/audio/transcriptions` adapter behind `SpeechToTextClient` with zero changes to `InboundMediaPipeline`.
- **Native-video captioner route behind `VideoMediaProcessor`** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered if live production dialogs show motion-heavy clips or UI screencasts where STT + 3–4 `ffmpeg` keyframes miss critical temporal context;
  adds an optional Gemini native-video captioning path behind the existing `VideoMediaProcessor` seam.

## Not sanctioned
<!-- Recorded so the idea is not forgotten, but explicitly out of scope unless priorities change. -->

- **Embedding MTProto clients (`telethon` / TDLib) or duplicating `tg-cadence`'s `messages.db` inside Envoy:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md);
  `tg-cadence` is the single owner of Telegram session state and mirrored message history.
- **Routing DM persona turns through Spring AI `ChatClient` / `ChatMemory` advisors or per-turn auto-RAG:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md) and [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md) to protect byte-exact prompt-cache prefixes and avoid uncanny trivia injection.
- **Sharing `tg-cadence`'s `MCP_SECRET` with Envoy or exposing private Hermes owner sessions to Envoy `recall_memory` scopes:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), and [ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md) in favor of `mint_dialog_token(chat_id, mode, ttl_sec)` and strict tag-gated Honcho Scopes.
- **Secondary Telegram Control Bot inside Envoy:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md);
  all owner escalations, draft approvals, and mission reports route through Hermes Agent.
- **Local Testcontainers stack for self-hosted Honcho in unit/CI tests:**
  Rejected because Honcho requires a 4-container stack (API, Deriver worker, PostgreSQL + `pgvector`, Redis) plus live LLM/embeddings API keys and offline sandboxes have no Docker daemon;
  use OpenAPI-grounded WireMock in offline `./mvnw test` and an opt-in `@Tag("live")` suite against a live Honcho instance instead.
- **Unauthenticated internal-network mode for Envoy, `tg-cadence`, and Hermes:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md) to protect against lateral SSRF once a `browser` role or agent is introduced;
  fail-closed Bearer/HMAC auth stays mandatory across all inter-service seams with secret wiring automated by the deployment's own tooling.
- **Exposing raw `patience` or `focus` dwell controls to the main persona LLM, or maintaining distributed viewport leases:**
  Rejected in [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md) in favor of Envoy-internal `TurnPacingClassifier` (sharing `semantic_classifier`) and survival-sampled `hold_in_chat_sec` / `offline_delay_sec` plus runner-internal `leave_chat`.
- **Full-file raw Effective YAML round-trip editing in the Dashboard GUI:**
  Rejected in [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md) in favor of read-only Effective YAML preview and download (`GET /admin/api/policies/export`) because `config/policies.yaml` owns non-overridable structural definitions (`toolpacks`, profile/modifier creation) while SQLite `policy_overrides` stores sparse leaf rows with per-field `updated_by` provenance and quarantine state.
