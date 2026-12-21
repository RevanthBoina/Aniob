# ADR-0002: notification_action is a CONFIRM-risk commit point

Status: Accepted (implemented in PR #52). Context: `notification_action`
presses an arbitrary app-provided notification button. Buttons can send,
reply, call back, delete, archive, pay, or confirm sensitive flows — yet the
command was LOW risk, not `reachesOutside` for the injection canary, and
`AskPolicy` classified it NONE (no confirmation at BALANCED for e.g. "Archive";
only title words that happened to match delete/money patterns escalated it).

Decision: risk = CONFIRM (manifest shows "(asks)"; never a reflex),
`reachesOutside = true` (canary applies), and `AskPolicy.category` returns SEND
for the command, escalating to SECRET/DELETE/MONEY when the button title
matches those patterns. `AniobConsequenceClassifier` also reads the title like
a tapped button label. Alternatives: title-only classification (rejected:
unknown wordings slip through, e.g. "Snooze"/"Approve"); blocking the command
(rejected: legitimate flows like "Call back" are user tasks). Consequence:
one extra confirmation at BALANCED/CAREFUL for notification buttons; OFF
still suppresses ordinary SEND prompts by user choice, while hard categories
(DELETE/MONEY/SECRET titles) always ask.
