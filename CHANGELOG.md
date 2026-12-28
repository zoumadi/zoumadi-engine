# Changelog

All notable changes to this project are recorded here. The project follows semantic versioning; until 1.0 a minor
release may change what an earlier one did.

## [Unreleased]

## [0.5.0] - 2026-12-29

Timers: a timer event a path waits at, and a deadline on a service task and on a call, the time a constant or an
expression.

- An instance's record whose `callingInstance` or `calledInstance` is not an instance identity is a record not in
  its form: a decision treats it as any record it cannot read, and reads no record by that text. A command for the
  instance is refused `SYS_FOLD_UNPROCESSABLE` and the instance is Faulted, keeping its identity and workflow and no
  data, version, step or link. A decision that reads the record as the calling instance of another makes that other
  instance Faulted and leaves the record as it is. A cancel down a chain of calls ends at the instance, Terminated,
  and does not reach what it called, also when the record names that by an identity and its other link is not one,
  where 0.4.0 ended it. 0.4.0 read the record and took the text as an identity. An engine writes only identities
  there.
- A cancel cancels the open job of a called instance whose record could not be read, as it does that of every other
  instance it ends. 0.4.0 ended the instance and left its job `WAITING` or `IN_PROCESSING`, though given to no worker.
- The wire contract's description of an incident's `notAsked` names every case in which a calling instance is not
  asked, one that is not there among them. No record changes.
- The wire contract says that an instance whose record could not be read carries no version or step once it is
  Terminated either, as the engine writes it. No record changes.
- A load reads timer events: an `intermediateCatchEvent` in a path, and interrupting ones on a service task or a call,
  which are its deadlines. A version keeps them with its steps (`TIMER` with its `time`, `deadlines`). Each gives one
  `timeDuration` or one `timeDate`: a constant ISO 8601 text, or one whole `${...}`. A form the product does not run
  refuses the load with `VAL_BPMN_DIALECT_VIOLATION`, naming the event: a timer event that starts the workflow, is on
  another element, does not interrupt its step, gives no time or a repeating one (`timeCycle`), or a constant in
  another form, a date with no time zone among them; one with no path out or with more than one, or on a step with a
  path in; and a loop of gateways and timer events only. An expression outside the language is
  `VAL_EXPRESSION_UNSUPPORTED`.
- A load reads a workflow with a step that reaches an end event only by the path of an event on its boundary, such as
  a task asked again after a pause until the date its deadline gives. 0.4.0 refused one with an error event there, as
  not on a path from the start event to an end event.
- A step with a time starts with it: an instance stands Active at a timer event in its path with no job, and of a
  service task's or a call's deadlines the one due first runs. The instance's record carries it as `time`, with the
  event, the due moment and the start of the step, and each start has a record of its own under
  `rec.<part>.time.<instance>.<start>`, written as `RUNNING` and, once the step has ended in any way, as `ENDED`. An
  outside service may remove one that reads `ENDED`, and one of an instance that is `TERMINATED` whatever it reads:
  that of an instance whose record could not be read stays `RUNNING`. When a time is not usable the step does not
  start: the instance is Incident there with `BUS_TIMER_NO_VALUE`, which names the event as `timer`, its `expression`
  and the kind of value it gave, and a retry decides the step from its beginning.
- A new command of the engine's own, `cmd.<part>.time-passed.<engine>`, says that the time of one start of a step has
  come. At a timer event the instance goes on along the event's path; at a service task its job is `CANCELLED`,
  whatever its state, and the instance goes on along the deadline's path with its data as it was. At a restricted
  instance the time is noted (`come`) and its lift does the same. A command for a start the instance has left is refused
  `BUS_INVALID_STATE`.
- A job that is `CANCELLED`, by a cancel or by a deadline, carries no `incident`: an Incident job's ends with it. 0.4.0
  left it on the job's record. An instance a cancel ends keeps its own `incident`, as before; one that moves on by its
  step's deadline has none, the step having ended.
