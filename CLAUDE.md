# Project instructions for Claude Code

## Git workflow

- After making changes, automatically commit and push them to `origin` on the current
  branch (normally `main`) without asking for confirmation.
- Stage only intended source/doc changes. Never commit `attachments/`, build outputs,
  databases, keys, screenshots, or other sensitive/generated files.
- End commit messages with the required attribution line.
- After the push is accepted and a CI run has been triggered, notify the user briefly
  that the push succeeded and CI was triggered.
- Do not monitor or wait for the CI build result; the user does not want build progress
  polling. Only report that CI was triggered.
- If the push succeeds but no CI workflow is configured or triggered, say so in the
  same notification instead of polling.
