# Changelog

Versions are `0.MINOR.PATCH` while the API settles. A **patch** fixes a defect and never
changes what a working host sees. A **minor** adds, and may break: when it does, the entry
opens with **Breaking**, says what a host must change, and the README says "since" beside
the behaviour. Every release is on Clojars as `dev.arkaitz/db-base` and tagged `vX.Y.Z`.
A change to what this library ships in `src` is a release; one to its README, its
hosts or its tests is not.

## 0.9.1 — unreleased

- **Fixed: a session cookie holding a NUL character (`ring-session=a%00b`) was a 500 on
  PostgreSQL**, on every page that reads the session, sent by anyone: the store asked the
  database for that key and the engine refuses a NUL in any text. This store mints no such
  key, so it is a visitor with no session now, and no statement runs.

## 0.9.0 — 2026-11-06

From what building `academy`, a sixth application, cost (its `FRICTION.md`).

- **Breaking: `collision/arbitrate!` rethrows a rolled-back transaction without a look**
  (A14). When the write's exception, or an `SQLException` among its first 32 links,
  carries a state of class 40 other than 40003 — 40P01 a deadlock, 40001 a serialization
  failure — the write's own exception leaves and `re-read` is never called. The engine
  rolled the transaction back while another writer was in flight, so a look then read a
  world still moving and answered it with confidence. A host that relied on the look
  after a deadlock now receives the exception: retry the transaction, or report it. 40003
  (completion unknown) still looks. SPEC §10 amended.
- `testing/parking` takes `{:at :commit}`: the park sits at the first `Connection.commit`
  its predicate accepts, which is handed `:commit` (A10). That is the window between a
  transaction's last statement and its commit, which no park before a statement
  reaches. A keyword or a symbol as the predicate, and unknown options, are refused.
- The README's recipes gain three, measured in the academy on PostgreSQL: lock order
  (every writer takes the parent row first, A14), a conditional UPDATE that skips a row
  without waiting under READ COMMITTED (A9), and `arbitrate!` around a whole transaction
  (A12).

## 0.8.0 — 2026-11-05

From what building `shop`, a fifth application, cost (its `FRICTION.md`).

- `dev.arkaitz.db-base.value/bool`: a BOOLEAN column's value, or a comparison's, as a
  boolean on every engine (S1). SQLite's driver answers 1 or 0, and 0 is truthy, so a
  column read as it comes is true for every row on the engine a host develops on.
  Anything but a boolean, 1 or 0 is refused by name. SPEC §10 amended.
- The README's recipes gain two, measured on SQLite and PostgreSQL: BOOLEAN as 1/0, and
  an aggregate's type (`CAST(SUM(x) AS BIGINT)`, S8).

## 0.7.0 — 2026-10-09

From what building `helpdesk`, a fourth application, cost (its `FRICTION.md`).

- A table named like a control table in another schema no longer stops the boot (H21).
  ragtime looks for its control table in every schema the connection can see, so a
  `ragtime_migrations` elsewhere stopped it creating this schema's, and its read then
  failed. The control table is now created by this library, under the lock, with
  ragtime's own columns.
- The README's recipes gain five measured on H2, SQLite and PostgreSQL: bytes as `BYTEA`,
  update-or-create, a tie-free order, case-blind search, and `ORDER BY` on text.

## 0.6.0 — 2026-10-08

From what building `booking`, a third application, cost (its `FRICTION.md`).

- `testing/in-flight`: `parking` with the other caller run in its window, every wait
  bounded and the park ended when the first caller throws — the interleaving five hosts
  had written by hand for single use, no overlap and exactly once.
- The README shows how `arbitrate!` answers "the write lost" with a sentinel.

## 0.5.0 — 2026-10-06

- The web plugin passes `:session :renew` through to web-base 0.15.0, which slides a used
  session up to a cap, and refuses an `:every-ms` not shorter than `:lifetime-ms`, naming
  `[:session :renew :every-ms]`. `:renew` needs web-base 0.15.0.

## 0.4.0 — 2026-09-30

- `:libraries` in `start`'s configuration: a library's own migrations — a classpath
  prefix and the control table to keep them in, a name ending in `_migrations` — run after
  the session table and before the host's, each under its own history and lock row. The handle carries
  `:library-migrations-applied`. auth-base 0.10.0 ships its tables this way, so a host
  stops copying them.

## 0.3.0 — 2026-09-29

- `dev.arkaitz.db-base.web/plugin`: this library as a web-base 0.11.0 plugin — §8's
  session store as `:session` and a readiness probe at `/health` as `:sessionless`, one
  line of the host's `:plugins`. Optional: web-base and ring-core are the host's, and
  only this namespace names web-base (SPEC §10, amended 2026-09-29).

## 0.2.2 — 2026-09-28

- `dev.arkaitz.db-base.native` resolves a directory inside a GraalVM native image by
  its last segment: GraalVM CE 25.0.4 doubled 0.2.1's module prefix, and a native
  binary could not list its migrations.

## 0.2.1 — 2026-09-28

- `dev.arkaitz.db-base.native`: a migration prefix can be listed inside a GraalVM native
  image.
- The session store's refusal of an over-long session names `[:sessions :dialect]`, the
  setting that would lift the bound, as its `:config-key`.

## 0.2.0 — 2026-09-28

- A session store built over a database without its table is refused when built,
  naming `[:sessions]`, instead of failing on every request.
- `testing/sessions` and `testing/session` read §8's table for a host's tests.

## 0.1.0 — 2026-09-26

- First release: `start`, `stop`, `ready?`, `pool-stats`; migrations under a lock of
  their own before anything serves; §8's session store; the Integrant key;
  `collision/arbitrate!`; the `testing` namespace.
