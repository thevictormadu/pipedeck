# PipeDeck (Phase 1A preview)

Read-only CI/CD monitor for JetBrains IDEs. Currently runs on **synthetic demo data only**; no network, CLI or credentials are used.

## Run in a sandbox IDE (Rider)
```
cd pipedeck
./gradlew runIde
```
Then open any project, and open the **PipeDeck** tool window (right stripe). Use `-Ppipedeck.ideDir="/path/to/IDE.app"` to target another IDE.

## Build / test
```
./gradlew test buildPlugin verifyPlugin
```
Requires JDK 25 and a local Rider at `/Applications/Rider.app` (or `-Ppipedeck.ideDir=`). See `docs/` for progress, compatibility, decisions, testing and the full spec.
