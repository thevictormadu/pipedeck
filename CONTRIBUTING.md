# Contributing to PipeDeck

Thanks for helping improve PipeDeck. Bug reports, small fixes, docs improvements and well scoped features are all welcome.

## Before you start

- Search existing issues first. For a larger change, open an issue before writing code so we can agree the shape of it.
- Keep pull requests focused. One change per pull request is easier to review and merge.
- This project is maintained by Victor Madu on a best effort basis. There is no support SLA.

## Development setup

You need JDK 25 and Git.

```bash
git clone https://github.com/thevictormadu/pipedeck.git
cd pipedeck
./gradlew test
./gradlew buildPlugin
./gradlew verifyPlugin
./gradlew runIde
```

`runIde` opens a sandbox IDE with the plugin installed for manual testing.

## Pull requests

- Branch from `main`. Do not commit directly to `main`.
- Add or update tests for behaviour changes.
- Run `./gradlew test buildPlugin verifyPlugin` before opening the pull request.
- Explain what changed, why, and how you tested it. Screenshots or a short recording help for UI changes.
- Do not include real Concourse credentials, team names, pipeline secrets or private build logs in issues, tests, screenshots or fixtures. Use demo data.
- AI assisted contributions are welcome, but you must understand the change and be able to explain and defend it in review.
- Sign off your commits if you can: `git commit -s`. This certifies you have the right to submit the work under the project licence. There is no CLA.

## Licence and name

Code contributions are accepted under the MIT licence in this repository. The MIT licence covers the code, not the PipeDeck name, logo, plugin ID or JetBrains Marketplace listing. If you fork and publish your own build, rename the plugin and use your own plugin ID.

## Code of conduct and security

Please follow [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md), not in a public issue.
