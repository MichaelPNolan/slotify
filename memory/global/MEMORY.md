# Global memory
_Cross-project rules and preferences that apply to every project._

## Rules

- **Never delete git branches**: The whole point of versions and branches is to preserve history. Never delete local or remote branches without explicit user confirmation. When renaming a version branch, create the new one and leave the old one intact.
- **Push is always the user's job**: When the user authorizes writing commits, commit locally — **do not `git push`**. User: "you can write the commits but always leave the push to me" (Innova, 2026-11-16). Still never commit without some form of permission.
- **Stepwise development for non-trivial features.** Break work into small, testable steps; build/verify after each step. No large unverified leaps.
- **Never revert and then re-apply the same changes.** If the user rejects a change, find a genuinely different approach.
- **Reintroducing a fixed bug is a reversion, not a refactor.** Before “simplifying” or retuning a previously fixed loop/sync, re-read project memory for that fix; the user will treat a comeback of the old failure as deliberate sabotage (Slotify window shrink, 2026-11-27).
- **Fix syntax errors by fixing indentation, not by deleting code.**
- **Branch names: version numbers only** (e.g. 0.2.3).
