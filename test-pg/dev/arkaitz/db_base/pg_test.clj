(ns dev.arkaitz.db-base.pg-test
  "The production engine, PostgreSQL, against this library unmodified — opt-in, through
  `clojure -M:pg-test`, and never on `:test`: §3 keeps the everyday suite on H2 and
  SQLite so that nothing PostgreSQL-shaped passes in silence, and this suite is the other
  half of that bargain. It repeats, as tests, what was run by hand on 2026-09-20.

  The connection comes from `pg.local.edn` at the repository root, which `.gitignore`
  keeps out of the repository. Without it every test here fails saying so: a suite that
  ran nothing must not look like one that passed. Each test works in a schema of its own,
  dropped afterwards."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [db-base-test.migration-fns :as fns]
            [dev.arkaitz.db-base :as db]
            [dev.arkaitz.db-base.collision :as collision]
            [dev.arkaitz.db-base.session :as session]
            [dev.arkaitz.db-base.testing :as dbt]
            [next.jdbc :as jdbc]
            [ragtime.next-jdbc :as ragtime-jdbc]
            [ragtime.protocols :as ragtime-protocols]
            [ring.middleware.session :as ring-session]
            [ring.middleware.session.store :as store])
  (:import [java.io FileNotFoundException]
           [java.sql DriverManager SQLException]))

(def ^:private local
  (try (edn/read-string (slurp "pg.local.edn")) (catch FileNotFoundException _ nil)))

(def ^:private missing
  "pg.local.edn is missing: this suite needs a PostgreSQL to run against (CLAUDE.md says how to start one)")

(defn- admin! [sql]
  (with-open [c (DriverManager/getConnection (:jdbc-url local) (:user local) (:password local))
              st (.createStatement c)]
    (.execute st sql)))

(defn- with-schema*
  "Calls `(f config)` with a configuration whose connections live in a fresh schema."
  [f]
  (let [schema (str "t_" (str/replace (str (random-uuid)) "-" "_"))]
    (admin! (str "CREATE SCHEMA " schema))
    (try
      (f {:jdbc-url   (str (:jdbc-url local) "?currentSchema=" schema)
          :user       (:user local)
          :password   (:password local)
          :pool       {:max 3 :timeout-ms 5000}
          :migrations {:dir "db-base-test/three" :lock-wait-ms 1000}
          :sessions   :none})
      (finally (admin! (str "DROP SCHEMA " schema " CASCADE"))))))

