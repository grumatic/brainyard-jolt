;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.test-runner
  "The suite. A new test namespace goes in BOTH the :require list and
  `namespaces`, or it silently never runs."
  (:require [clojure.edn]
            [clojure.java.io]
            [clojure.set]
            [clojure.string]
            [brainyard.schema :as schema]
            [clojure.test :as t]
            [brainyard.config :as config]
            [brainyard.effect :as fx]
            [brainyard.test-shards :as shards]
            [brainyard.test-run :as test-run]
            [brainyard.split-test]
            [brainyard.test-shards-test]
            [brainyard.agent-test]
            [brainyard.cache-test]
            [brainyard.cancellation-test]
            [brainyard.channel-test]
            [brainyard.share-test]
            [brainyard.discovery-test]
            [brainyard.config-test]
            [brainyard.deps-test]
            [brainyard.configbox-test]
            [brainyard.edn-text-test]
            [brainyard.context-test]
            [brainyard.cost-test]
            [brainyard.divergences-test]
            [brainyard.ebb-bindings-test]
            [brainyard.eventlog-test]
            [brainyard.events-test]
            [brainyard.loop-author-test]
            [brainyard.hooks-test]
            [brainyard.effect-ratchet-test]
            [brainyard.effect-test]
            [brainyard.permission-test]
            [brainyard.mcp-test]
            [brainyard.env-files-test]
            [brainyard.project-connectors-test]
            [brainyard.main-test]
            [brainyard.memory-test]
            [brainyard.memory-proposals-test]
            [brainyard.persist-test]
            [brainyard.predictor-test]
            [brainyard.prompt-golden-test]
            [brainyard.programs-test]
            [brainyard.projects-test]
            [brainyard.session-test]
            [brainyard.session-history-test]
            [brainyard.extension-test]
            [brainyard.sdk-test]
            [brainyard.acp-test]
            [brainyard.agents-test]
            [brainyard.agent-cases-test]
            [brainyard.agent-pack-test]
            [brainyard.agent-parts-test]
            [brainyard.analytics-test]
            [brainyard.self-improve-test]
            [brainyard.proposals-test]
            [brainyard.tool-distill-test]
            [brainyard.config-hints-test]
            [brainyard.skills-test]
            [brainyard.structured-output-test]
            [brainyard.tasks-test]
            [brainyard.teams-test]
            [brainyard.tui-test]
            [brainyard.tui-frame-test]
            [brainyard.rail-state-test]
            [brainyard.clock-test]
            [brainyard.project-views-test]
            [brainyard.project-overview-test]
            [brainyard.issues-test]
            [brainyard.memory-rail-test]
            [brainyard.self-improve-rail-test]
            [brainyard.activity-test]
            [brainyard.terminal-test]
            [brainyard.emacs-test]
            [brainyard.changes-test]
            [brainyard.improve-test]
            [brainyard.improve-run-test]
            [brainyard.improve-sweep-test]
            [brainyard.improve-propose-test]
            [brainyard.leakage-test]
            [brainyard.loop-tasks-test]
            [brainyard.loop-proposals-test]
            [brainyard.profile-test]
            [brainyard.drive-test]
            [brainyard.work-check-test]
            [brainyard.workflow-test]
            [brainyard.loop-eval-test]
            [brainyard.loop-watch-test]
            [brainyard.links-test]
            [brainyard.release-test]
            [brainyard.update-test]
            [brainyard.toolshelf-test]
            [brainyard.claude-sessions-test]
            [brainyard.codex-sessions-test]
            [brainyard.worktree-test]
            [brainyard.claude-agent-test]
            [brainyard.codex-agent-test]
            [brainyard.delegates-test]
            [brainyard.codex-usage-test]
            [brainyard.codex-provider-test]
            [brainyard.effort-test]
            [brainyard.claude-reach-test]
            [brainyard.codex-reach-test]
            [brainyard.claude-usage-test]
            [brainyard.web-share-test]
            [brainyard.schedule-test]
            [brainyard.init-test]
            [brainyard.auth-test]
            [brainyard.provider-ready-test]
            [brainyard.sim-test]
            [brainyard.line-input-test]
            [brainyard.children-test]
            [brainyard.claude-host-test]
            [brainyard.codex-host-test]
            [brainyard.tool-hook-test]
            [brainyard.hook-serve-test]
            [brainyard.contract-test]
            [brainyard.cli-help-test]
            [brainyard.catalog-test]
            [brainyard.version-test]
            [brainyard.json-test]
            [brainyard.clipboard-test]
            [brainyard.todo-test]
            [brainyard.trajectory-test]
            [brainyard.wire-test]
            [brainyard.trajectory-export-test]
            [brainyard.toolbox-test]
            [brainyard.tool-words-test]
            [brainyard.src-prose-test]
            [brainyard.words-test]
            [brainyard.schema-test]
            [brainyard.web-test]
            [brainyard.images-test]
            [brainyard.http-stream-test]
            [brainyard.bedrock-stream-test]))

