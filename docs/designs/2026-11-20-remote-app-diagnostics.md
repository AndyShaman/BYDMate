# Remote BYDMate diagnostics

## Problem

The app has local `TraceJournal` logs and an opt-in remote upload path. The current receiver accepts four types of voice and connection events. It cannot accept structured records for ordinary commands, app actions, or hybrid accounting. The Mac mini runs `com.bydmate.remote-diagnostics`, with a Node listener on `127.0.0.1:8787`. The service catalog has no entry for it. Ingress and end-to-end delivery still need verification.

## Decision

Extend the existing diagnostics pipeline with typed app events. Reuse its private file queue, WorkManager retries, Tailscale endpoint, per-install credentials, and receiver acknowledgements. Deploy a receiver that accepts both old and new batches before enabling new events in the app. Keep the existing automatic diagnostics switch and disabled default. Explain the expanded event coverage in Settings before rollout.

| Area | Proposed records |
| --- | --- |
| Voice | One outcome per completed request, including recognized local action ID, refusal category, cancellation, or assistant handoff. Use a request ID to link lifecycle events. |
| User actions | Fixed action ID and outcome at existing shared entry points for navigation, settings, tracking controls, Trip A/B reset, and backup or restore. Audit the action inventory and add explicit emitters for important paths that bypass shared entry points. |
| Hybrid diagnostics | Signal availability, sampling gaps, trip lifecycle, reset and reconciliation results, and reasons learning data was rejected. Batch routine observations into summaries. Keep raw drive recordings under the existing manual export flow. |
| App and uploads | Process or service lifecycle, dependency failures, queue counters, and last successful upload. Use fixed error categories. Avoid feeding upload events back into a loop that creates a new upload for every acknowledgement. |

## Data and delivery

```mermaid
flowchart LR
    A[App, voice, and hybrid events] --> B[Validate and batch]
    B --> C[Private file queue]
    C --> D[Retry over Tailscale]
    D --> E[Mac mini validates and persists]
    E -->|Verified acknowledgement| F[Remove local batch]
```

- Define the app event fields and receiver validation together. Include fixed event IDs, timestamps, bounded numeric values, and enum outcomes. Parameterized actions use fixed categories. Free-form transcripts, prompts, audio, destinations, coordinates, credentials, and exception messages stay outside automatic uploads.
- Persist voice request outcomes and user actions promptly in a recoverable active spool, then flush batches on a bounded timer, at a size threshold, and at appropriate lifecycle boundaries. Give each occurrence its own event ID so repeated actions remain visible. Keep the existing coalescing for routine summaries only. A batch per tap would exhaust the 96-batch limit before the byte cap. Let the app own capture so stopping `TrackingService` does not turn it off.
- Recover sealed batches and valid active records on app restart. Preserve the batch ID on retry. A network connection alone does not prove the Mac mini is reachable. Keep retry and periodic recovery for unreachable routes.
- Retain the existing queue bounds unless event volume tests justify a change. Expose drops in the existing status or counters. Preserve the receiver's private bind, authentication, idempotence, and bounded retention.
- Register the running receiver in the Mac mini service catalog before changing it. Record its owner, deployment source, storage, ingress, retention, and recovery path. Use existing host coordination for changes.
- With the Mini unreachable, run two identical actions, kill the app before its normal batch timer and without forcing a flush, restart, and reconnect. Verify both occurrences arrive, a replayed batch is stored once, and the app removes the batch only after a valid acknowledgement. Provide an operator read-only lookup by installation, time and request ID. Use it to reconstruct one synthetic voice or hybrid incident from stored records.

## Alternative

Uploading raw app logs would capture more without adding event mappings. Raw logs can include voice transcripts, locations and secrets, and their format changes with code. Typed events need an explicit inventory but let us verify and control what leaves the car.

The logs support remote diagnosis. Fixes still use the normal source, build, and update workflow. A remote shell or remote vehicle control is outside this design.
