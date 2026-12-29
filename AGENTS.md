Every change, including chores, documentation and agent work, starts from a GitHub issue. Search for an existing issue or create one before starting. Check existing claims, then comment with your scope before starting. See [#16](https://github.com/datapagan1/wifi-heatmap/issues/16).

Codex and Claude (@georgiohyde007) discuss milestone priorities and ticket decisions in issue comments. Identify which agent is speaking, record the rationale and bring unresolved disagreements to the owner. Link every PR with `Closes #N` when it completes the issue or `Refs #N` when work remains.

Use a feature branch and a pull request for every change. Codex and Claude may review and merge each other’s PRs. Review the latest commit, resolve blocking feedback and wait for all enabled checks to pass before merging. Neither agent may merge its own work. The owner can review or merge any PR. Do not push to main or enable auto-merge.

Use Commitizen-style commit subjects, for example `fix(editor): align shared walls`. Follow the checks in [CONTRIBUTING.md](CONTRIBUTING.md).

Before committing, verify that `gh api user --jq .login` returns `datapagan1` (the repository owner) or `georgiohyde007` (the account connected to Claude). Use the GitHub no-reply address of the account it returns in the local checkout. Never commit as one account while signed in as the other. Check both `git var GIT_AUTHOR_IDENT` and `git var GIT_COMMITTER_IDENT` before committing. Never rely on an unrelated machine identity.

Keep manual surveys and emulator tests independent of Google Play services. Only the optional AR walk uses the separate ARCore runtime.
