# Core model

The existing Device shape is defined in `../data-model.md`. `apiKeyHash` is
storage-only and MUST be removed from all public responses. The control state
defined in `transport.md` adds grants, capabilities, health, lastSeenAt, command
records and replayable events without changing existing SMS storage interfaces.

A command record contains the envelope plus status (`pending`, `succeeded`,
`failed`, `indeterminate`, `expired`), optional result/error and finishedAt.
Phone reports may not alter the envelope or complete another device's command.

`health` is diagnostic data (at most `16384` bytes), never authorization. Voice
health (`health.voice`) distinguishes Shizuku unavailable, permission denied,
call access unavailable, missing RX/TX, SIP registration failure and ready.
Preflight success is capability discovery, not proof of audible two-way call
audio. Notifications health (`health.notifications`) reports local enablement,
Notification Access, listener connection state, active count, status, and filter
summary. Signals health (`health.signals`) reports local enablement, status,
granted runtime permissions, and a compact summary of battery, network, and SIM
state. UI automation health (`health.ui`) reports local enablement,
Accessibility Access, service connection state, screenshot API support, API
level, status, and optional active package name. Screen health
(`health.screen`) reports local enablement, privileged broker readiness
(`privilegedReady`), active streaming state (`streaming`, `activeSessionId`),
API level, and status (`disabled`, `privilege_unavailable`, `ready`,
`streaming`). Data health (`health.data`) reports local enablement (`enabled`),
Contacts runtime permission state (`contactsGranted`), filesystem reach
(`storageAccess`: `none`, `scoped`, `all_files`, `privileged`), privileged
broker readiness (`privilegedReady`), API level (`apiLevel`), and status
(`disabled`, `limited`, `ready`).