(defmacro ^:private with-schema [[config] & body]
  `(if-not local
     (is false missing)
     (with-schema* (fn [~config] ~@body))))

(defn- rows [config sql]
  (with-open [c (DriverManager/getConnection (:jdbc-url config) (:user config) (:password config))
              st (.createStatement c)
              rs (.executeQuery st sql)]
    (let [n (.getColumnCount (.getMetaData rs))]
      (loop [acc []] (if (.next rs) (recur (conj acc (mapv #(.getObject rs (int %)) (range 1 (inc n))))) acc)))))

(defn- boot [config dir]
  (let [handle (db/start (assoc-in config [:migrations :dir] (str "db-base-test/" dir)))]
    (try (dissoc handle :datasource) (finally (db/stop handle)))))

(deftest the-four-boots-of-2026-09-20
  (with-schema [config]
    (is (= {:migrations-applied 3} (boot config "three")) "the first boot applies three")
    (is (= {:migrations-applied 0} (boot config "three")) "the second applies none")
    (let [e (try (boot config "missing-one") nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= [(str "db-base: migration 002-b is recorded in ragtime_migrations but not found"
                   " under db-base-test/missing-one")
              {:config-key [:migrations :dir] :value "db-base-test/missing-one" :migration-id "002-b"}]
             [(ex-message e) (ex-data e)])
          "a history the source has lost is refused, naming what is missing"))
    (is (= {:migrations-applied 1} (boot config "plus-one")) "and one more applies one")
    (is (= [["001-a"] ["002-b"] ["003-c"] ["004-d"]] (rows config "SELECT id FROM ragtime_migrations ORDER BY id")))
    (is (= [] (rows config "SELECT id FROM db_base_migration_lock")) "every boot gave its lock back")))

(deftest a-control-table-in-another-schema-is-not-this-runs
  ;; helpdesk's H21: ragtime's check sees every schema, its SELECT only the search path.
  (with-schema [config]
    (let [other (str "o_" (str/replace (str (random-uuid)) "-" "_"))]
      (admin! (str "CREATE SCHEMA " other))
      (try
        (admin! (str "CREATE TABLE " other ".ragtime_migrations (id varchar(255) primary key, created_at varchar(32))"))
        (is (= "42P01" (try (ragtime-protocols/applied-migration-ids
                             (ragtime-jdbc/sql-database (jdbc/get-datasource {:jdbcUrl (:jdbc-url config) :user (:user config)
                                                                              :password (:password config)})
                                                        {:migrations-table "ragtime_migrations"}))
                            :read
                            (catch SQLException e (.getSQLState e))))
            "witness: ragtime alone takes the other schema's table for this one, and its read fails")
        (is (= [{:migrations-applied 3}
                [["001-a"] ["002-b"] ["003-c"]] [[0]]]
               [(boot config "three") (rows config "SELECT id FROM ragtime_migrations ORDER BY id")
                (rows config (str "SELECT COUNT(*) FROM " other ".ragtime_migrations"))])
            "the boot applies three, records them in this schema, and writes nothing in the other")
        (is (= [{:migrations-applied 0} []]
               [(boot config "three") (rows config "SELECT id FROM db_base_migration_lock")])
            "and a second boot applies nothing and leaves no lock row")
        (finally (admin! (str "DROP SCHEMA " other " CASCADE")))))))

(deftest two-boots-that-overlap-migrate-once
  (with-schema [config]
    (fns/reset-gate!)
    (let [gated  (assoc-in config [:migrations :dir] "db-base-test/gated")
          first  (future (try [:ok (boot config "gated")] (catch Throwable t [:threw t])))
          _      (is (= true (deref @fns/arrived 20000 ::never)) "precondition: the first holds the lock")
          second (future (try [:ok (boot (assoc-in gated [:migrations :lock-wait-ms] 20000) "gated")]
                              (catch Throwable t [:threw t])))]
      (Thread/sleep 500)
      (is (= 1 (count (rows config "SELECT id FROM db_base_migration_lock"))) "one lock row while both run")
      (deliver @fns/release true)
      (is (= [[:ok {:migrations-applied 3}] [:ok {:migrations-applied 0}]]
             [(deref first 30000 ::hang) (deref second 30000 ::hang)])
          "the first applied three; the second waited and found nothing to do")
      (is (= [1 true] [@fns/gate-calls (true? @fns/gate-exit)]) "the gated migration ran once, released by the test")
      (is (= [] (rows config "SELECT id FROM db_base_migration_lock")) "and the lock was given back"))))

(deftest the-session-store-never-upserts
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none :sessions {:lock-wait-ms 5000}))
          s      (session/store handle {:lifetime-ms 60000 :readers {}})]
      (try
        (let [k (store/write-session s nil {:visitor "ada"})]
          (is (= {:visitor "ada"} (store/read-session s k)) "a row, read back")
          (is (= k (store/write-session s k {:visitor "ada" :seen 2})) "updated in place under its key")
          (is (= {:visitor "ada" :seen 2} (store/read-session s k)))
          (is (nil? (store/delete-session s k)) "deleted")
          (is (= k (store/write-session s k {:visitor "resurrected"})) "a write under a gone key reports success")
          (is (= [] (rows config "SELECT id FROM db_base_sessions")) "and brought nothing back — §8's whole point"))
        (finally (db/stop handle))))))

(deftest a-session-cookie-with-a-nul-is-a-visitor-with-no-session-never-a-throw
  (with-schema [config]
    (let [handle  (db/start (assoc config :migrations :none :sessions {:lock-wait-ms 5000}))
          handler (ring-session/wrap-session
                   (fn [request] {:status 200 :body (pr-str (:session request)) :session {:visitor "ada"}})
                   {:store (session/store handle {:lifetime-ms 60000 :readers {}})})
          visit   (fn [cookie] (handler {:request-method :get :uri "/" :headers {"cookie" cookie}}))]
      (try
        (is (thrown-with-msg? java.sql.SQLException #"0x00"
                              (with-open [c  (.getConnection ^javax.sql.DataSource (:datasource handle))
                                          st (doto (.prepareStatement c "SELECT id FROM db_base_sessions WHERE id = ?")
                                               (.setString 1 "a\u0000b"))]
                                (.executeQuery st)))
            "witness: this engine refuses the key itself, so the 200 below is the store's doing")
        (let [value (second (re-find #"ring-session=([^;]+)" (str (first (get-in (visit "") [:headers "Set-Cookie"])))))]
          (is (= "{:visitor \"ada\"}" (:body (visit (str "ring-session=" value))))
              "witness: a cookie this store issued is that visitor's session"))
        (is (= [200 "{}"] ((juxt :status :body) (visit "ring-session=a%00b")))
            "a cookie Ring decodes to a key with a NUL: served, as a visitor with no session")
        (finally (db/stop handle))))))

(deftest ready-and-pool-stats-on-the-real-driver
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none))]
      (try
        (is (true? (db/ready? handle 2)) "pgjdbc answers isValid")
        (let [stats (db/pool-stats handle)]
          (is (= [0 0] [(:active stats) (:waiting stats)]) (str "nothing borrowed: " stats))
          (is (<= 1 (:total stats) 3) (str "and the pool holds between one and [:pool :max]: " stats)))
        (finally (db/stop handle))))))

(deftest inside-a-transaction-arbitrate-is-the-wrong-tool-and-the-conditional-write-the-right-one
  ;; F2 in FRICTION.md: SQLite keeps a transaction alive after a refused statement, so the
  ;; mistake passes every test there. PostgreSQL does not.
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none))
          ds     (:datasource handle)]
      (try
        (jdbc/execute! ds ["CREATE TABLE membership (id INTEGER NOT NULL PRIMARY KEY)"])
        (jdbc/execute! ds ["INSERT INTO membership (id) VALUES (1)"])
        (let [e (try (jdbc/with-transaction [tx ds]
                       (collision/arbitrate!
                        #(jdbc/execute-one! tx ["INSERT INTO membership (id) VALUES (1)"])
                        #(jdbc/execute-one! tx ["SELECT id FROM membership WHERE id = 1"])))
                     nil
                     (catch SQLException e e))]
          (is (= "23505" (some-> e .getSQLState)) (str "the write's own refusal leaves: " (some-> e ex-message)))
          (is (= ["25P02"] (mapv #(.getSQLState ^SQLException %) (.getSuppressed e)))
              "because the look behind it met a transaction already aborted"))
        (jdbc/with-transaction [tx ds]
          (let [conditional ["INSERT INTO membership (id) SELECT ? WHERE NOT EXISTS (SELECT 1 FROM membership WHERE id = ?)"]]
            (is (= 0 (:next.jdbc/update-count (jdbc/execute-one! tx (conj conditional 1 1))))
                "the conditional write asks its own question and refuses nothing")
            (is (= 1 (:next.jdbc/update-count (jdbc/execute-one! tx (conj conditional 2 2))))
                "so the transaction is alive for the next statement")))
        (is (= [[1] [2]] (rows config "SELECT id FROM membership ORDER BY id")) "and it committed")
        (finally (db/stop handle))))))

;; --- a deadlock, forced ------------------------------------------------------------

(defn- outcome [f] (future (try [:ok (f)] (catch Throwable t [:threw t]))))

(defn- blocked?
  "Whether a backend whose application_name is `app` is waiting on a lock another holds,
  read through a connection of the test's own; polled for at most `ms`."
  [config app ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond
        (= [[1]] (rows config (str "SELECT CAST(COUNT(*) AS INTEGER) FROM pg_stat_activity"
                                   " WHERE application_name = '" app "'"
                                   " AND cardinality(pg_blocking_pids(pid)) > 0")))
        true
        (< deadline (System/currentTimeMillis)) false
        :else (do (Thread/sleep 20) (recur))))))

(deftest a-deadlock-victim's-own-40P01-leaves-arbitrate!-and-nobody-looks
  ;; FRICTION A14 in the academy, reduced to two rows taken in opposite orders. A takes
  ;; row 1 and is parked before row 2; B, the whole transaction inside `arbitrate!`, takes
  ;; row 2 and is parked before row 1. A is let go first and is seen waiting on B; then B,
  ;; which closes the cycle. The victim is whichever backend's deadlock check runs first
  ;; once the cycle exists: B's timeout is 200 ms from the moment it waits, A's is 60 s,
  ;; so it is B. (SET of deadlock_timeout needs a superuser, which pg.local.edn's is.)
  ;; B's look reads a row that is there, so without the class-40 check `arbitrate!` would
  ;; return it — the confident answer the academy got.
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none))
          ds     (:datasource handle)
          a-sql  "UPDATE pair SET n = n + 1 WHERE id = 2"
          b-sql  "UPDATE pair SET n = n + 10 WHERE id = 1"
          a      (dbt/parking handle #{a-sql} 30000)
          b      (dbt/parking handle #{b-sql} 30000)
          b-threw (atom nil)
          calls  (atom 0)]
      (try
        (jdbc/execute! ds ["CREATE TABLE pair (id INTEGER NOT NULL PRIMARY KEY, n INTEGER NOT NULL)"])
        (jdbc/execute! ds ["INSERT INTO pair (id, n) VALUES (1, 0), (2, 0)"])
        (let [a-run (outcome #(jdbc/with-transaction [tx (:datasource (:handle a))]
                                (jdbc/execute! tx ["SET LOCAL deadlock_timeout = '60s'"])
                                (jdbc/execute! tx ["SET LOCAL application_name = 'db_base_deadlock_a'"])
                                (jdbc/execute! tx ["UPDATE pair SET n = n + 1 WHERE id = 1"])
                                (jdbc/execute! tx [a-sql])
                                :a-committed))
              _     (is (= a-sql (deref (:arrived a) 10000 ::hang)) "witness: A holds row 1 and is parked before row 2")
              b-run (outcome #(collision/arbitrate!
                               (fn []
                                 (jdbc/with-transaction [tx (:datasource (:handle b))]
                                   (jdbc/execute! tx ["SET LOCAL deadlock_timeout = '200ms'"])
                                   (jdbc/execute! tx ["UPDATE pair SET n = n + 10 WHERE id = 2"])
                                   (try (jdbc/execute! tx [b-sql])
                                        (catch SQLException e (reset! b-threw e) (throw e)))
                                   :b-committed))
                               (fn []
                                 (swap! calls inc)
                                 (jdbc/execute-one! ds ["SELECT n FROM pair WHERE id = 2"]))))
              _     (is (= b-sql (deref (:arrived b) 10000 ::hang)) "witness: B holds row 2 and is parked before row 1")
              _     ((:release! a))
              _     (is (true? (blocked? config "db_base_deadlock_a" 10000))
                        "witness: A, let go, is waiting on B's row 2 — so B's next statement closes a cycle")
              _     ((:release! b))
              a-out (deref a-run 30000 [::hang])
              b-out (deref b-run 30000 [::hang])]
          (is (= [:released :released] [(deref (:exit a) 1000 ::hang) (deref (:exit b) 1000 ::hang)])
              "witness: both parks were ended by the test, not by their guards")
          (is (= [:ok :a-committed] a-out)
              (str "witness: A was not the victim and committed: " (pr-str a-out)))
          (is (= "40P01" (some-> ^SQLException @b-threw .getSQLState))
              (str "witness: B's own statement was refused as the deadlock's victim: " (pr-str @b-threw)))
          (is (= [:threw true 0] [(first b-out) (identical? @b-threw (second b-out)) @calls])
              (str "arbitrate! let B's own 40P01 leave, the very exception, and nobody looked —"
                   " [outcome, the same exception, looks]: " (pr-str [(first b-out) (second b-out) @calls])))
          (is (= [[1 1] [2 1]] (rows config "SELECT id, n FROM pair ORDER BY id"))
              "A's two updates stand and B's none"))
        (finally ((:release! a)) ((:release! b)) (db/stop handle))))))

(defn- session-of-length [n] {:v (apply str (repeat (- n 7) "x"))})

(deftest the-portable-session-table-holds-its-bound-and-the-store-refuses-past-it
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none :sessions {:lock-wait-ms 5000}))
          s      (session/store handle {:lifetime-ms 60000 :readers {}})]
      (try
        (is (= [["001-sessions"]] (rows config "SELECT id FROM db_base_migrations")) "the portable table")
        (let [k (store/write-session s nil (session-of-length 4000))]
          (is (= (session-of-length 4000) (store/read-session s k)) "the widest session fits the real column"))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a session of 4001 characters is longer than the 4000"
                              (store/write-session s nil (session-of-length 4001)))
            "and one past it is this library's refusal, not the engine's")
        (finally (db/stop handle))))))

(deftest the-postgresql-dialect-gives-the-session-unbounded-text
  (with-schema [config]
    (let [handle (db/start (assoc config :migrations :none :sessions {:lock-wait-ms 5000 :dialect :postgresql}))
          s      (session/store handle {:lifetime-ms 60000 :readers {}})]
      (try
        (is (= [["001-sessions-postgresql"]] (rows config "SELECT id FROM db_base_migrations")) "the dialect's own table")
        (is (= [["text"]] (rows config "SELECT data_type FROM information_schema.columns WHERE table_name = 'db_base_sessions' AND column_name = 'data' AND table_schema = current_schema()"))
            "and PostgreSQL says the column is text")
        (let [k (store/write-session s nil (session-of-length 10000))]
          (is (= (session-of-length 10000) (store/read-session s k)) "holding what the portable table never would"))
        (finally (db/stop handle))))))