- The time of a call ends every instance below the call that has not ended, at any depth, as a cancel does, and copies
  nothing back. The instance stands Active at the deadline's event, its `step` the event's `id` and its call link
  removed, until a go on moves it along the event's path; a lift does when it was restricted in between. A chain longer
  than one batch is ended by a second go on. An instance below that is not ended yet is decided by its own state: its
  end copies nothing, and its error is not asked at the instance that has left the call, which the incident names as
  `notAsked`.
- The engine reads each part's time records with its jobs, through one reader of two filters, and asks for a step's
  time once its moment is there: within about a minute of the engine's clock reading it, also when the clock was set
  forward or the machine was suspended, later behind many that are due at once, and never
  before. An engine's credential needs the grants
  `cmd.*.time-passed.<engine>` and `$JS.API.CONSUMER.CREATE.PART_<p>`, and no longer the one that names
  `rec.<p>.job.>`.
- What a workflow's author allows for. A worker is not told that its job's step has met its deadline: it learns it when
  its report is refused, and what it did outside the product is not undone. A deadline whose date has passed comes due
  at once at every visit, so a path that leads from it back to its own step goes round without waiting, until an
  operator's cancel or a deadline of a call above ends it. A constant date whose time zone takes it past the year 9999
  is loaded, and an instance that reaches it is Incident there. No log line, metric or span says that a time came.
- A part that takes none of its commands, its commands' room full, no longer keeps an engine from asking for the wait
  times, work bounds and times of the other parts it holds. In 0.4.0 the engine read nothing new of any part while such
  a part was owed more commands than are tried in a second. Those of the other parts may still come late meanwhile,
  behind the commands already due.
- The client library's `Instance` gives the time of the step where the instance stands, `time()`: the timer event, the
  due moment and whether it came during a restriction. Its `Incident` gives the timer event of a time that is not
  usable, `timer()`. Each is the last component of its record: a program that builds an `Instance` or an `Incident`
  itself passes one more argument, and one that reads either by a record pattern names one more component when it is
  compiled again. A program compiled with 0.4.0's library that builds one fails when it runs, until it is changed.
- The wire contract, `docs/03_architecture/api/asyncapi.yaml`, names itself 0.5.0, the release that last changed it.
- An update from 0.4.0 starts on an emptied broker, as before 1.0.0 every update does: the records of an instance and
  of a workflow version have changed their form (an instance's `time`, an incident's `timer` and a `step` that may be a
  timer event's; a version's steps `TIMER` and their `time`, and `deadlines`), the time records are new, and the client
  and worker libraries are used with the engine of their own release.
- The image's NATS and Java are 0.4.0's: NATS 2.15.4, Temurin `21.0.13.1_2-jre-alpine`. The engine carries the
  libraries 0.4.0 carried.
- The image: built by `make package image`. Given the `COMMIT` and `SOURCE_DATE_EPOCH` this entry names, and with Maven
  run by JDK 25, which the engine JAR's manifest names beside the Java 21 it is compiled by, a clone of this release
  builds the release's image, named by the digest this entry gives, until Alpine publishes a fix of a package the image
  takes: `COMMIT=90a334b1`, `SOURCE_DATE_EPOCH=1798492696`,
  `sha256:e08c502c72a4b39d663924ad3cdf0de52b83e6308658533839d798a48c6c73c0`.

