# Known bugs

## Pending restore can target a different backup after slot rotation

- Issue: https://github.com/judamar/quickbackup-fabric/issues/1
- Severity: high
- Affected version: 1.0.0
- Status: fixed in the pending-restore pull request; not released yet.

**Impact.** `/qb back N` remembered only the slot number. A backup (manual or scheduled) between `/qb back` and
`/qb confirm` shifts the slots, so confirming could restore a different backup than the one shown, replacing the live
world (the old one stays in `qb_multi/overwrite/` until the next restore).

**Cause.** `back()` stored only `pendingSlot` and its expiry; `confirm()` only checked that the slot existed.

**Reproduction.** `make A`, `make B`, `back 2`, `make C`, `confirm` within 60 s: the countdown started for slot 2,
which was no longer A. Abort the countdown when reproducing.

**Workaround (before the fix).** After any backup that ran following `/qb back`, check `/qb list` and run `/qb back` again.

**Fix.** Starting a backup cancels the pending restore and tells the players to run `/qb back` again. If the backup
then fails, the restore stays cancelled (the safe choice). An expired pending restore is cleared without a message.
`/qb reload` does not clear it: if `backup_path` changes, the number can point to another backup (not reproduced, not
covered by this fix).

**Regression test.** `python3 tests/e2e.py pending` (manual and scheduled backup between `back` and `confirm`).
