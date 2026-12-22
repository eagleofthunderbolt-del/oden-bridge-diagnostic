# Project decisions

## 2026-12-15 — Context rotation authorization

Requested by the project owner.

Context rotation is an authorized exception to the baseline rule 'do not automatically switch conversations'. Scope: detect context limit → save state → tap New chat → post bootstrap → resume. Does not weaken action-marker safety.

This authorization does not establish a working selector or successful UI behavior. Those require accessibility-tree evidence and device verification.
