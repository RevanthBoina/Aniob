# ADR-0003: Coordinate/box targets never cross the model boundary

Status: Accepted (implemented in PR #52). Context: `AniobAction` documents a
semantic-only invariant ("no LLM-reachable field can express a coordinate"),
and `rejectCoordinateFields` refuses x/y keys — but `parseTarget` accepted
`{"kind":"box","left":…}` (no x/y key) and constructed a `BoundingBox` from
model input, in both the single-action and burst parsers. Internally created
box/coord targets (healing a live node in `StepPipeline`/`BurstTargetGuard`)
are legitimate grounding results; model-emitted ones are blind pixel guesses.

Decision: the single parser (`AniobActionSchema`) refuses `coord`/`box`/
`coordinate`/`bounding_box` kinds in both parsers (kind-based rejection,
independent of which numeric fields are present). `toActionJson` still
serializes internal coord/box actions for archival/training records, but
decoders route through the parser and therefore skip those steps — recorded
pixel steps are never replayed. Alternatives: accept boxes but require them to
match exactly one live node (rejected: the resolver already picks smallest
containing node, which reintroduces guessable targeting and contradicts the
documented invariant); remove the types entirely (rejected: internal healing
and skill codec use them from live observations). Consequence: models must use
som_index/resource_id/text/content_desc; visual-grounding features, if added,
must go through the perception tier's own validated path, not action JSON.
