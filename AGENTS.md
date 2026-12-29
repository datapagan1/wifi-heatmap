Use a feature branch and a pull request for every change. The repository owner reviews and merges PRs. Do not push to main or enable auto-merge.

Use Commitizen-style commit subjects, for example `fix(editor): align shared walls`. Follow the checks in [CONTRIBUTING.md](CONTRIBUTING.md).

Before committing, verify that `gh api user --jq .login` returns `datapagan1` (the repository owner) or `georgiohyde007` (the account connected to Claude). Use the GitHub no-reply address of the account it returns in the local checkout. Never commit as one account while signed in as the other. Check both `git var GIT_AUTHOR_IDENT` and `git var GIT_COMMITTER_IDENT` before committing. Never rely on an unrelated machine identity.

Keep manual surveys and emulator tests independent of Google Play services. Only the optional AR walk uses the separate ARCore runtime.
