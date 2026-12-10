# GYEOTBOMI AI (곁봄이AI)

[한국어](README.md) · Modu-ui Changup, Cohort 2 · K.S.I · 10 December 2026

**GYEOTBOMI AI is a field-trip safety prototype for elementary schools. It connects pupil check-ins and explicit SOS requests to a teacher’s acknowledgment, direct verification, action and event history.** It brings together student and teacher web interfaces, a Galaxy S21 Android app, smart glasses and a Django service.

Imagine a class about to reboard its bus. One pupil has not answered the attendance call. The teacher needs the time of the last observation and the name of the adult following up. Meanwhile, another pupil sends an SOS. A late position update must not close the first case, and a retransmitted SOS must not create two incidents. These scenarios motivated the receipt protocol and the separate record of human action.

| What has been demonstrated | Scope of the evidence |
| --- | --- |
| From enrollment to an event report | A synthetic browser rehearsal covered QR-image enrollment, teacher approval, check-in, SOS, direct verification and incident closure. |
| From a physical wearable to the server | In an outdoor LTE trial all **62,072 records** retained on the phone matched server receipt IDs and hashes. Two 720×1280 video segments totaled **52 min 36 s**. |
| Recovering stored video after a disconnect | In a repeated Wi-Fi test on an untethered S21, **99 of 100 trials** met the automatic recovery criteria. This repository includes the v118 screen-off follow-up. |
| AI and school deployment | Risk candidates, evidence and teacher reviews have APIs and a fixture path. Real risk-model accuracy, benefits in schools and four hours of physical operation remain open. |

