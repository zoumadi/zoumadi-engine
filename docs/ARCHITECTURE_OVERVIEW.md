# Architecture overview

Zoumadi runs Camunda 7 BPMN workflows with NATS JetStream as the only store. This page is the public summary of how
it works; the maintainers' design documents are kept in their internal repository.

## The pieces

- **The broker**, a NATS JetStream cluster, holds every record of the product. There is no relational database and
  no transaction of the engine's own: what is not on the broker does not exist.
- **The engine program** runs one beside each NATS server, in the same image, and the two start and stop together.
- **The client library** is used by callers, which start instances and read their outcomes, and by operators, which
  load workflows and retry, restrict, lift or cancel instances.
- **The worker library** is used by worker programs, which take the jobs of the job types they serve, say that the
  work is still going on, and report it done, failed or ended in a business error.

Callers, operators and workers never talk to the engine: each writes commands to the broker and reads records from
it, under the grants the broker's accounts give it.

## Parts, commands and decisions

The work is split into a fixed number of **parts** (`ZOUMADI_PARTS`). Each part has a stream of commands and a
stream of records. A command is written to its part's commands; the position the broker gives it is its identity,
and the outcome of its decision is kept under its sender and position, where only its sender reads it.

One **part processor** decides a part's commands, one at a time, in the order of their positions. A decision reads
what the command names, checks it, and writes what follows from it in one batch: the instances and jobs it changes,
the jobs it makes Waiting, the command's outcome and, last, the part's head. Each write of the head is conditional on
the head the writer last read or wrote, so a part processor that no longer holds the part cannot change it. A
decision's identity is the position of the command it decided, which makes a command sent again take effect at most
once.

A job made Waiting is also written to the channel of its job type, where a worker takes it through the type's shared
consumer. The time keeper of the engine that holds a part writes the commands that time makes due: a job whose wait
before its next try has passed, a job whose work bound has passed while it was In processing, and an instance whose
timer event or deadline has come. Each start of a step with a time has a small record of its own for this, written in
the same batch as the instance, unless the step ends in the decision that starts it; the record ends with the step,
and an outside service removes it then. The record of an instance whose own record could not be read still says that
it runs; it is finished once that instance is Terminated. A time is read on the clock of the machine whose engine
holds the part, so a deployment keeps its servers' clocks in step: when they differ, a time that is read on another
machine after a takeover comes early or late by the difference.

## Where parts run

Each part's streams have a leader among the NATS servers, which the broker chooses. **The engine beside a part's
leader holds the part**: it learns from the broker's state which parts its server leads, starts a part processor for
each, and stops one when another server becomes the leader. When an engine or its server stops, the broker elects new
leaders, and the engines beside them take the parts over; a takeover reads the part's head and goes on from the last
command decided. The number of copies of each stream (`ZOUMADI_REPLICAS`) is the deployment's choice.

## Workflows

An operator loads one or more workflow files in one command, which part one decides: carried out whole or refused
whole. The workflow reader reads each file with CIBSeven's BPMN model library and keeps it in its own form; a version
is created when a file's content differs from its workflow's latest version. An instance keeps the version it started
with until it ends. A file with an element the engine does not run is refused, naming the element and what to
change.

## Where it differs from Camunda 7

A workflow that uses only what the engine runs behaves as on Camunda 7, except in these ways:

- A business error no error event catches makes the job an incident, and an error end event's error nothing catches
  makes its step one, as in Camunda 8; Camunda 7 ends the instance without a word and lets an instance that called it
  go on along the call's own path. An error is asked at 64 call steps above the instance it arose in and no more;
  Camunda 7 catches one 65 calls up.
- A job's tries and its wait between tries come from its service task's retry cycle, and the engine counts them; a
  worker may lower them, never raise them, where a Camunda 7 worker sets the retries and the wait it wants.
- How long a worker has for a job, its work bound, is set per job type by the deployment; a Camunda 7 worker sets its
  lock duration when it fetches.