Where a workflow behaves differently from Camunda 7, and what this release does not yet run, are listed in the
architecture overview: [where it differs from Camunda 7](docs/ARCHITECTURE_OVERVIEW.md#where-it-differs-from-camunda-7)
and [not yet in this release](docs/ARCHITECTURE_OVERVIEW.md#not-yet-in-this-release).

## [0.4.0] - 2026-12-26

Paths for errors: error events on a service task and on a call, error end events, and a worker's business error with
data.

- A load reads the file's errors, error events on a service task or a call, and error end events, and a version keeps
  them with its steps (`catches`, `error`). A form of them the product does not run refuses the load with
  `VAL_BPMN_DIALECT_VIOLATION`, naming the element: an error event on another element, one that does not interrupt
  its step, a step's second error event for one code or its second that catches every code, an event that names no
  error of the file, an error end event whose error has no code, an error with an empty code or with `${` in its
  message, and an error event with no path out, with more than one, or with a path in.
- A done's output parameters are worked out in the order of the file, each on the outputs before it: an output that
  names an earlier output reads that output's value, where 0.3.0 read the worker's item of that name, or the
  instance's. The name of one of the task's inputs reads the worker's item of that name, or the input, as before.
- A worker's business error is asked first at the error events of its job's service task: the event with the error's
  code catches it, and otherwise the event that catches every code. The catch writes the worker's data into the
  instance, the code and the detail under the items the event names, then the task's output parameters, makes the job
  `ERROR_CAUGHT` with the error as its `error`, and moves the instance along the event's path; no try is spent. An
  output that gives no value leaves the incident `BUS_PARAMETER_NO_VALUE`, which keeps the error's code and detail; a
  catch that would take the instance over the instance limit refuses the business error with
  `VAL_VARIABLE_MAP_TOO_LARGE`. A business error's `data` is checked as a done's, whether an event catches or not.
  An `ERROR_CAUGHT` job is finished: it refuses every report and a cancel leaves it as it is.
- An error no event of its own step catches is asked at the call step that called its instance, then at the one that
  called that instance, and so on, 64 call steps at most, in the decision the error arises in. A catch there ends
  every instance below the call step, writes each passed call's `camunda:out` items upwards, then the code and the
  detail, and leaves the catching instance Active at the error event, its `step` the event's `id`; a go on moves it
  along the event's path, and a lift does when it was restricted in between. A calling instance that is Restricted,
  Faulted, ended, not there or past the 64th call step is not asked: the incident `BUS_UNHANDLED_BPMN_ERROR` names it
  as `notAsked`. A catch that would take an instance above the error's over the instance limit leaves the incident
  `VAL_VARIABLE_MAP_TOO_LARGE` where the error arose, and nothing is written.
- An instance that reaches an error end event stands at it, and the event's error is asked at the call steps above
  in that decision. With no catch the instance is Incident at the event, `BUS_UNHANDLED_BPMN_ERROR`, its incident
  carrying the error's code; a retry there asks the error again.
- The worker library's `Job.businessError(code, detail, data)` reports a business error with data, a JSON object's
  text as `done(data)`'s result is; `businessError(code, detail)` is unchanged. The client library's
  `Instance.Incident` gains `notAsked` as its last component, the calling instance an error's search did not ask: a
  program that builds an `Incident` itself passes one more argument.
- The wire contract, `docs/03_architecture/api/asyncapi.yaml`, names itself 0.4.0, the release that last changed it.
- An update from 0.3.0 starts on an emptied broker, as before 1.0.0 every update does: the records of an instance, of
  a job and of a workflow version have changed their form (an incident's `notAsked` and a `step` that may be an error
  event's; the state `ERROR_CAUGHT` and a job's `error`; a version's `catches` and `error`), and the client and worker
  libraries are used with the engine of their own release.
- The image's NATS and Java are 0.3.0's: NATS 2.15.4, Temurin `21.0.13.1_2-jre-alpine`. The engine carries the
  libraries 0.3.0 carried.
- The image: built by `make package image`. Given the `COMMIT` and `SOURCE_DATE_EPOCH` this entry names, a clone of
  this release builds the release's image, named by the digest this entry gives, until Alpine publishes a fix of a
  package the image takes: `COMMIT=8328739d`, `SOURCE_DATE_EPOCH=1798230931`,
  `sha256:04f66323cf63c773d236b240487f2c98f167189e7e3795494e0b897b0de7472f`.

Where a workflow behaves differently from Camunda 7, and what this release does not yet run, are listed in the
architecture overview: [where it differs from Camunda 7](docs/ARCHITECTURE_OVERVIEW.md#where-it-differs-from-camunda-7)
and [not yet in this release](docs/ARCHITECTURE_OVERVIEW.md#not-yet-in-this-release).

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
