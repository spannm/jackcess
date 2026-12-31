# Contributing to Jackcess

Thanks for your interest in improving Jackcess! Contributions of any size are welcome.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/bug-dark.svg"><img src=".github/icons/bug.svg" height="20" alt=""></picture> Reporting Bugs

Before opening an issue, please check whether it has already been reported.
A good bug report includes:

- The Jackcess version and Java version in use
- The Access file format (`.mdb` / `.accdb`) and version (2000, 2003, 2007, ...)
- A minimal code snippet that reproduces the problem
- The full stack trace
- If possible, a minimal sample database that triggers the issue (with any sensitive data removed)

Reports without a way to reproduce the problem are much harder to act on and may be closed if no reproduction can be provided.

For security vulnerabilities, please follow [SECURITY.md](SECURITY.md) instead of opening a public issue.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/tool-dark.svg"><img src=".github/icons/tool.svg" height="20" alt=""></picture> Development Setup

- Java 21 or higher to build; the produced bytecode still targets Java 8
- Maven (a wrapper is included: `./mvnw`)

```bash
./mvnw verify
```

This runs the build, unit tests, and static analysis (Checkstyle, PMD). Please make sure it passes locally before opening a pull request. The same checks run in CI.

The build also checks the source layout against `build/eclipse-formatter.xml`. If it complains, run `./mvnw formatter:format`. Eclipse can import the profile directly.

Commits that only rename or reformat code are listed in `.git-blame-ignore-revs`. GitHub skips them in its blame view; to do the same locally, run this once per clone:

```bash
git config blame.ignoreRevsFile .git-blame-ignore-revs
```

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/code-dark.svg"><img src=".github/icons/code.svg" height="20" alt=""></picture> Making Changes

- Keep pull requests focused on a single change; unrelated cleanups make review harder.
- Add or update unit tests (JUnit 5) for any behavioral change.
- Follow the existing code style; Checkstyle/PMD will flag most deviations automatically.
- Write commit messages in [Conventional Commits](https://www.conventionalcommits.org/) style (`fix:`, `feat:`, `docs:`, `build:`, `refactor:`, `test:`, ...), matching the existing commit history.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/git-pull-request-dark.svg"><img src=".github/icons/git-pull-request.svg" height="20" alt=""></picture> Submitting a Pull Request

1. Fork the repository and create a branch from `master`.
2. Make your changes, including tests.
3. Ensure `./mvnw verify` passes.
4. Open a pull request describing the change and, if applicable, the issue it fixes.

CI must pass before a pull request can be merged. Feel free to ask questions in the PR if anything about the process is unclear.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/scale-dark.svg"><img src=".github/icons/scale.svg" height="20" alt=""></picture> License

By contributing, you agree that your contributions will be licensed under the Apache License, Version 2.0, the same license that covers this project.
