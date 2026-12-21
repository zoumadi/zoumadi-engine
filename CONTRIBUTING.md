# Contributing

Thanks for considering a contribution.

## How this repository is published

Development happens in a private repository; this one is published as a full-tree snapshot per release. That is why
the history here is short and its commits do not correspond one-to-one with the work that produced them.

It does not change how you contribute. Open issues and pull requests here as normal; they are read and answered
here. An accepted change is applied upstream and appears in the next published snapshot, credited in `CHANGELOG.md`.
Your commit will not appear verbatim in this repository's history, so if attribution matters to you, say so in the
pull request and it will be recorded in the changelog entry.

## Where a change belongs

- `engine/`: the engine program (BUSL-1.1).
- `client/` and `worker/`: the client and worker libraries (Apache-2.0).
- `docs/03_architecture/api/asyncapi.yaml`: the wire contract, every command and record on the broker
  (Apache-2.0). A change to a record or a command starts here, and the engine and the libraries follow it in the
  same change; their tests read the contract.
- `docs/04_design/api/*.signature`: the libraries' public API (Apache-2.0); a change to it is a change of these files.
- `deploy/image/`: the image, one NATS server and the engine beside it.

## Building and testing

Java 21 and Docker (the tests start NATS servers in containers):

```bash
make verify           # the libraries and the engine, with their tests
make check-licenses   # every source file's licence header and every dependency's licence
make package image    # the engine's JAR and its libraries, then the image zoumadi:dev
```

A build of a commit gives the same image on Docker's containerd image store, from a fresh clone of the commit, with
Maven run by the same JDK release (the JARs' manifests name it), until Alpine publishes a fix of a package the image
takes, since the build takes the packages' fixed releases; on the classic image store `make image` warns that it does
not.

## Pull requests

Open an issue first for anything beyond a small fix, so the approach can be agreed before you spend time on it.

- Keep the change focused; unrelated cleanups make review harder
- Add or update tests for behaviour changes; a change to the wire contract needs the contract and the tests that read
  it changed together
- Match the style of the code you are editing rather than introducing a new one
- Write comments in English, and only where they explain something the code cannot say itself
- New files start with the licence header of their directory (`BUSL-1.1` under `engine/`, `Apache-2.0` under
  `client/`, `worker/` and `reactor/`); `make check-licenses` checks it
- A new dependency needs a licence `make check-licenses` allows: for the libraries a permissive one, for the engine
  one that allows the Business Source License, a commercial licence and AGPL-3.0-only, so no GPL, LGPL or AGPL
  dependency. A library whose jar holds another project's code needs that project's licence stated in
  `scripts/check-licenses.sh`, for that library alone; `cibseven-juel` is the one there is
- Update `CHANGELOG.md` under `## [Unreleased]` for anything user-visible
- Accept the [contributor licence agreement](CLA.md) when the bot asks, once, on your first pull request

Never attach workflow data, instance data or logs from a real deployment, or credentials of any kind.

## Reporting bugs

Open an issue with the release or commit, what you did, what you expected and what happened. Security
vulnerabilities do **not** belong in a public issue: see [SECURITY.md](SECURITY.md).

## Licence and contributor agreement

The engine is released under the [Business Source License 1.1](LICENSE) (BUSL-1.1), each version passing to the
[GNU Affero General Public License v3.0 only](LICENSE-AGPL-3.0) four years after it is published; the client and
worker libraries, the wire contract and the API signatures under the Apache License 2.0, each directory with its
own LICENSE. Every contribution is published under the licence of the directory it changes.

Before a contribution can be merged you also have to accept the
[3eAI Labs Contributor Licence Agreement](CLA.md). You keep the copyright in what you write; the agreement grants
3eAI Labs the right to distribute your contribution, including under licence terms other than the Business Source License: 3eAI Labs
also offers the engine under a commercial licence. Read section 2 before accepting.

Accepting takes one pull request comment. A bot asks for it on your first pull request:

```
I have read the CLA Document and I hereby sign the CLA
```

You do this once. Without it the pull request status check stays red and the contribution cannot be merged.

If you are contributing in the course of your employment, say so in the pull request: see section 4.2 of the
agreement.
