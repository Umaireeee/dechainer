# Project Rules — Personal Déchaîner Fork

## Architecture Guardrails
- Keep upstream v1.19.0 Material 3 / Liquid Glass / DechainerCard theme system intact. Do NOT rewrite UI theme tokens or custom drawables.
- Keep Kotlin `namespace = "io.github.warleysr.dechainer"`; only `applicationId` is rebranded.
- `DechainerAccessibilityService` MUST stay minimal: `notificationTimeout="0"`, `TYPE_WINDOW_STATE_CHANGED` fast-path using O(1) in-memory maps. No screenshots, no ML, no global `TYPE_WINDOW_CONTENT_CHANGED`.
- All schedule/limit/focus/quarantine boundaries MUST use `AlarmManager.setAlarmClock()` + `DevicePolicyManager.setPackagesSuspended()`.
- Every loosening action MUST pass through `DelayLockManager` (monotonic `elapsedRealtime` + `BOOT_COUNT` + high-water mark). Tightening is instant (5s undo).
- Never allow `ApkUpdateInstaller` to update `context.packageName` without passing the self-update delay gate.

## Workflow
- Work strictly one milestone at a time.
- Keep unit tests green; update or delete tests corresponding to removed modules.
- Do not modify files outside the current milestone scope.
- Run `./gradlew testDebugUnitTest assembleDebug` (or ask user to run it externally) to verify each milestone before moving on.
