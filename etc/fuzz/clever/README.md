# The fuzzing as a Clever Cloud task

State on 2026-12-31 (Vidocq/vidocq#271): tried by hand, all the targets pass, no schedule yet. `fuzz-nightly.yml` keeps
fuzzing every night until both have run side by side for a week.

A Clever Cloud task starts a virtual machine, runs the image of this folder and stops the machine. `task.sh` clones the
monorepo, runs `etc/fuzz/run.sh`, and keeps what it found in a Cellar bucket:

| Object | Content | Public? |
|---|---|---|
| `corpus.tar.gz` | the corpus, restored at the next run | no |
| `runs/<date>/run.tar.gz` | the full logs, the crashing inputs | **never before the fix** |
| `runs/<date>/summary.json` | the commit, each target, its result and its duration | yes, it can feed a report |

The log of the task names targets and results only.

## Create it

In an empty folder that holds a copy of `Dockerfile` and `task.sh`, committed in a Git repository of its own (Clever
Cloud deploys a Git repository; the monorepo is cloned by the task, not sent):

```bash
clever create --type docker fuzz-task --alias fuzz --org <organisation> --region par --task fuzz
clever scale --alias fuzz --flavor L --instances 1 --build-flavor disabled
clever addon create cellar-addon fuzz-findings --org <organisation> --region par --link fuzz
clever env set --alias fuzz FUZZ_BUCKET <a bucket name nobody uses>
clever env set --alias fuzz FUZZ_SECONDS 3600
clever deploy --alias fuzz
```

`clever addon create` prints the credentials of the storage: keep its output out of any log. The variables of the task
are described at the top of `task.sh`.

## Run it again

`clever restart --alias fuzz` fuzzes the current state of `FUZZ_REF`. `clever stop --alias fuzz` stops a run.

## When a package is renamed

Jazzer files the corpus under the full name of the test class: after a rename, the old inputs are no longer read, without
a message. Move the directories inside `corpus.tar.gz` (`corpus/<module>/<package.Class>/`) to the new names.