[User workflow](#workflow) · [Architecture](#architecture) · [Getting started](#start) · [Validation](#results) · [Engineering journal](#journal) · [Roadmap](#roadmap) · [Contributing and licensing](#contribute)

<a id="workflow"></a>

## User workflow

| Stage | What the people involved do | States the system distinguishes |
| --- | --- | --- |
| Prepare the trip | The teacher checks the roster. Pupils claim individual QR invitations, then the teacher confirms each pupil in person. | Invitation issued, used or expired, pending claim, approved enrollment, corrected roster |
| Move and gather | The teacher calls for check-in. Pupils respond. The teacher follows up directly or by phone where a response is missing. | Present response, missing response, denied location permission, stale location, late response |
| Request help | A pupil explicitly requests help. The teacher opens the incident and records verification, action and notes. | Server acceptance, screen display, teacher acknowledgment, physical verification, closure |
| Close the event | The teacher performs the final headcount, closes the event and reviews its history. | Event closure, late records, unacknowledged originals and the report |

**Example rehearsal.** One adult acting as a pupil answers the headcount. A second actor sends an SOS. The teacher opens the outstanding roster entry and the SOS case separately, checks the pupil directly and records the action. A synthetic lost-reply test also resubmitted the original request to confirm that it returned the same incident and receipt. The printable report shows stage times. The case detail and audit history supply the actor and note text.

<a id="architecture"></a>

## Architecture and code map

```mermaid
flowchart TD
  S["Student web"] -->|"SOS · check-in"| A["Django API"]
  G["Ray-Ban Meta Gen 2"] -->|"DAT"| P["Galaxy S21"]
  P --> Q["Pending chunks and receipts"]
  Q -->|"HTTPS"| A
  A -->|"ACK"| Q
  A --> D["PostgreSQL"]
  A --> W["Teacher view"]
  W -->|"Acknowledge or act"| A
```

| Directory | Selected source and responsibility | Start reading |
| --- | --- | --- |
| `android/` | V118 Android candidate, with Kotlin, Android SDK 36 and Meta Wearables DAT 1.0.1. Handles field input, local queues, audible notifications and stored-video replay. | [Stored-video transfer](android/app/src/main/java/safety/delivery/SavedVideoTransfer.kt) |
| `backend/` | Django 5.2, DRF and PostgreSQL from the v118 working tree. Owns events, enrollment, SOS, media receipts, teacher actions and risk reviews. | [URL map](backend/config/urls.py) · [Database role policy](backend/db_access/policy.py) |
| `web/` | The Vue 3/Vite web baseline reconciled with rc.9 in v089, including the teacher case view, student interfaces and the current browser regression runner. | [Web entry point](web/src/main.js) · [Browser suites](web/tests/run-current.mjs) |
| `scripts/` and root configuration | Creates credentials for a fresh local environment and describes the separate Compose services. | [Environment generator](scripts/init_env.py) · [Service configuration](compose.yaml) |

V118 is the handoff for stored-video recovery. The latest confirmed web baseline in the project records is rc.9 as assembled in v089. Later experimental load changes are included only where the product baseline adopted them. For this source release the previous device trial endpoint, trial CA and private signing setup were removed. Android declares its network dependencies as pinned Maven coordinates. A new developer’s debug key differs from the historical QA key.

### Why the transport needs receipts

1. The phone identifies a chunk by event, source, stream, sequence number and payload digest.
2. The server can persist a chunk while its reply is lost. The phone retains that chunk as unacknowledged.
3. On a repeat submission, the server returns the existing receipt. The phone records confirmation before advancing through pending chunks.
4. Tests reconcile local originals, phone receipts, server bytes and the terminal marker. Teacher display and human hearing are timed separately.

For example, start with chunks 0–51 and disable Wi-Fi after the server persists chunk 39. The server knows about 39 while the phone has confirmed only through 38. After reconnection, sending 39 again must still produce one logical server chunk. A count of preceding chunks cannot prove completion if the terminal marker at sequence 51 is missing.

### API surface and access boundaries

| Route | Purpose |
| --- | --- |
| `GET /api/healthz/` | Process health |
| `GET /api/readyz/` | Readiness, including the database |
| `/api/enrollment/` · `/api/gather/` | Enrollment, rosters and check-ins |
| `/api/operations/` | SOS feed, cases, teacher actions and event reports |
| `/api/device/` · `/api/field/` | Device observations, packets and delivery receipts |
| `/api/risk/` | Risk candidates, evidence and teacher reviews |

Teacher traffic relies on a session, CSRF protection and event-level authorization. Device uploads check credentials bound to an event and a source. The health probes can be read without signing in. Methods and request bodies are defined in the corresponding Django URL modules, views and serializers. Examples in this repository use synthetic records. Live pupil locations, voice and video, operating databases, signing keys and the original device queue are excluded.

<a id="start"></a>

## Getting started

**Start with the web interface and API.** Install Python 3 and Docker Compose v2. This path works independently of the Android device. Run the following commands in order from the repository root. The generator creates fresh credentials and preserves an existing `.env`.

```powershell
python scripts/init_env.py
docker compose config --quiet
docker compose build api web
docker compose up -d --wait db
docker compose --profile administration run --rm provision
docker compose --profile administration run --rm migrate
docker compose up -d api web
```

The web interface listens on `http://localhost:19090`. The API is at `http://localhost:19089`. The first probe checks the API process. The second also checks database connectivity. Use `curl` on Linux or macOS.

```powershell
curl.exe http://localhost:19089/api/healthz/
curl.exe http://localhost:19089/api/readyz/
```

To create a fictional teacher and example dashboard events, run the following once on the new development database and use the credentials printed to your terminal. This seeds the observation dashboard. An end-to-end SOS rehearsal additionally needs pupil enrollment and teacher approval. Use `docker compose stop` when finished.

```powershell
docker compose --profile administration run --rm migrate python manage.py prepare_input_ui_demo
```

**Web development and testing.** The web package declares Node.js 24.x. Install dependencies against each lockfile, build the frontend and run the suites that drive a real browser against synthetic API responses. Web build dependencies and browser test dependencies have separate installation directories.

```powershell
cd web
npm ci
npm run build
cd tests
npm ci
npx playwright install chromium
node run-current.mjs
```

**Android development.** Use JDK 17 or 21, Android SDK 36 and access to the SDK/Maven dependencies. The minimum Android API level is 31. Configure your SDK path and your own `mwdat_application_id` and `mwdat_client_token` in `android/local.properties` as required for your device registration. Testing with glasses requires a registered device and appropriate input permissions. For QR enrollment on your controlled HTTPS server, replace the example origin in `android/app/src/main/assets/join-origins.txt`. Use a separate development device or profile for a newly signed build to preserve the historical test installation.

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

On Linux or macOS, enter `android` and run `sh gradlew :app:assembleDebug`. Debug builds use the developer’s local debug signing configuration. The web and API can be explored before building the app.

<a id="results"></a>

## Validation results and interpretation

| Experiment | Observed result | What the result establishes |
| --- | --- | --- |
| V081 physical four-channel Wi-Fi trial | 600.34 s. Capture-to-receipt p95 was 0.823 s for video, 0.666 s for audio, 1.102 s for location and 0.624 s for status. | One USB-powered S21/Gen 2 pair and an isolated server. Battery endurance needs a separate test. |
| V081 alert output | Three synthetic SOS events. All three were heard on the glasses and displayed on the teacher web. Two S21 pre-draw signals were observed. | Human hearing, the point just before drawing a frame and server receipt are separate observations. |
| V089 baseline regression | The same 829 backend checks passed under each of two storage modes. The web passed 331 checks. The baseline APK hash was reproduced. | Historical rc.9 results. Running the same suite twice did not double the number of distinct cases. |
| V095 outdoor LTE | ID and hash agreement for 62,072 retained records. Two 720×1280 segments totaled 52 min 36 s. | Reconciliation covered what the phone retained. The two-hour continuous capture target was missed. |
| V107 synthetic four hours | 432,000 1920×1080 HEVC frames, 16 kHz mono PCM, 72,001 receipts, no missing receipts or mismatched hashes. | About 21 minutes of wall time for four hours of virtual media on a PC. Deliberate delays created delivery gaps up to 20 s. |
| V116 matched comparison | The same 25 chunks, one trial per version. Wi-Fi route restoration to final phone receipt went from 67.55 s to 2.72 s. Closed-connection reuse failures went from 24 to zero. | An untethered physical phone on isolated Wi-Fi. The two trials do not estimate an average or LTE performance. |
| V117 repeated Wi-Fi loss | 99/100 automatically completed. Among the 99 successful runs, median second-route recovery to end marker was 1.78 s and p95 was 2.42 s. | The failed run had no terminal receipt for at least 84.47 s. It remains visible outside the successful-run percentiles. |
| V118 screen-off fix | Tethered preflight observed the transfer service, CPU lock and release at completion. | The 100-trial untethered run on this fix is still open. |

### Verification of this package

- **Django/PostgreSQL.** System checks and migrations ran against the assembled code. **829/829 backend tests** passed on a fresh local PostgreSQL 16.15 test database. The Compose configuration specifies PostgreSQL 17.
- **Vue web.** A clean copy of the assembled frontend passed the production build and **11/11 browser regression suites** using Edge. This verification ran on Node.js 26.13.0. The package declares and recommends Node 24.x.
- **Media timeline.** **7/7 tests** passed for gaps, overlaps and sample/frame coverage. The separate [v107 1080p receiver patch](experiments/media-timeline/v107-1080p.patch) passed `git apply --check` against the packaged backend. The default v118 tree preserves the later baseline separately from this experiment.
- **Compose and Android.** The environment generator and `docker compose config --quiet` passed. A Docker engine was unavailable for a full container startup. Offline Android assembly in this package stopped before APK creation because Windows denied access to a Gradle JAR. The earlier tethered v118 preflight remains a separate historical result.

### Planned AI responsibilities

| Stage | Inputs and intended output | Next evaluation |
| --- | --- | --- |
| Student device | Permitted signals and input quality → candidates for adult attention. Explicit SOS has a separate path. | Missed cases, false alarms, abstention with poor input and battery use |
| Teacher device | Voice, gesture and direct input → a draft verification or handover record | Recognition in field noise, incorrect attribution of an action and correction time |
| Central AI and RAG | Approved event summaries and retrieved guidance → referenced suggestions and report drafts | Source agreement, latency, compute cost and teacher review time |

The current risk-review module can exercise disconnected and explicit fixture modes, including candidate, failure and teacher-review paths. A trained risk detector and a production retrieval index have yet to be integrated. Teachers and safety staff retain responsibility for checking the pupil and taking action. Paper rosters, direct contact and in-person checks remain available when participation, permission or connectivity is missing. [Risk adapter implementation](backend/risk_reviews/management/commands/run_risk_adapter.py)

<a id="journal"></a>

## Dated engineering journal and retrospective

Dates use Korean local time and correspond to dated work products or developer retrospectives. **Work and evidence** describes what was recorded. **Next step** reflects what remained at that point, including items addressed later in the journal. **Three reviewer priorities** are this release’s retrospective assessment from a startup and engineering reviewer’s perspective. They are not quotations or scores from an actual panel.


### October 2026

#### 2026-10-21 · Defining the first prototype

The first project definition, module plan and environment log split the prototype into field input, server ingestion and teacher review. A successful glasses connection could establish only the first part of that path.

**Next step at the time** — Trace one synthetic observation all the way to the teacher screen.

**Three reviewer priorities**

1. Identify the lead teacher as the first user
2. Demonstrate one pupil check from beginning to end
3. Define acceptance criteria that can run without hardware

#### 2026-10-22 · First web prototype and input storage

The first desktop prototype and input store were followed by the v0.2 workflow. Keeping observations separate from the results derived from them made it possible to inspect the evidence before introducing a model.

**Next step at the time** — Identify each input source and check that repeat submissions resolve to the same record.

**Three reviewer priorities**

1. Show an input tied to a field problem
2. Trace the source of each observation
3. Make the next human action clear

#### 2026-10-23 · QR enrollment and in-person approval

Versions 0.25 and 0.26 connected QR enrollment, teacher approval and roster corrections. Reading a code and confirming the identity of the pupil standing in front of the teacher are distinct events.

**Next step at the time** — Test expired invitations, repeated claims and historical ownership after roster edits.

**Three reviewer priorities**

1. Prevent skipped in-person approval
2. Preserve roster history through corrections
3. Provide an enrollment path for pupils without phones

#### 2026-10-24 · Collection and delivery after event closure

The v0.31 handoff documented device behavior at event closure. A new observation and an already stored item awaiting a receipt require different handling. An event-closed indicator alone could not explain what happened to older data.

**Next step at the time** — Lose a response just before closure and provide a way for the teacher to reconcile it later.

**Three reviewer priorities**

1. Control new capture after closure
2. Preserve unacknowledged items
3. Define the clock used for closure

#### 2026-10-25 · Lost replies, storage limits and historical records

Versions 032–037 covered the acknowledgment journal, capacity thresholds, interrupted event changes and inspection of previous events. In v033 the tested thresholds were 192 MiB for a warning and 256 MiB for pausing new collection. V036 exercised lost replies and application termination against Django/PostgreSQL using an emulator.

**Next step at the time** — Repeat recovery on a physical S21 and observe whether a teacher understands pending items.

**Three reviewer priorities**

1. Retain unacknowledged originals
2. Make storage pressure visible in time
3. Isolate historical and current event permissions

#### 2026-10-27 · Operator recovery and participation checks

Versions 038–039 strengthened operator recovery, retention of pending records and participation checks. V039 passed 381 server checks, 66 synthetic browser contract checks, 16 combined HTTP/restart checks and 5 built-UI checks. They measured different layers.

**Next step at the time** — Exercise event closure, restart and roster correction in sequence.

**Three reviewer priorities**

1. Independently reconcile retained records
2. Specify what a teacher checks on re-entry
3. Prevent duplicate actions during recovery

#### 2026-10-28 · From a student SOS to a teacher action

V041 connected a student SOS to teacher review. V042 exercised the student UI, teacher UI and server together with synthetic participants. The incident lifecycle distinguished receipt, acknowledgment and direct confirmation.

**Next step at the time** — Trace the same incident on real screens and through the glasses, then introduce conflicting actions.

**Three reviewer priorities**

1. Give pupils feedback about their request
2. Distinguish acknowledgment from direct verification
3. Keep one incident under concurrent updates

#### 2026-10-29 · Device commands and retained evidence

Versions 043–046 added review receipts, input validation, device commands and retained-data export. Separating server acceptance from local persistence made duplicate operator actions after a lost reply diagnosable.

**Next step at the time** — Check receipt lookup and export across server restarts and permission changes.

**Three reviewer priorities**

1. Reject invalid device commands
2. Compare exports with their originals
3. Attribute each approved action

#### 2026-10-30 · First physical S21 and glasses session

On the physical S21 and Ray-Ban Meta Gen 2, the SDK reported registration, connection, wear detection, a started stream and an explicit stop. Opening diagnostics before checking collection permission exposed a sequencing error. Server-side receipt was still outstanding.

**Next step at the time** — Measure generation, local storage and server arrival independently for frames and audio.

**Three reviewer priorities**

1. Separate connectivity from delivery
2. Test home-screen and lock transitions
3. Make reconnection practical for one teacher

#### 2026-10-31 · Video continuity and database privileges

The project separated database roles, exercised backup/restore and compared HEVC behavior when leaving the foreground. The team distinguished camera recording specifications from the stream available through the SDK. Retry and storage behavior became prerequisites for field trials.

**Next step at the time** — Measure a common interval at the glasses, phone and server, with separate targets for preview latency and eventual recovery.

**Three reviewer priorities**

1. Verify history after restoration
2. State the transmitted resolution actually observed
3. Explain a gap to the field operator


### November 2026

#### 2026-11-01 · Network transitions and channel backlogs

Physical Wi-Fi/LTE/Wi-Fi trials split video, audio and location into separate channels. In v066, new frames were observed while some audio and location windows had zero arrivals within the measurement window. Eventual recovery and timely delivery needed separate verdicts.

**Next step at the time** — Reproduce head-of-line blocking by media and compare channel priorities.

**Three reviewer priorities**

1. Give SOS a path through congestion
2. Separate capture and arrival timestamps
3. Provide a fallback for teachers while offline

#### 2026-11-02 · Audio queues and recovery after restart

Work around v069–v072 covered audio batching, reconnection, journal restoration and UI responsiveness. Emulator and MockDeviceKit runs reproduced earlier failures and reconciled individual items inside batch responses. Compatibility with retained records mattered during upgrades.

**Next step at the time** — Combine transport changes and both interfaces, then interrupt and resume the integrated candidate.

**Three reviewer priorities**

1. Detect partial failures inside a batch
2. Read old records after an upgrade
3. Keep the teacher UI responsive during recovery

#### 2026-11-03 · Integrating the interfaces with transport

V073 carried synthetic glasses input through an Android emulator and loopback HTTP into Django/PostgreSQL. The integrated candidate prioritized SOS and location under media backlog, then reconciled originals and receipts after process termination.

**Next step at the time** — Repeat over physical Wi-Fi and independent LTE, measuring all the way to the teacher display.

**Three reviewer priorities**

1. Label emulator evidence explicitly
2. Measure receipt-to-display latency
3. Count duplicates after forced termination

#### 2026-11-04 · HTTPS rehearsal and slow-network tests

V075 verified HTTPS login, QR handling, CSRF protection, event isolation, a closed-event report and PDF output. Mixed-load SOS latency and slow-link audio latency exceeded their targets. Successful navigation did not settle the transport questions.

**Next step at the time** — Instrument SOS and media together on a constrained link to locate the first backlog.

**Three reviewer priorities**

1. Measure SOS time on a slow link
2. Verify isolation between events
3. Identify the report fields teachers actually need

#### 2026-11-05 · Retention under load and the 30-participant limit

During a 180-second cloud load run, all 360 synthetic SOS events were accepted and displayed, while 22,992 data items remained unconfirmed at the 30-participant load. A separate ten-minute S21 run reached 3.079 seconds for display. Class-size capacity remained open.

**Next step at the time** — Hold the input schedule fixed and measure both display latency and backlog growth.

**Three reviewer priorities**

1. Track sustained backlog growth at 30 participants
2. Locate the user-visible delay
3. Recover the outstanding records after the run

#### 2026-11-06 · Four physical channels and audible SOS

A USB-powered S21 and Gen 2 ran four channels for 600.34 seconds on isolated Wi-Fi. Capture-to-receipt p95 was 0.823 s for video, 0.666 s for audio, 1.102 s for location and 0.624 s for device status. All three synthetic SOS alerts were heard on the glasses and shown on the web. The S21 pre-draw signal was observed for two.

**Next step at the time** — Repeat outdoors without USB power, observing audibility, phone display and battery together.

**Three reviewer priorities**

1. Distinguish human hearing from an output callback
2. Trace the missing pre-draw observation
3. Measure untethered duration

#### 2026-11-07 · Teacher display latency and read-path cost

An 80-event synthetic Edge/PostgreSQL comparison in v082 reduced teacher-display p95 from 4.705 s to 0.717 s. A separate v084 mixed-load trace recorded 212 SQL calls for one snapshot. Improving a screen refresh and handling a full class required different experiments.

**Next step at the time** — Break down snapshot cost and compare candidates with identical data and server resources.

**Three reviewer priorities**

1. Use matched baseline and candidate conditions
2. Measure database cost for one class
3. Handle actions from stale screens

#### 2026-11-08 · Load-test criteria and retry scheduling

V086–v087 investigated location freshness and retry timing. A valid 45-second Retry-After outlasted the client's own 30-second exponential backoff cap. Stale positions needed their own quality indicator or a connectivity problem could disappear from the dashboard.

**Next step at the time** — Combine stale location, a missing response and a fresh SOS under the same load.

**Three reviewer priorities**

1. Expose stale positions
2. Honor server retry instructions
3. Deliver fresh location promptly after recovery

#### 2026-11-09 · End-to-end browser rehearsal

V088 rehearsed enrollment through reporting with a desktop teacher and mobile browser emulation. All three QR-image approvals passed. The basic SOS took 5.210 s to appear, exceeding the 3 s goal. PDF output used browser printing. Actor and note details remained in incident history.

**Next step at the time** — Run the teacher scenario on real devices with refusal, missing responses and late arrivals.

**Three reviewer priorities**

1. Distinguish image decoding from camera scanning
2. Disclose the missed SOS target
3. Explain what the PDF and incident history each contain

#### 2026-11-10 · Read-only follow-up on the deployed UI

Read-only checks confirmed the missing-location indicator and stale timestamp badge on the deployed web UI. Removal of a late response from the live list and its dedicated badge remained unobserved. Cleanup checks confirmed that 42 synthetic test events were closed.

**Next step at the time** — Align the release with its source baseline and rerun the late-response scenario.

**Three reviewer priorities**

1. Identify the exact deployment tested
2. Prevent misreading late responses
3. Separate synthetic events from operational records

#### 2026-11-12 · Defining the proposal’s opening questions

The proposal materials included chapters on company purpose and the problem. Identifying which teacher repeats which check, and when, gives a reviewer a basis for evaluating the later hardware and AI choices. This entry concerns proposal material.

**Next step at the time** — Connect the problem, current workaround and measurable outcome to one field-trip scene.

**Three reviewer priorities**

1. Describe the repeated task in one sentence
2. Name the current workaround
3. Define a metric for the burden

#### 2026-11-13 · Reframing the prototype for school buyers

The business-plan draft organized the project around purpose, problem, solution, market, competition, revenue, finance and vision. Connectivity alone did not explain a purchase. Repeated pupil checks, handovers and reconstruction of a teacher’s notes supplied a concrete starting point.

**Next step at the time** — Test the teacher's use case separately from the school's budget decision.

**Three reviewer priorities**

1. Identify user and buyer separately
2. Measure the cost of the existing roster-and-phone workflow
3. Choose an outcome a school can evaluate

#### 2026-11-14 · Reviewing the technical and submission drafts

The technical and pre-submission drafts were revised. Diagrams combined user scenarios, engineering measurements and financial assumptions, so each number needed an evidence category. Proposal revisions and product releases had separate histories.

**Next step at the time** — Connect each proposal claim to an experiment or a customer-research record.

**Three reviewer priorities**

1. Select one value proposition that can be demonstrated
2. Distinguish measured numbers from assumptions
3. State the prerequisites for adoption

#### 2026-11-20 · Product identity and an investor-review draft

The product adopted the GYEOTBOMI AI name. The v5 package included a 30-page proposal, its manuscript and a financial assumptions table. It framed the service around support for teachers and safety staff, leaving prices, costs and customer counts open to revision.

**Next step at the time** — Reconcile field evidence with assumptions about equipment endurance and school operations.

**Three reviewer priorities**

1. Lead with the use case
2. Specify the unit of each cost assumption
3. Present institutional recognition as a goal

#### 2026-11-21 · Outdoor LTE, a frozen baseline and a virtual four hours

V089 reconciled app, web and server sources with rc.9. Outdoors, all 62,072 records retained by the S21 matched server IDs and hashes. Two 720×1280 video segments totaled 52 min 36 s. The wearer confirmed a full charge at departure and discharge at the end. Separately, v107 generated and checked four virtual hours of synthetic HEVC and PCM in about 21 minutes on a PC. A simulated glasses shutdown exposed 25 video chunks with no phone receipt.

**Next step at the time** — Recover outstanding chunks through the end marker, then measure microphone transmission, SOS audibility and endurance on real glasses.

**Three reviewer priorities**

1. Verify phone channels after glasses discharge
2. Separate the 52-minute field result from virtual media time
3. Locate missing confirmations while preserving originals

#### 2026-11-22 · A faster recovery path and a failed automatic trial

V112–v118 addressed automatic replay, a lost reply after server persistence, a second Wi-Fi loss and screen-off behavior. Matched runs with 25 stored synthetic chunks took 67.55 s before the fix and 2.72 s afterward, one run per version. In v117, 99 of 100 streams completed automatically within the trial. Run 43 went at least 84.47 s without the terminal receipt after connectivity returned and needed the app reopened. V118 added a transfer service and passed tethered preflight.

**Next step at the time** — Run 100 untethered screen-off trials on the fix, counting manual interventions, hash mismatches and missing end markers separately.

**Three reviewer priorities**

1. Preserve the conditions of the single failure
2. Repeat independently on the fixed build
3. Validate correctness as well as speed

#### 2026-11-23 · Classroom subscriptions and AI responsibilities

Field trips became the initial use case. Equipment sales were separated from a per-classroom AI/computing subscription. Planning assigned distinct roles to student, teacher and central AI components and compared five proposal formats. Interviews with seven teachers and seven separate persona exercises informed hypotheses.

**Next step at the time** — Interview school budget decision-makers and design a comparison of teacher time with and without AI assistance.

**Three reviewer priorities**

1. Identify the real interview sample
2. Test class-level price and renewal rationale
3. Isolate the incremental value of AI

#### 2026-11-26 · Prioritizing hardware and compute spending

The project reviewed equipment and credit-based compute options. Each proposed expense needed a link to a blocked experiment. The dated record supports a procurement discussion. It does not establish an amount actually spent.

**Next step at the time** — Map every proposed item to a specific experiment and acceptance criterion.

**Three reviewer priorities**

1. Tie purchases to an actual bottleneck
2. Check borrowing or reusing existing hardware
3. Estimate recurring cost per class

#### 2026-11-28 · Recording mentoring outcomes

Work focused on documenting how mentoring changed the idea and what the startup activities produced. The report needed claims that could be shown in the demonstration. This was a reporting milestone; the record establishes no new device run for this date.

**Next step at the time** — Tie one change in scope after mentoring to a demo and its evidence.

**Three reviewer priorities**

1. Show one decision that changed
2. Provide before-and-after evidence
3. Identify the person who benefits in the field

#### 2026-11-30 · Narrowing the demo to a missing response

The mentoring retrospective narrowed the demonstration to checking a pupil who had not answered and recording the teacher’s action. It reused the existing teacher view and incident history. Wearable input quality and risk-candidate accuracy remained follow-up work.

**Next step at the time** — Let a teacher run the scenario and observe whether they can identify the owner and confirmation time unaided.

**Three reviewer priorities**

1. Prevent a missing response from being read as confirmed danger
2. Make handover ownership visible
3. Prepare evaluation data for risk candidates


### December 2026

#### 2026-12-06 · Recording implementation ownership and constraints

The developer recorded direct responsibility for technical implementation and reported completion of the individual non-AI functions. Link quality, intermittent disconnections and battery drain remained the recurring constraints. That status report is distinct from a dated end-to-end acceptance test.

**Next step at the time** — Reorder feature checks into a real field workflow and validate the human fallback for each failure.

**Three reviewer priorities**

1. Separate implementation from a school pilot
2. Require evaluation data for AI performance claims
3. Measure endurance in realistic use

#### 2026-12-10 · Preparing the bilingual source release

The web baseline and later server/Android trees were assembled into a single repository. The public configuration omits the previous trial endpoint, test CA and device records. The build no longer depends on the historical developer signing key. The package verification section reports checks executed on the assembled sources.

**Next step at the time** — Repeat setup in a clean environment, then complete the v118 untethered screen-off test and an adult stand-in rehearsal.

**Three reviewer priorities**

1. Make the first-run path discoverable
2. Separate historical evidence from this release's checks
3. Name the next device and purchasing milestones

<a id="roadmap"></a>

## Roadmap and acceptance criteria

| Priority | Next experiment | Evidence needed to close it |
| --- | --- | --- |
| 1. Screen-off recovery | With the S21 unplugged and its screen off, interrupt Wi-Fi twice while replaying a known stored stream. | Per-run automatic completion, manual intervention, recovery-to-final-receipt distribution and ID/hash reconciliation. Include the conditions from the v117 failure. |
| 2. Wearable endurance | First confirm video/microphone uplink and audible SOS during a ten-minute trial. Then measure four hours outdoors under realistic movement and external power. | Native resolution and actual fps, audio/video gaps, battery, temperature, restarts and human hearing at the beginning, middle and end |
| 3. A class-sized workload and a case for adoption | Rehearse enrollment → headcount → missing response → SOS → action → report with adult stand-ins. Reproduce a fixed 30-participant workload and interview teachers and school budget owners separately. | SOS display latency, location freshness, remaining backlog, teacher time spent on rechecks and reporting, purchase and renewal conditions per class |

**Business model.** Teachers, safety staff and pupils use the service. Schools, and later education offices, are prospective buyers. The proposal combines equipment sales with a per-classroom subscription for AI and compute. Seven real teacher interviews and seven persona exercises were separate research inputs. They have not been used to calculate purchase conversion, incident reductions or time savings. The long-term goal is a school safety workflow in which checks, handovers and actions can be reconstructed.

<a id="contribute"></a>

## Ownership, issue reports and licensing

K.S.I developed the project through the second cohort of the Modu-ui Changup startup program. The technical contributor implemented the web and backend, integrated Android and the glasses, and designed the tests and reconciliation procedures. Teachers and safety staff retain authority over field decisions.

Where GitHub Issues is enabled, report the component, code revision, OS/browser/device, network and screen/power state, expected outcome and observations. “The server stored the final chunk and the phone has no receipt” identifies a more useful failure boundary than “transfer failed.” Reproduce with synthetic data or de-identified aggregates. Keep pupil information and credentials out of public issues.

The project’s own code has no designated distribution license. The source package preserves the terms and notices accompanying the Meta CameraAccess sample and the QR component. [Meta component terms](android/LICENSE) · [Third-party notices](android/NOTICE) · [jsQR license](android/third-party/jsQR-LICENSE)
