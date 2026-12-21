# Memory, skills, replay and learning boundaries

## The ten scopes (keep them separate)

1. Current conversation (Room journal) 2. Current task state (active-task row +
recovery snapshot) 3. Short-lived working memory (`AniobWorkingMemory`,
history bands in memory) 4. Durable user facts/preferences (vault/knowledge
DataStore) 5. Shared app knowledge (Room knowledge base) 6. Verified replay
trajectories (`AniobTrajectoryCodec` payloads) 7. User-attested examples
(kind `USER_ATTESTATION`, never executable as verified) 8. Draft skills
(pending files, review-gated) 9. Approved executable skills (`AniobSkillEngine`)
10. Diagnostic/evaluation data (benchmark runs, feature combinations).

## Rules implemented in source

- **Verified ≠ attested**: only outcomes with independent evidence feed replay
  (`onDistillCandidate` needs repeated verified runs); user-attested tasks are
  stored review-only (`AniobLearningPipelineImpl.onUserAttestedTask`) with
  literal typed text stripped. A failed/uncertain action never becomes a
  successful replay step.
- **Typed-text payloads are not literal procedures by default**: trajectories
  serialize actions via `AniobActionSchema.toActionJson`; pixel/coordinate
  targets decode-skip (never replayed blind); skill distillation maps targets
  to semantic forms and drops coordinate-only steps.
- **Drafts cannot execute**: `/learn` writes `*.pending` then a uniquely-named
  draft file, reported as "not executed or verified … Review it in Skills";
  activation requires user review in the Skills screen.
- **Replay revalidates**: live screen fingerprint/grounding and current
  capability probe are rechecked at replay time; changed targets invalidate
  old grounding.
- **Consent for consequential captures**: procedures performing consequential
  actions need explicit user review/activation; skills carry risk tiers that
  flow into `StepPipeline` approval (skillProposal risk → interceptor).
- **Scope hygiene**: conversation-scoped stores stay per-conversation
  (`ConversationKnowledgeStore`); global stores are the shared-knowledge
  boundary. Forgetting must clear dependent indexes/caches — see
  DATA_RETENTION.md for the deletion checklist and ROADMAP.md for gaps.

## Fine-tuning / dataset export

`AniobFineTuningDatasetBuilder` redacts task/observation text and strips
literal payloads via `redactAction`. Export is an explicit user operation
(benchmark/research surfaces), never automatic. Treat any export file as
sensitive until reviewed: it contains prompts and action JSON by construction.

## Writers/readers map (audit summary)

Writers: step loop (remember cache, verified members only), learning pipeline
(macros, attested examples), skill distiller (drafts), knowledge stores
(user facts). Readers: router/skill matcher, grounding replay, prompt
assemblers (history bands with budget), Trust Center/Skills UI. Every durable
writer is listed here; adding a new durable store without updating this map
fails review (AGENTS.md: no second store).
