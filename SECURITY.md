# Security Policy

## Supported versions

Only the most recent release receives fixes. There are no long-term support branches.

## Reporting a vulnerability

**Do not open a public issue.**

Use GitHub's private vulnerability reporting:
[**Report a vulnerability**](https://github.com/zoumadi/zoumadi-engine/security/advisories/new).
The report stays private between you and the maintainers until a fix is published.

Useful things to include, roughly in order of how much they help:

- The release (image tag or commit) and the affected component: the engine, the client library, the worker library
  or the image
- What an attacker gains: the impact matters more than the mechanism
- A reproduction: a failing test, or the exact commands sent on the broker. Strip credentials, real workflow data
  and real instance data before attaching anything
- The relevant settings (the engine's `ZOUMADI_*` settings, the NATS server's configuration), credentials removed

You will get an acknowledgement, and an honest estimate rather than a promised deadline. If a report turns out to be
a plain bug rather than a vulnerability, you will be told so and asked to move it to a public issue.

## Scope

In scope: anything in this repository that lets an attacker

- have a command decided as if another client had sent it, or decided at all when the broker's grants should have
  kept it from the engine
- read or change an instance, a job or a workflow version that their grants should keep from them, through the
  engine or the libraries
- stop the engine deciding a part's commands, crash it or exhaust its memory with a command, a workflow file or a
  record the broker accepted within the limits the deployment set
- have the engine or a library leak a credential or instance data into its logs, metrics or spans

Out of scope, because the product does not claim to handle them:

- **The broker's configuration.** Who may connect, with which credential, under TLS or not, and which subjects each
  client may publish and read are the NATS server's settings, which the deployment gives; the engine relies on them.
  A deployment that grants a client more than its role needs gives that client what it was granted.
- **The metrics endpoint** (`ZOUMADI_METRICS_PORT`, 9464 by default) answers whoever reaches it; the deployment's
  network decides who does.
- **What a workflow or a worker does.** The engine carries instance data without reading its values; what a worker
  does with the data of its jobs is the worker's.
- Weaknesses of NATS itself, which are reported to the NATS project.