- An operator retry gives the job the tries its workflow gives; a Camunda 7 operator sets the number of retries.
- Instances cannot be looked up by their correlation key; Camunda 7 queries instances by business key.
- A process `id` and a job type follow the engine's name rules, and a data item's name may hold no control character
  and no character outside the Basic Multilingual Plane; Camunda 7 accepts wider names.
- Values are text, whole number, decimal number, true or false, date, JSON or bytes, or a null with no type; a Camunda 7 Integer, Short, Xml,
  Object or File value is refused, naming what to send instead.
- An item a `camunda:in` or `camunda:out` copy names that its source does not hold is not copied, and its target stays
  as it is; Camunda 7 sets the target to an item with no value.
- A name in an expression that the instance does not hold equals `null`; Camunda 7 fails the expression.
- Values of two different types, an ordering with `null`, and `&&`, `||` or `!` on anything but true or false give no
  value and stop the step at an incident; Camunda 7 turns text into a number and into true or false, and makes an
  ordering with `null` false.
- An output parameter that gives no value makes the job an incident and writes nothing of the result; in Camunda 7 the
  worker's completion fails and the task is taken again when its lock runs out.
- An exclusive gateway with more than one path out, no default and one path without a condition is refused at load,
  as in Camunda 8; Camunda 7 loads it, taking that path as the default.
- A step with two error events of the same code or two that catch every code, an error event marked as not
  interrupting or without exactly one path out, an error event or error end event naming an error the file does not
  hold, an error with an empty code and an error message that holds `${` are refused at load; Camunda 7 loads them,
  taking the first event drawn of two that match and working the message out as an expression.
- A timer event on a boundary marked as not interrupting, a timer event without exactly one path out or with a path in
  on a boundary, a repeating time, a time not in its form, such as a date with no time zone, a time that mixes text
  with `${...}`, and a loop made only of gateways and timer events are refused at load; Camunda 7 loads them, reading
  a date with no time zone in the time zone of the machine its engine runs on.
- A timer's duration is counted on the calendar in UTC, and one of zero or below comes due at once; `timeDuration`
  takes a duration and `timeDate` a date, where Camunda 7 takes either in either place; an expression that gives no
  usable time makes the step an incident, a text item that holds a date with no time zone among them. Camunda 7 counts
  days, and reads such a text, in the time zone of the machine its engine runs on, and adds a duration's years before
  its months, not both together; the start or the completion that brings the instance to a time it cannot read fails.
- When a service task's deadline passes, its output parameters are not worked out, as in Camunda 8; Camunda 7 works
  them out and writes them.
- A cancel, and a deadline of a call, end a very long chain of calls from the top down in more than one write; a called
  instance not reached yet goes on until its turn. Camunda 7 ends the whole chain at once.

## Not yet in this release

The engine runs service tasks, calls, exclusive gateways, timer events in a path, deadlines on service tasks and
calls, and the paths error events give, from the start event to an end event. This release does not yet run:

- **Starting a chosen version**: a start names a version other than the latest.
- **Batch start**: one command starts many instances.
- **Timed start**: a workflow that starts by itself at a time or again and again.
- **Parallel work**: several paths at once, joined, with the parallel and inclusive gateways, and a timer event that
  reminds beside a step without ending it.
- **Event-based gateway**: waiting for whichever of several events comes first.
- **Messages**: a waiting instance moved on by a message naming it.
- **Moving an instance** to another step of its workflow.
- **Moving to a new version**: running instances moved to a newer version.
- **Sharing the work again** evenly among the running engines.
- **Changing the number of parts** while instances exist.
- **Job type families**: a worker serving every job type that begins with a prefix.
- **Audit of who sent what**: each command's sender and outcome kept together for audit.

An operations view and a BPMN editor are separate products.

## The wire contract

