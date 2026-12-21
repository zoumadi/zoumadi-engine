# Changelog

All notable changes to this project are recorded here. The project follows semantic versioning; until 1.0 a minor
release may change what an earlier one did.

## [Unreleased]

## [0.3.0] - 2026-12-21

Exclusive gateways with conditions, a service task's input and output parameters, and a job that names its workflow
and version.

- A load reads exclusive gateways, their conditions and default paths, several end events, paths that join or lead back,
  and a service task's input and output parameters. A condition or a parameter outside the expression language refuses
  the load with `VAL_EXPRESSION_UNSUPPORTED`, and a loop of gateways only with `VAL_BPMN_DIALECT_VIOLATION`.
- An instance takes the path of an exclusive gateway's first true condition, in the order of the file, or its default
  path. A condition that gives no true or false makes the instance Incident at the gateway, `BUS_CONDITION_NO_VALUE`;
  no path left does so too, `BUS_NO_PATH`. A retry works the conditions out again.
- A job's data is its instance's with its service task's inputs over it; a done writes the result but the items named
  as an input, then the outputs. One that gives no value is an incident, `BUS_PARAMETER_NO_VALUE`.
- A name in an expression is an identifier, as in Camunda 7's expression language: a data item whose name is not one,
  such as `order-id`, is carried, and cannot be named in a condition or a parameter. `${order-id}` reads as a
  subtraction and refuses the load as arithmetic.
- A job record names its workflow and version.
- The type `Null`, a null with no type, is carried. A value not in its type's form is refused with
  `VAL_VARIABLE_TYPE_UNSUPPORTED`, where 0.2.0 carried it unread.
- The worker library: `Job.workflow()` and `Job.version()`. The client library: an instance's incident gives its `path`,
  `input`, `output` and `expression`; its record `Instance.Incident` has these four components more, so a program that
  constructs one, or reads it by a record pattern, is changed.
- The worker library: `ZoumadiWorker.serve` waits, logs and asks again while the broker cannot answer the creation of
  the type's shared consumer yet (the request not answered, or refused with `10008` or without a code), where it threw
  the client's exception. A refusal with any other code is still thrown. A creation the worker's grant does not allow
  is not answered either: `serve` asks again until the worker is closed, and the connection's error listener is told
  of the violation.
- The wire contract, `docs/03_architecture/api/asyncapi.yaml`, names itself 0.3.0, the release that last changed it.
- An update from 0.2.0 starts on an emptied broker, as before 1.0.0 every update does: the records of a job, of an
  instance's incident and of a workflow version have changed their form, and the client and worker libraries are used
  with the engine of their own release.
- The image's NATS: 2.15.4, from 2.15.3. Its Java: Temurin `21.0.13.1_2-jre-alpine`, from `21.0.10_7-jre-alpine`.
- The engine carries one more library, CIBSeven's expression parser, `cibseven-juel` 2.2.0, under Apache-2.0. Its jar
  holds the Jakarta Expression Language API 4.0.0, under `EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0`; the image
  holds the texts of both, and `/usr/share/licenses/third-party/THIRD-PARTY.txt` names them.
- The image: built by `make package image`. Given the `COMMIT` and `SOURCE_DATE_EPOCH` this entry names, a clone of
  this release builds the release's image, named by the digest this entry gives, until Alpine publishes a fix of a
  package the image takes: `COMMIT=38046db6`, `SOURCE_DATE_EPOCH=1797790562`,
  `sha256:8bdcb8ef0a502d1bdd7095bf5f415871f8627657db01085e01b82f47dd3bd3d9`.

