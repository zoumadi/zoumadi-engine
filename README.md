# Zoumadi Engine

A BPMN execution engine built on NATS JetStream, with no relational database. The broker holds every record: the
commands still to be decided, the live state of instances and jobs, workflow versions, command outcomes and the
engine's own records. The engine program decides the commands in order and writes what follows from each; workers,
callers and operators are programs of their own that send commands through the broker with the client and worker
libraries. The engine reads Camunda 7 BPMN with the CIBSeven model library and runs it unmodified, within the subset
it supports.

This is a pre-release, 0.5.0. The engine runs workflows of external service tasks (`camunda:type="external"` with a
`camunda:topic`), with their input and output parameters, call activities, exclusive gateways, whose conditions
choose a path, the paths of errors, error events on a service task or a call and error end events, and timers, timer
events in a path and deadlines on a service task or a call, from the start event to an end event; a workflow file with
anything else is refused when it is loaded, naming the element and what to change. No Maven artifact or container
image is published: build them from this repository.

See [the architecture overview](docs/ARCHITECTURE_OVERVIEW.md) for how the engine, the broker and the libraries work
together, and [the wire contract](docs/03_architecture/api/asyncapi.yaml) for every command and record on the broker.

## Build and test

Java 21 (Temurin, registered as a Maven toolchain with version `21` and vendor `temurin` in `~/.m2/toolchains.xml`),
Maven and Docker. The tests start disposable NATS servers in containers; they use no shared deployment.

```sh
git clone https://github.com/zoumadi/zoumadi-engine.git
cd zoumadi-engine
make verify           # the client and worker libraries and the engine program, with their tests
make check-licenses   # every source file's licence header and every third-party dependency's licence
```

`make verify` also scans the compiled code with SpotBugs and FindSecBugs, failing on a finding
`reactor/spotbugs-exclude.xml` does not state, and checks each module's line coverage (at least 80%) and the
libraries' javadoc.

The build is a Maven reactor, `reactor/pom.xml` (selected by `.mvn/maven.config`):

| Module | Artifact | What it is |
|---|---|---|
| `client/` | `com.3eai:zoumadi-client` | The client library: callers send starts, operators loads, retries, restrictions, lifts and cancels, and each reads its outcomes and the instances it may read |
| `worker/` | `com.3eai:zoumadi-worker` | The worker library: worker programs take the jobs of the types they serve and report them; it depends on the client library |
| `engine/` | `com.3eai:zoumadi-engine` | The engine program; it depends on neither library |

Each library's public API is its signature file under `docs/04_design/api/`; a change to the API changes that file
in the same commit. Applications build and install the libraries locally (`mvn install`).

## The image

The image is one NATS server and the engine program beside it, which start and stop together:

```sh
make package image IMAGE=zoumadi:0.5.0
```

Built from a fresh clone of a commit, on Docker's containerd image store and with Maven run by the same JDK release,
which a release's changelog entry names from 0.5.0 on, the image is the same however often it is built: its bases are
named by digest, the engine names the commit it was built from (`COMMIT`), and the files it copies and makes carry one
time (`SOURCE_DATE_EPOCH`). Both default to the clone's own commit and its time. A release's image is built with the
values its changelog entry names, and then has the digest the entry gives, the image's id as `docker image inspect -f
'{{.Id}}' zoumadi:<release>` prints it:

```sh
make package image COMMIT=<commit> SOURCE_DATE_EPOCH=<time> IMAGE=zoumadi:<release>
```

Only the Alpine packages, which the image takes at their fixed releases, change from one build to the next when
Alpine publishes a fix.

The deployment gives the NATS server its settings (routes, TLS, accounts, storage) as it would to any NATS server, in
the file `ZOUMADI_NATS_CONFIG` names, and the engine its settings as `ZOUMADI_*` environment variables; the overview
lists them. `ZOUMADI_START=broker-only` starts the server alone. The image carries the licences and notices of the NATS
server and of every library it ships under `/usr/share/licenses/`.

## Contributing and security

See [CONTRIBUTING.md](CONTRIBUTING.md); contributions are accepted under the [3eAI Labs CLA](CLA.md). Report
vulnerabilities privately, as [SECURITY.md](SECURITY.md) says.

## Licence

- The engine program, every file outside the directories below but the licence texts, the code of conduct and the
  third parties' texts: the [Business Source License 1.1](LICENSE). You may use it other than in production, such as
  for development, testing and evaluation; every production use needs a commercial licence from 3eAI Labs Ltd. Four
  years after each version is published, that version is licensed under the
  [GNU Affero General Public License v3.0 only](LICENSE-AGPL-3.0).
- The client and worker libraries (`client/`, `worker/`), the build they share (`reactor/`), the wire contract
  (`docs/03_architecture/api/`) and the API signatures (`docs/04_design/api/`): the Apache License 2.0, each directory
  with its own LICENSE.

See [NOTICE](NOTICE). Nothing in the product checks a licence at run time.
