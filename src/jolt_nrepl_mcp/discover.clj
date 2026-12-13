(ns jolt-nrepl-mcp.discover
  "Find nREPL servers running on this machine: listening sockets from lsof,
  each process's working directory, kept only when the port answers an nREPL
  describe. Ported from clojure-mcp's nrepl_ports tool (EPL-2.0), with the
  project dir taken from the process instead of an eval. On Windows the
  sockets come from netstat and the names from tasklist, and the directory
  is unknown: Windows tells no other process's working directory."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [jolt-nrepl-mcp.client :as client]))

(def ^:private candidate-command #"(?i)jolt|java|clojure|babashka|^bb$|nrepl")

(defn parse-lsof
  "Listening TCP sockets from `lsof -nP -iTCP -sTCP:LISTEN` output:
  [{:command :pid :port}], one per pid and port."
  [out]
  (->> (str/split-lines (or out ""))
       (keep (fn [line]
               (let [[command pid] (str/split (str/trim line) #"\s+")]
                 (when-let [[_ port] (re-find #"TCP\s+(?:\*|[\d.]+|\[[0-9a-fA-F:]*\]):(\d+)\s+\(LISTEN\)" line)]
                   (when-let [pid (parse-long (or pid ""))]
                     {:command command :pid pid :port (parse-long port)})))))
       distinct
       vec))

(def windows?
  (str/starts-with? (str/lower-case (str (System/getProperty "os.name"))) "windows"))

(defn parse-netstat
  "Listening TCP sockets from `netstat -ano` output: [{:pid :port}], one per
  pid and port. A listening socket is told by its foreign address, which is
  0.0.0.0:0 or [::]:0, since the state column is in the system's language."
  [out]
  (->> (str/split-lines (or out ""))
       (keep (fn [line]
               (let [[proto local foreign & more] (str/split (str/trim line) #"\s+")]
                 (when (and (= "TCP" proto) (re-matches #"(?:0\.0\.0\.0|\[::\]):0" (str foreign)))
                   (let [port (some->> local (re-find #":(\d+)$") second parse-long)
                         pid (parse-long (or (last more) ""))]
                     (when (and port pid) {:pid pid :port port}))))))
       distinct
       vec))

(defn parse-tasklist
  "Image names by pid from `tasklist /FO CSV /NH` output, without .exe, as
  lsof names a command."
  [out]
  (into {}
        (keep (fn [line]
                (when-let [[_ image pid] (re-find #"^\"([^\"]*)\",\"(\d+)\"" (str/trim line))]
                  [(parse-long pid) (str/replace image #"(?i)\.exe$" "")])))
        (str/split-lines (or out ""))))

(defn- sh [& args]
  (try (let [{:keys [exit out]} (apply p/shell {:continue true :out :string :err :string} args)]
         (when (zero? exit) out))
       (catch Throwable _ nil)))

(defn- process-cwd [pid]
  (some->> (sh "lsof" "-a" "-p" (str pid) "-d" "cwd" "-Fn")
           str/split-lines
           (some #(when (str/starts-with? % "n") (subs % 1)))))

(defn- listening
  "[{:command :pid :port}] for every listening TCP socket, or nil when the
  tool that lists them is missing."
  []
  (if windows?
    (when-let [out (sh "netstat" "-ano")]
      (let [names (parse-tasklist (sh "tasklist" "/FO" "CSV" "/NH"))]
        (mapv #(assoc % :command (get names (:pid %) "?")) (parse-netstat out))))
    (some-> (sh "lsof" "-nP" "-iTCP" "-sTCP:LISTEN") parse-lsof)))

(defn scan
  "Running nREPL servers: [{:port :pid :command :dir :ops}], or
  {:error ..} when lsof (netstat on Windows) is not available."
  []
  (if-let [sockets (listening)]
    (->> sockets
         (filter #(re-find candidate-command (:command %)))
         (pmap (fn [{:keys [pid port] :as s}]
                 (when-let [{:keys [ops]} (client/probe "127.0.0.1" port)]
                   (assoc s :dir (when-not windows? (process-cwd pid)) :ops ops))))
         (remove nil?)
         (sort-by :port)
         vec)
    {:error (str (if windows? "netstat" "lsof") " is not available, so running servers can't be listed")}))
