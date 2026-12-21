# Completions requirements

🎯 A completion answers for the feature it completes. Whatever guards the feature (its extension, the access policy, its required scopes) guards its completion, and removing the feature leaves no completion behind that nothing guards any more.

A feature **guards** a completion reference: a prompt guards its name; a static resource guards its URI; a resource template guards its URI template and every concrete URI it resolves.

- **COMP-01** MUST — Removing a prompt, a static resource or a resource template removes the completions registered for each reference it guarded that no remaining feature guards. A reference another resource or template still guards keeps its completion (removing a static resource keeps the completion of a URI a template resolves; removing one of two templates that resolve a URI keeps it). The completions are removed before the feature, under the lock completion registration takes, so no completion registered meanwhile survives unguarded. A request that already passed its check may still finish. Applies to every feature, scoped, hidden by the access policy, or neither.
- **COMP-02** MUST — A completion registered for a reference no feature guards is kept: removing a feature that does not exist removes nothing, and such a completion keeps answering (standalone completions, as in the programmatic completion docs).
- **COMP-03** MUST — `completion/complete` for a prompt or a resource template the caller may not see answers like one for a reference nothing completes: an empty result. For one the caller may see but whose required scopes it lacks, it answers `403` with the `insufficient_scope` challenge, like a call of that feature (see `auth/requirements.md` S1, S4, V1).
