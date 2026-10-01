# Firmware ownership

`firmware/note-buddy` is ordinary source tracked by `personal-assistant`, not a submodule or nested Git checkout.
A single clone now includes the phone app and device firmware.
Run Git commands from the project root and make coordinated firmware/app changes in one branch or PR.

## Preserved history

The import merge has the previous `personal-assistant` head and firmware commit `9744b925617ba77d16d51bf7b51a46af83904b01` as parents.
The full reachable firmware history and MIT licence are preserved.
The original GitHub repository is not deleted; it retains historical releases, PRs and issue #7 for unfinished two-mode work.
New firmware issues and changes belong in `personal-assistant`.

On the migration machine only, the old Git metadata and stash are preserved at `.git/note-buddy-history.git`.
Inspect that stash from the project root with:

```sh
git --git-dir=.git/note-buddy-history.git stash list
```

The stash contains the original 24 tracked modifications and 13 untracked firmware files.
Their contents were verified identical to the baseline already included in the firmware merge.
Do not apply that old stash over the imported firmware; doing so would reintroduce obsolete versions of files.
Existing linked worktree metadata was repaired to point to the preserved Git directory.
The archive is local safety state, not another source checkout or a file to commit.

## Build and releases

The three firmware workflows live in the root `.github/workflows/` directory.
Their shell steps use `firmware/note-buddy` as the working directory.
Partition and uploaded-binary paths include that prefix where GitHub Actions requires workspace-relative paths.
Manual release builds use the same PSRAM configuration and NimBLE dependency as normal firmware builds.
Firmware rollback cancels firmware build/release runs only, not unrelated app jobs.

Newly built firmware checks `zeeshanhaque21/personal-assistant` for OTA releases.
Already flashed firmware still checks its original repository until updated by USB or the portal's manual OTA upload.
No release is published, device flashed, version bumped, or old release deleted by this migration.

Build from the project root:

```sh
arduino-cli compile \
  --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' \
  --build-property "build.custom_partitions=$PWD/firmware/note-buddy/note_buddy/partitions.csv" \
  --build-path build/firmware-monorepo \
  firmware/note-buddy/note_buddy
```

Build outputs, model weights and real credentials remain excluded from Git.
The checked-in `secrets.h` contains placeholders only.
The migration does not change capture, sleep, transfer or Android behavior.
