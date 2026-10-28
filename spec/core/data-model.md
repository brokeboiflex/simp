# Core model

The existing Device shape is defined in `../data-model.md`. `apiKeyHash` is
storage-only and MUST be removed from all public responses. The control state
defined in `transport.md` adds grants, capabilities, health, lastSeenAt, command
records and replayable events without changing existing SMS storage interfaces.

A command record contains the envelope plus status (`pending`, `succeeded`,
`failed`, `indeterminate`, `expired`), optional result/error and finishedAt.
Phone reports may not alter the envelope or complete another device's command.

`health` is diagnostic data, never authorization. Voice health distinguishes
Shizuku unavailable, permission denied, call access unavailable, missing RX/TX,
SIP registration failure and ready. Preflight success is capability discovery,
not proof of audible two-way call audio.