(def namespaces
  '[brainyard.agent-test
    brainyard.cache-test
    brainyard.cancellation-test
    brainyard.channel-test
    brainyard.share-test brainyard.split-test
    brainyard.discovery-test
    brainyard.config-test
    brainyard.deps-test
    brainyard.configbox-test
    brainyard.edn-text-test
    brainyard.context-test
    brainyard.cost-test
    brainyard.divergences-test
    brainyard.ebb-bindings-test
    brainyard.eventlog-test
    brainyard.events-test
    brainyard.loop-author-test
    brainyard.hooks-test
    brainyard.effect-ratchet-test
    brainyard.effect-test
    brainyard.permission-test
    brainyard.mcp-test
    brainyard.env-files-test
    brainyard.project-connectors-test
    brainyard.main-test
    brainyard.memory-test
    brainyard.memory-proposals-test
    brainyard.persist-test
    brainyard.predictor-test
    brainyard.prompt-golden-test
    brainyard.programs-test
    brainyard.projects-test
    brainyard.session-test
    brainyard.session-history-test
    brainyard.extension-test
    brainyard.sdk-test
    brainyard.acp-test
    brainyard.agents-test
    brainyard.agent-cases-test
    brainyard.agent-pack-test
    brainyard.agent-parts-test
    brainyard.analytics-test
    brainyard.self-improve-test
    brainyard.proposals-test
    brainyard.tool-distill-test
    brainyard.config-hints-test
    brainyard.skills-test
    brainyard.structured-output-test
    brainyard.tasks-test
    brainyard.teams-test
    brainyard.tui-test
    brainyard.tui-frame-test
    brainyard.rail-state-test
    brainyard.clock-test
    brainyard.project-views-test
    brainyard.project-overview-test
    brainyard.issues-test
    brainyard.memory-rail-test
    brainyard.self-improve-rail-test
    brainyard.activity-test
    brainyard.terminal-test
    brainyard.emacs-test
    brainyard.changes-test
    brainyard.improve-test
    brainyard.improve-run-test
    brainyard.improve-sweep-test
    brainyard.improve-propose-test
    brainyard.leakage-test
    brainyard.loop-tasks-test
    brainyard.loop-proposals-test
    brainyard.profile-test
    brainyard.drive-test
    brainyard.work-check-test
    brainyard.workflow-test
    brainyard.loop-eval-test
    brainyard.loop-watch-test
    brainyard.links-test
    brainyard.release-test
    brainyard.update-test
    brainyard.toolshelf-test
    brainyard.claude-sessions-test
    brainyard.codex-sessions-test
    brainyard.worktree-test
    brainyard.claude-agent-test
    brainyard.codex-agent-test
    brainyard.delegates-test
    brainyard.codex-usage-test
    brainyard.codex-provider-test
    brainyard.effort-test
    brainyard.claude-reach-test
    brainyard.codex-reach-test
    brainyard.claude-usage-test
    brainyard.web-share-test
    brainyard.schedule-test
    brainyard.test-shards-test
    brainyard.init-test
    brainyard.auth-test
    brainyard.provider-ready-test
    brainyard.sim-test
    brainyard.line-input-test
    brainyard.children-test
    brainyard.claude-host-test
    brainyard.codex-host-test
    brainyard.tool-hook-test
    brainyard.hook-serve-test
    brainyard.contract-test
    brainyard.cli-help-test
    brainyard.catalog-test
    brainyard.version-test
    brainyard.json-test
    brainyard.clipboard-test
    brainyard.todo-test
    brainyard.trajectory-test
    brainyard.wire-test
    brainyard.trajectory-export-test
    brainyard.toolbox-test
    brainyard.tool-words-test
    brainyard.src-prose-test
    brainyard.words-test
    brainyard.schema-test
    brainyard.web-test
    brainyard.images-test
    brainyard.http-stream-test
    brainyard.bedrock-stream-test])

(defn run
  "byj's suite in this process, `test-run/run` over `namespaces` unless
  `opts` names others: (brainyard.test-runner/run) from a live image."
  [& [opts]]
  (test-run/run (merge {:nses namespaces} opts)))

(defn -main
  "The suite — in shards, or in one image with BY_TEST_SHARDS=1 — or, given
  namespaces (`jolt -M:test brainyard.session-test …`), those alone in this
  process, behind the suite's guards: none of the person's stores, nothing
  left in this repository (provenance P-55)."
  [& args]
  (test-run/main-for namespaces args))
