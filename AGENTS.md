Use a feature branch and a pull request for every change. The repository owner reviews and merges PRs. Do not push to main or enable auto-merge.

Use Commitizen-style commit subjects, for example `fix(editor): align shared walls`. Follow the checks in [CONTRIBUTING.md](CONTRIBUTING.md).

When committing for the repository owner, verify that `gh api user --jq .login` returns `datapagan1`. Use the owner's GitHub no-reply address for that account in the local checkout. Check both `git var GIT_AUTHOR_IDENT` and `git var GIT_COMMITTER_IDENT` before committing. Never rely on an unrelated machine identity.

Keep manual surveys and emulator tests independent of Google Play services. Only the optional AR walk uses the separate ARCore runtime.