`docs/03_architecture/api/asyncapi.yaml` (AsyncAPI 3.0) is every command and record on the broker: its channel, its
fields and their forms. The engine, the client library and the worker library are tested against it. Records are
JSON in UTF-8; from 1.0.0 they change between minor releases only by addition, and a reader ignores a field it does
not know.
`x-data-contract` names the element of the maintainers' data contract a field or a channel parameter carries; a field that names none is one the engine adds for its own work.

## Settings

The engine's settings are environment variables:

| Setting | What it is | Default |
|---|---|---|
| `ZOUMADI_SERVER` | The NATS server the engine connects to | `nats://127.0.0.1:4222` |
| `ZOUMADI_CREDENTIALS` | The engine's credentials file | none |
| `ZOUMADI_TLS_CA` | The authorities the engine trusts for the server's certificate | the system's own |
| `ZOUMADI_REPLICAS` | The number of copies of each stream | 3 |
| `ZOUMADI_PARTS` | The number of parts; the client library is given the same | 1 |
| `ZOUMADI_REPEAT_WINDOW` | The commands' duplicate window | `PT2M` |
| `ZOUMADI_METRICS_PORT` | The metrics endpoint's port | 9464 |
| `ZOUMADI_SPANS_ADDRESS` | The OpenTelemetry collector the engine sends its spans to | none: no spans |
| `ZOUMADI_COMMAND_LIMIT` | The largest command body, in bytes | 262144 |
| `ZOUMADI_INSTANCE_LIMIT` | The largest instance data, in bytes; at least the command limit | 524288 |
| `ZOUMADI_FAILURE_TEXT_LIMIT` | The most of a failure text that is kept, in UTF-8 bytes | 2048 |
| `ZOUMADI_CORRELATION_KEY_LIMIT` | The most characters of a correlation key | 255 |
| `ZOUMADI_COMMANDS_ROOM`, `ZOUMADI_RECORDS_ROOM`, `ZOUMADI_JOBS_ROOM` | The room of each part's commands and records and of the job channels, in bytes | none |
| `ZOUMADI_WORK_BOUNDS` | Each job type's work bound, entries `type=duration`; the worker library is given the same | 5 minutes for every type |
| `ZOUMADI_START` | The image: `engine`, or `broker-only` for the NATS server alone | `engine` |
| `ZOUMADI_NATS_CONFIG` | The image: the NATS server's settings file | `/etc/zoumadi/nats.conf` |

## Signals

The engine offers Prometheus metrics on `:9464/metrics`: the parts it holds and their takeovers, the commands
decided and how long each decision took, the jobs issued and taken, the job reports, the work bounds passed, the
incidents, the Faulted instances, the broker's refusals of its writes and `zoumadi_build_info`, with the usual process
and JVM metrics. With `ZOUMADI_SPANS_ADDRESS` set, each decision is a span, continuing the W3C trace a command
carries.

## What the deployment owns

The deployment runs the image, gives the NATS servers their settings and the clients their credentials and grants,
starts the image again whenever it stops, takes backups of the broker's storage, and removes the finished records and
decided commands it no longer needs; the engine deletes nothing.

Before 1.0.0 an update starts on an emptied broker: the records of the earlier release are removed, and the client and
worker libraries are used with the engine of their own release. From 1.0.0 an update goes to a newer patch of the same
minor or to the next minor, with the records kept.

Deployment compliance requires the controller's and DPO's assessment and configuration. Before production admits
personal data, the deploying organisation records:

- the controller, processor and any sub-processor roles and contracts;
- a processing purpose and its lawful basis under GDPR and KVKK for each purpose, and a further basis where special
  categories of data may enter;
- the data protection impact assessment decision and the residual risk accepted;
- whether an EU representative is needed and who it is, and whether VERBIS registration applies and who registers;
- residency, transfers, recipients, retention periods and legal holds;
- which outside services remove finished work and when, so that removal meets the retention and erasure duties,
  backups included.

The product builds in no lawful basis and does not collect or revoke consent. A deployment without these records is
not a supported installation.
