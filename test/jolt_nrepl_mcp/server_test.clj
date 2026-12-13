(ns jolt-nrepl-mcp.server-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jolt-nrepl-mcp.client :as client]
            [jolt-nrepl-mcp.client-test :as ct]
            [jolt-nrepl-mcp.discover :as discover]
            [jolt-nrepl-mcp.server :as s]))

(defn call [state tool args]
  (let [{:keys [content isError]} (s/call-tool state tool args)]
    {:text (:text (first content)) :error? isError}))

(deftest lists-the-tools
  (is (= #{"nrepl_eval" "nrepl_load_file" "nrepl_start" "nrepl_stop" "nrepl_connect"
           "nrepl_status" "nrepl_interrupt" "nrepl_disconnect"
           "nrepl_lookup" "nrepl_complete" "nrepl_test"}
         (set (map :name s/tool-definitions)))))

(deftest truncate-keeps-head-and-tail
  (is (= "abc" (s/truncate "abc" 10)))
  (let [t (s/truncate (apply str (repeat 1000 "x")) 100)]
    (is (< (count t) 160))
    (is (re-find #"900 chars elided" t))))

(deftest eval-text-is-compact
  (let [{:keys [root] :as srv} (ct/start-server! false)
        st (client/create-state)]
    (try
      (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "(println \"hi\") (+ 1 2"})]
        (is (false? error?))
        (is (= (str "repaired: auto-closed 1 unclosed delimiter(s) at a trailing truncation: appended `)`."
                    " If that placement is wrong, resend the corrected text.\n"
                    "-- (println \"hi\")\nout:\nhi\n=> nil\n-- (+ 1 2)\n=> 3\nns: user")
               text)))
      (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "(/ 1 0)"})]
        (is (true? error?))
        (is (re-find #"(?s)err:\n.*Divide by zero" text))
        (is (re-find #"ex: class java.lang.ArithmeticException" text)))
      (let [{:keys [text]} (call st "nrepl_eval" {"cwd" root "code" "(apply str (repeat 500 \\a))"
                                                 "maxOutputChars" 100})]
        (is (re-find #"chars elided" text)))
      (testing "nrepl_load_file reloads an edited file"
        (let [f (str root "/src/demo/r.clj")]
          (spit f "(ns demo.r)\n(defn v [] 1)\n")
          (is (false? (:error? (call st "nrepl_load_file" {"cwd" root "file" "src/demo/r.clj"}))))
          (spit f "(ns demo.r)\n(defn v [] 2)\n")
          (let [{:keys [text error?]} (call st "nrepl_load_file" {"cwd" root "file" "src/demo/r.clj"})]
            (is (false? error?) text))
          (is (str/includes? (:text (call st "nrepl_eval" {"cwd" root "code" "(demo.r/v)"})) "=> 2"))))
      (finally
        (client/disconnect! st)
        (ct/stop-server! srv)))))

(deftest start-connects-and-stop-kills
  (let [root (str (fs/create-temp-dir {:prefix "jnm-start"}))
        st (client/create-state)]
    (try
      (spit (str root "/deps.edn") "{:paths [\"src\"]}")
      (fs/create-dirs (str root "/src"))
      (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" (str root "/src")})]
        (is (false? error?) text)
        (is (re-find #"started" text)))
      (is (str/includes? (:text (call st "nrepl_eval" {"cwd" root "code" "(+ 40 2)"})) "=> 42"))
      (is (re-find #"already running" (:text (call st "nrepl_start" {"cwd" root}))))
      (let [{:keys [text error?]} (call st "nrepl_stop" {"cwd" root})]
        (is (false? error?) text)
        (is (re-find #"stopped" text)))
      (is (not (fs/exists? (str root "/.nrepl-port"))))
      (finally
        (client/disconnect! st)
        (when (fs/exists? (str root "/.jolt/nrepl.pid"))
          (p/shell {:continue true} "kill" (str/trim (slurp (str root "/.jolt/nrepl.pid")))))
        (fs/delete-tree root {:force true})))))

(deftest start-while-busy-leaves-the-running-server-alone
  (let [root (str (fs/create-temp-dir {:prefix "jnm-busy"}))
        st (client/create-state)]
    (try
      (spit (str root "/deps.edn") "{:paths [\"src\"]}")
      (is (false? (:error? (call st "nrepl_start" {"cwd" root}))))
      (let [port (slurp (str root "/.nrepl-port"))
            pid (slurp (str root "/.jolt/nrepl.pid"))
            running (future (call st "nrepl_eval" {"cwd" root "code" "(Thread/sleep 1500)"}))]
        (Thread/sleep 300)
        (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" root})]
          (is (true? error?) text)
          (is (re-find #"busy" text)))
        (is (= port (slurp (str root "/.nrepl-port"))) "the live server's port file is kept")
        (is (= pid (slurp (str root "/.jolt/nrepl.pid"))) "no second server")
        (is (false? (:error? @running))))
      (finally
        (call st "nrepl_stop" {"cwd" root})
        (fs/delete-tree root {:force true})))))

(deftest stop-reports-a-server-that-was-already-gone
  (let [root (str (fs/create-temp-dir {:prefix "jnm-gone"}))
        st (client/create-state)]
    (try
      (spit (str root "/deps.edn") "{}")
      (fs/create-dirs (str root "/.jolt"))
      (spit (str root "/.jolt/nrepl.pid") "999999")
      (spit (str root "/.nrepl-port") "1")
      (let [{:keys [text]} (call st "nrepl_stop" {"cwd" root})]
        (is (re-find #"was not running" text))
        (is (not (re-find #"^stopped" text))))
      (is (not (fs/exists? (str root "/.jolt/nrepl.pid"))))
      (is (not (fs/exists? (str root "/.nrepl-port"))))
      (finally (fs/delete-tree root {:force true})))))

;; --- the real stdio process -------------------------------------------------

(defn- send-json [w msg] (.write w (str (json/write-str msg) "\n")) (.flush w))

(defn- read-json [r]
  (let [line (deref (future (.readLine r)) 20000 ::timeout)]
    (when (= ::timeout line) (throw (ex-info "timed out reading MCP response" {})))
    (json/read-str line :key-fn keyword)))

(deftest stdio-server-end-to-end
  (let [{:keys [root] :as srv} (ct/start-server! true)
        mcp (p/process ["jolt" "-m" "jolt-nrepl-mcp.server"]
                       {:dir (str (fs/cwd)) :out :pipe :err :inherit :shutdown p/destroy-tree})]
    (try
      (let [w (io/writer (:in mcp)) r (io/reader (:out mcp))
            req (fn [id method params]
                  (send-json w (cond-> {:jsonrpc "2.0" :id id :method method} params (assoc :params params)))
                  (read-json r))
            call (fn [id tool args] (req id "tools/call" {:name tool :arguments args}))]
        (is (= "2025-06-18" (get-in (req 1 "initialize" {:protocolVersion "2025-06-18"}) [:result :protocolVersion])))
        (send-json w {:jsonrpc "2.0" :method "notifications/initialized"})
        (is (= 11 (count (get-in (req 2 "tools/list" nil) [:result :tools]))))
        (is (str/includes? (get-in (call 3 "nrepl_eval" {:cwd root :code "(str \"😀\" (+ 1 2))"})
                                   [:result :content 0 :text])
                           "=> \"😀3\""))
        (testing "interrupt runs while an eval is in flight"
          (send-json w {:jsonrpc "2.0" :id "spin" :method "tools/call"
                        :params {:name "nrepl_eval" :arguments {:cwd root :code "(loop [] (recur))"}}})
          (Thread/sleep 300)
          (send-json w {:jsonrpc "2.0" :id "int" :method "tools/call"
                        :params {:name "nrepl_interrupt" :arguments {}}})
          (let [rs [(read-json r) (read-json r)]]
            (is (= #{"spin" "int"} (set (map :id rs))))
            (is (true? (get-in (first (filter #(= "spin" (:id %)) rs)) [:result :isError]))))
          (is (str/includes? (get-in (call 4 "nrepl_eval" {:cwd root :code "42"}) [:result :content 0 :text])
                             "=> 42")))
        (.close w)
        (is (not= ::timeout (deref mcp 10000 ::timeout))))
      (finally
        (p/destroy-tree mcp)
        (ct/stop-server! srv)))))

;; --- per-form rendering, pprint, lookup/complete/test, auto-start, scan -----

(deftest each-form-is-rendered-with-its-own-output-and-value
  (let [{:keys [root] :as srv} (ct/start-server! false)
        st (client/create-state)]
    (try
      (is (= (str "-- (println \"a\")\nout:\na\n=> nil\n"
                  "-- (+ 1 2)\n=> 3\n"
                  "ns: user")
             (:text (call st "nrepl_eval" {"cwd" root "code" "(println \"a\") (+ 1 2)"}))))
      (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "(def q 1) (/ 1 0) (def q 2)"})]
        (is (true? error?))
        (is (re-find #"(?s)-- \(/ 1 0\)\nerr:\n.*Divide by zero.*\nex: .*ArithmeticException" text))
        (is (re-find #"skipped: 1 form\(s\) after the error" text)))
      (testing "pprint"
        (is (re-find #"=> \{:a \"x+\",\n :b"
                     (:text (call st "nrepl_eval" {"cwd" root "pprint" true
                                                   "code" "(into (sorted-map) (zipmap [:a :b :c :d :e :f :g :h] (repeat (apply str (repeat 12 \"x\")))))"}))))
        (testing "a value that doesn't read is shown as it is"
          (is (re-find #"=> #object" (:text (call st "nrepl_eval" {"cwd" root "pprint" true "code" "(atom 1)"}))))))
      (testing "lookup, complete, test"
        (is (re-find #"(?s)clojure.string/join\n\(\[coll\] \[separator coll\]\)\n.*separated by.*\nclojure/string\.clj:\d+"
                     (:text (call st "nrepl_lookup" {"cwd" root "sym" "clojure.string/join"}))))
        (let [{:keys [text error?]} (call st "nrepl_lookup" {"cwd" root "sym" "nope/nothing"})]
          (is (true? error?))
          (is (re-find #"not found" text)))
        (is (re-find #"clojure.string/join" (:text (call st "nrepl_complete" {"cwd" root "prefix" "clojure.string/jo"}))))
        (spit (str root "/src/demo/s_test.clj")
              "(ns demo.s-test (:require [clojure.test :refer [deftest is]]))\n(deftest good (is (= 1 1)))\n(deftest nope (is (= 1 2)))\n")
        (let [{:keys [text error?]} (call st "nrepl_test" {"cwd" root "ns" "demo.s-test"})]
          (is (true? error?))
          (is (re-find #"2 tests, 1 passed, 1 failed, 0 errors" text))
          (is (re-find #"FAIL demo.s-test/nope" text))
          (is (re-find #"expected: \(= 1 2\)" text)))
        (let [{:keys [text error?]} (call st "nrepl_test" {"cwd" root "vars" ["demo.s-test/good"]})]
          (is (false? error?))
          (is (re-find #"1 tests, 1 passed" text))))
      (testing "status can list running servers"
        (let [port (:port (client/status st))
              {:keys [text]} (call st "nrepl_status" {"scan" true})]
          (is (re-find (re-pattern (str "port " port)) text))))
      (finally
        (client/disconnect! st)
        (ct/stop-server! srv)))))

(deftest eval-starts-a-server-when-the-project-has-none
  (let [root (str (fs/create-temp-dir {:prefix "jnm-auto"}))
        st (client/create-state)]
    (try
      (spit (str root "/deps.edn") "{:paths [\"src\"] :jolt/min-version \"0.8.0\"}")
      (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "(+ 1 2)"})]
        (is (false? error?) text)
        (is (re-find #"started nREPL" text))
        (is (re-find #"=> 3" text)))
      (finally
        (call st "nrepl_stop" {"cwd" root})
        (fs/delete-tree root {:force true}))))
  (testing "no deps.edn, no start"
    (let [dir (str (fs/create-temp-dir {:prefix "jnm-noproj"}))
          st (client/create-state)]
      (try
        (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" dir "code" "1"})]
          (is (true? error?))
          (is (re-find #"missing-port" text)))
        (finally (fs/delete-tree dir {:force true})))))
  (testing "a deps.edn that isn't a Jolt project, no start"
    (let [dir (str (fs/create-temp-dir {:prefix "jnm-jvmproj"}))
          st (client/create-state)]
      (try
        (spit (str dir "/deps.edn") "{:paths [\"src\"] :deps {org.clojure/clojure {:mvn/version \"1.12.3\"}}}")
        (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" dir "code" "1"})]
          (is (true? error?))
          (is (re-find #"missing-port" text))
          (is (re-find #"not a Jolt project" text))
          (is (not (fs/exists? (str dir "/.nrepl-port")))))
        (finally (fs/delete-tree dir {:force true}))))))

(defn- alias-project []
  (let [root (str (fs/create-temp-dir {:prefix "jnm-alias"}))]
    (fs/create-dirs (str root "/test/demo"))
    (spit (str root "/deps.edn")
          "{:paths [\"src\"] :jolt/min-version \"0.8.0\" :aliases {:test {:extra-paths [\"test\"]}}}")
    (spit (str root "/test/demo/a_test.clj")
          "(ns demo.a-test (:require [clojure.test :refer [deftest is]]))\n(deftest adds (is (= 2 (+ 1 1))))\n")
    root))

(deftest start-puts-the-test-alias-on-the-classpath
  (let [root (alias-project) st (client/create-state)]
    (try
      (testing "autostart adds :test when deps.edn defines it"
        (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "1"})]
          (is (false? error?) text)
          (is (re-find #"-A:test" text)))
        (let [{:keys [text error?]} (call st "nrepl_test" {"cwd" root "ns" ["demo.a-test"]})]
          (is (false? error?) text)
          (is (re-find #"1 tests, 1 passed" text))))
      (testing "aliases [] starts without it, and the test error says why"
        (call st "nrepl_stop" {"cwd" root})
        (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" root "aliases" []})]
          (is (false? error?) text)
          (is (not (re-find #"-A:" text))))
        (let [{:keys [text error?]} (call st "nrepl_test" {"cwd" root "ns" ["demo.a-test"]})]
          (is (true? error?))
          (is (re-find #"(?i)alias" text) text)))
      (testing "a running server is reused, and the reply says aliases need a restart"
        (let [{:keys [text]} (call st "nrepl_start" {"cwd" root "aliases" ["test"]})]
          (is (re-find #"already running" text))
          (is (re-find #"nrepl_stop" text))))
      (finally
        (call st "nrepl_stop" {"cwd" root})
        (fs/delete-tree root {:force true})))))

(deftest start-refuses-unsafe-aliases-and-quotes-a-launcher-path
  (let [root (alias-project) st (client/create-state)]
    (try
      (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" root "aliases" ["test; touch pwned"]})]
        (is (true? error?))
        (is (re-find #"alias" text))
        (is (not (fs/exists? (str root "/pwned")))))
      (testing "a launcher path with a space in it"
        (let [dir (str root "/with space")
              ;; Windows runs a .cmd launcher, and has no executable bit
              script (if discover/windows? "jolt.cmd" "jolt")
              launcher (str dir "/" script)]
          (fs/create-dirs dir)
          (if discover/windows?
            (spit launcher "@jolt %*\r\n")
            (do (spit launcher "#!/bin/sh\nexec jolt \"$@\"\n")
                (fs/set-posix-file-permissions launcher "rwxr-xr-x")))
          (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" root "command" launcher})]
            (is (false? error?) text)
            (is (re-find #"started nREPL" text))))
        (testing "a relative launcher path is looked up in the project"
          (call st "nrepl_stop" {"cwd" root})
          (let [{:keys [text error?]} (call st "nrepl_start" {"cwd" root "command" (str "with space/" (if discover/windows? "jolt.cmd" "jolt"))})]
            (is (false? error?) text)
            (is (re-find #"started nREPL" text)))))
      (finally
        (call st "nrepl_stop" {"cwd" root})
        (fs/delete-tree root {:force true})))))

(deftest a-test-alias-that-cannot-resolve
  ;; an unreachable git dep: jolt exits at once with "Error building classpath"
  (let [root (str (fs/create-temp-dir {:prefix "jnm-baddep"}))
        st (client/create-state)]
    (try
      (spit (str root "/deps.edn")
            (str "{:paths [\"src\"] :jolt/min-version \"0.8.0\" :aliases {:test {:extra-deps"
                 " {no/such {:git/url \"https://127.0.0.1:9/none.git\""
                 " :git/sha \"0000000000000000000000000000000000000000\"}}}}}"))
      (testing "the implicit default falls back to a start without it, and says so"
        (let [{:keys [text error?]} (call st "nrepl_eval" {"cwd" root "code" "(+ 1 2)"})]
          (is (false? error?) text)
          (is (re-find #"without -A:test" text))
          (is (re-find #"=> 3" text))))
      (testing "an alias asked for by name fails, and fails fast"
        (call st "nrepl_stop" {"cwd" root})
        (let [t0 (System/currentTimeMillis)
              {:keys [text error?]} (call st "nrepl_start" {"cwd" root "aliases" ["test"] "waitMs" 60000})]
          (is (true? error?))
          (is (re-find #"exited" text) text)
          (is (< (- (System/currentTimeMillis) t0) 30000))))
      (finally
        (call st "nrepl_stop" {"cwd" root})
        (fs/delete-tree root {:force true})))))

(deftest default-aliases-reads-what-it-can
  (let [dir (str (fs/create-temp-dir {:prefix "jnm-defal"}))
        with (fn [text] (spit (str dir "/deps.edn") text) (s/default-aliases dir))]
    (try
      (is (= ["test"] (with "{:aliases {:test {:extra-paths [\"test\"]}}}")))
      (is (= [] (with "{:aliases {:dev {:extra-paths [\"dev\"]}}}")))
      (is (= [] (with "{:paths [\"src\"]}")))
      (testing "a deps.edn edn can't read still shows its :test alias"
        (is (= ["test"] (with "{:aliases {:test {:extra-paths [\"test\"]}} :x #\"re\"}")))
        (is (= [] (with "{:aliases {:dev {}} :x #\"re\"}"))))
      (finally (fs/delete-tree dir {:force true})))))

(deftest tells-jolt-projects-from-others
  (let [dir (str (fs/create-temp-dir {:prefix "jnm-kind"}))
        deps (fn [text] (spit (str dir "/deps.edn") text) (s/jolt-project? dir))]
    (try
      (is (deps "{:jolt/min-version \"0.8.25\" :paths [\"src\"]}"))
      (is (deps "{:deps {io.github.jlt-commons/writ {:git/sha \"1\"}}}"))
      (is (deps "{:deps {jolt-lang/nrepl {:git/sha \"1\"}}}"))
      (is (deps "{:paths [\"src\"] :tasks {test {:task (jolt \"-M:test\")}}}"))
      (is (deps ";; run the tests with jolt -M:test\n{:paths [\"src\"]}"))
      (is (not (deps "{:paths [\"src\"] :deps {org.clojure/clojure {:mvn/version \"1.12.3\"}}}")))
      (is (not (deps "{:paths [\"src\"]}")))
      (is (not (deps "{:paths [\"src\"] :aliases {:tasks-old {:main-opts []}}}")))
      (testing "a CI workflow that installs jolt doesn't count (docs sites do that)"
        (fs/create-dirs (str dir "/.github/workflows"))
        (spit (str dir "/.github/workflows/site.yml") "steps:\n  - uses: jlt-commons/setup-jolt@v1\n")
        (is (not (deps "{:paths [\"src\"]}"))))
      (finally (fs/delete-tree dir {:force true})))))

(deftest parses-lsof-listeners
  (is (= [{:command "jolt" :pid 78627 :port 58762}
          {:command "java" :pid 5 :port 7888}
          {:command "Joplin" :pid 6 :port 2658}]
         (discover/parse-lsof
          (str "COMMAND     PID    USER   FD   TYPE  DEVICE SIZE/OFF NODE NAME\n"
               "jolt      78627 me    3u  IPv4 0x51      0t0  TCP 127.0.0.1:58762 (LISTEN)\n"
               "java          5 me   10u  IPv6 0x1e      0t0  TCP *:7888 (LISTEN)\n"
               "java          5 me   11u  IPv4 0x1f      0t0  TCP *:7888 (LISTEN)\n"
               "Joplin        6 me   31u  IPv6 0x2a      0t0  TCP [::1]:2658 (LISTEN)\n")))))

(deftest parses-netstat-listeners
  ;; a listening socket by its foreign address, whatever language the state
  ;; column is in; connections and UDP left out
  (is (= [{:pid 4604 :port 58613}
          {:pid 1832 :port 135}
          {:pid 77 :port 7888}]
         (discover/parse-netstat
          (str "\nActive Connections\n\n"
               "  Proto  Local Address          Foreign Address        State           PID\n"
               "  TCP    127.0.0.1:58613        0.0.0.0:0              LISTENING       4604\n"
               "  TCP    0.0.0.0:135            0.0.0.0:0              ABHÖREN         1832\n"
               "  TCP    127.0.0.1:58613        127.0.0.1:50122        ESTABLISHED     4604\n"
               "  TCP    [::]:7888              [::]:0                 LISTENING       77\n"
               "  TCP    [::]:7888              [::]:0                 LISTENING       77\n"
               "  UDP    0.0.0.0:5353           *:*                                    2210\n")))))

(deftest parses-tasklist-names
  (is (= {4604 "jolt" 1832 "svchost" 9 "Code"}
         (discover/parse-tasklist
          (str "\"jolt.exe\",\"4604\",\"Console\",\"1\",\"50,000 K\"\r\n"
               "\"svchost.exe\",\"1832\",\"Services\",\"0\",\"9,120 K\"\r\n"
               "\"Code.EXE\",\"9\",\"Console\",\"1\",\"1,024 K\"\r\n")))))

(deftest a-windows-launcher-is-program-words
  (let [words #'s/windows-launcher
        root (str (fs/create-temp-dir {:prefix "jnm-launcher"}))]
    (try
      (fs/create-dirs (str root "/with space"))
      (spit (str root "/with space/jolt.cmd") "@jolt %*\r\n")
      (is (= ["jolt"] (words root nil)))
      (is (= ["jolt" "-J-Xfoo"] (words root "jolt  -J-Xfoo")) "split as sh would")
      (is (= [(str (fs/absolutize (fs/path root "with space/jolt.cmd")))]
             (words root "with space/jolt.cmd"))
          "a file is one word, made absolute against the project")
      (finally (fs/delete-tree root {:force true})))))

(deftest pretty-leaves-flat-seqs-and-unreadable-values-alone
  (is (= "(1 2 3)" (s/pretty "(1 2 3)")))
  (is (= "#object[Foo]" (s/pretty "#object[Foo]")))
  (is (= "{:a [1 2]}" (s/pretty "{:a [1 2]}"))))