Where a workflow behaves differently from Camunda 7, and what this release does not yet run, are listed in the
architecture overview: [where it differs from Camunda 7](docs/ARCHITECTURE_OVERVIEW.md#where-it-differs-from-camunda-7)
and [not yet in this release](docs/ARCHITECTURE_OVERVIEW.md#not-yet-in-this-release).

## [0.2.0] - 2026-11-29

A change of licence; the engine, the libraries and the wire contract are 0.1.0's.

- Licences: the engine under the Business Source License 1.1 with no Additional Use Grant: you may use it other than
  in production, such as for development, testing and evaluation; every production use needs a commercial licence
  from 3eAI Labs Ltd; each version is AGPL-3.0-only four years after it is published. The libraries, the wire
  contract and the API signatures under Apache-2.0, as in 0.1.0.
- No other change from 0.1.0. An update from 0.1.0 starts on an emptied broker, as before 1.0.0 every update does;
  0.1.0's known limits, its NATS release (2.15.3) and its Java version (21) hold for 0.2.0.
- The image: built by `make package image`. Given the `COMMIT` and `SOURCE_DATE_EPOCH` this entry names, a clone of
  this release builds the release's image, named by the digest this entry gives, until Alpine publishes a fix of a
  package the image takes: `COMMIT=8ac45689`, `SOURCE_DATE_EPOCH=1795477247`,
  `sha256:06b3fc80452155f8e97f828da222e2381a964fa0a7b5c30cbf4448c15d0a8f3d`.

Where a workflow behaves differently from Camunda 7, and what this release does not yet run, are listed in the
architecture overview: [where it differs from Camunda 7](docs/ARCHITECTURE_OVERVIEW.md#where-it-differs-from-camunda-7)
and [not yet in this release](docs/ARCHITECTURE_OVERVIEW.md#not-yet-in-this-release).

## [0.1.0] - 2026-11-21

The first public release.

- The engine program: commands decided one at a time per part, each decision one batch written to the broker,
  conditional on the part's head; the engine beside each part's leader holds the part, and the engine beside the new
  leader takes it over when an engine or a server stops.
- Workflows of external service tasks and call activities, in a line from the start event to the end event, loaded
  whole or refused whole, versioned by content.
- Jobs with retry cycles, work bounds, incidents and business errors; retry, restrict, lift and cancel of instances.
- The client and worker libraries, each with its public API pinned by its signature file.
- The wire contract, `docs/03_architecture/api/asyncapi.yaml`.
- The image: one NATS server and the engine beside it, built by `make package image`. Given the `COMMIT` and
  `SOURCE_DATE_EPOCH` this entry names, a clone of this release builds the release's image, named by the digest this
  entry gives, until Alpine publishes a fix of a package the image takes:
  `COMMIT=56b2d70a`, `SOURCE_DATE_EPOCH=1795225420`,
  `sha256:9a0f8df7f94559bd5c91a28966d97e5507921aa646ae7f65331f23ba08a69738`.
- Licences: the engine under the Business Source License 1.1: production use for your own purposes is free, offering
  it to others as a hosted or managed workflow service needs a commercial licence, and each version is
  AGPL-3.0-only four years after it is published. The libraries, the wire contract and the API signatures under
  Apache-2.0.

Where a workflow behaves differently from Camunda 7, and what this release does not yet run, are listed in the
architecture overview: [where it differs from Camunda 7](docs/ARCHITECTURE_OVERVIEW.md#where-it-differs-from-camunda-7)
and [not yet in this release](docs/ARCHITECTURE_OVERVIEW.md#not-yet-in-this-release). The settings and their defaults
are in its [settings](docs/ARCHITECTURE_OVERVIEW.md#settings) table; the image carries NATS 2.15.3, and the libraries
are built for Java 21.

Known limits:

- Before 1.0.0 an update starts on an emptied broker: the records of the earlier release are removed, and the client
  and worker libraries are used with the engine of their own release.
- A NATS server cut off from the others may name itself a part's leader until it steps down, once it has heard from no
  other server for 10 seconds, checked every 10 seconds; a client reading through it may read a stale value then.
  The engine beside it stores nothing in that window, since every write is conditional on the part's head.
- A record not yet written to disk is lost when every server holding most of its copies stops at once, as in a power
  cut; the system is then restored from a backup.
- After a restore, instance and job identities given after the backup was taken may be given again.
- Calls have no depth limit: a workflow that calls itself with no step that stops it can fill the broker.
- The metrics endpoint answers an unknown `debug` parameter with a one-line 500; keep it inside your network.
- No penetration test has been run yet; one is run before the first release reaches a customer.
