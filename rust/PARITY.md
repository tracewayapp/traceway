# Controller and CLI coverage

Run `./check.sh --report` in the Rust workspace to regenerate this file. The reference is the Go checkout in the same worktree. The separate LogQL branch is outside this inventory.

The lists below report any missing successful controller calls or command names. The controller checks use direct calls to the two SQLite servers. The CLI inventory compares visible leaf commands. The separate cli_positive.py suite requires a successful workflow for each command in both editions. These inventories do not enumerate all payloads, permissions, side effects or error cases. Root handlers, workers and embedded APIs need separate coverage.

## HTTP calls without a shared success (0)

None.

## traceway commands missing from Rust help (0)

None.

## traceway-write commands missing from Rust help (0)

None.
