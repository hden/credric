# Credric

An embeddable relationship-based authorization library for multi-tenant applications.

## Contributor checks

Install Babashka, clj-kondo, and Node.js 24. Run `npm ci --ignore-scripts` to install the pinned formatter.

- `bb script/lint.clj` runs clj-kondo and Standard Clojure Style.
- `bb script/lint.clj fix` formats Clojure and EDN files.
- `git config core.hooksPath .githooks` enables the hooks. Pre-commit lints. Pre-push also runs the project checks when available.
