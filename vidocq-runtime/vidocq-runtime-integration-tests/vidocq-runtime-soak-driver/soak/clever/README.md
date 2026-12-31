# The soak as a Clever Cloud task

A Clever Cloud task starts a virtual machine, runs the image of this folder and stops the machine. `task.sh` clones the
monorepo, builds the two images of the soak and runs `../run.sh` unchanged: same containers, same memory limits as on
any other host. It is started by hand, with 12 hours before a release; nothing schedules it.

| Object of the Cellar bucket | Content | Public? |
|---|---|---|
| `runs/<date>/summary.json` | the commit, the duration, the verdict | yes, it can feed a report |
| `runs/<date>/results/` | the series, the verdict, the logs, copied every 30 minutes too | no: a log may hold a stack trace |

The machine is not `macuntu`: compare a run with earlier runs of the same machine size only.

## Create it

In an empty folder that holds a copy of `Dockerfile` and `task.sh`, committed in a Git repository of its own (Clever
Cloud deploys a Git repository; the monorepo is cloned by the task, not sent):

```bash
clever create --type docker soak-task --alias soak --org <organisation> --region par --task soak
clever scale --alias soak --flavor XL --instances 1 --build-flavor disabled
clever addon create cellar-addon soak-results --org <organisation> --region par --link soak
clever env set --alias soak SOAK_BUCKET <a bucket name nobody uses>
clever env set --alias soak CC_MOUNT_DOCKER_SOCKET true
clever deploy --alias soak
```

`clever addon create` prints the credentials of the storage: keep its output out of any log. The variables of the task
are described at the top of `task.sh`.

## Before a release

```bash
clever env set --alias soak SOAK_REF <branch or tag>
clever env set --alias soak SOAK_DURATION PT12H
clever env set --alias soak SOAK_RELEASE true
clever restart --alias soak
```

`clever stop --alias soak` stops a run; what it measured so far is kept.
